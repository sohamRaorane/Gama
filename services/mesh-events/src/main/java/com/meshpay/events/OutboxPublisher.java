package com.meshpay.events;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.micrometer.core.instrument.MeterRegistry;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Drains only this service's outbox. SKIP LOCKED lets another replica claim
 * different rows while this one waits for a broker acknowledgement.
 *
 * If the JVM stops after the acknowledgement but before the database commit,
 * the same eventId will be sent again. The consumer inbox handles this case.
 */
@Slf4j
@RequiredArgsConstructor
public class OutboxPublisher {

    private final JdbcTemplate jdbc;
    private final TransactionTemplate transactions;
    private final KafkaTemplate<String, String> kafka;
    private final MeterRegistry metrics;
    private final ObjectMapper mapper;

    @Scheduled(fixedDelayString = "${meshpay.events.interval-ms:500}")
    public void publishPending() {
        // One transaction per row. A failed send cannot undo a prior row's marker.
        for (int i = 0; i < 50; i++) {
            try {
                Boolean published = transactions.execute(status -> publishNext());
                if (!Boolean.TRUE.equals(published)) {
                    return;
                }
            } catch (RuntimeException ex) {
                metrics.counter("outbox.publish.failures").increment();
                log.warn("Outbox delivery deferred until the next poll ({})", ex.getClass().getSimpleName());
                return;
            }
        }
    }

    private boolean publishNext() {
        var rows = jdbc.query("""
                SELECT event_id, aggregate_id, topic, payload FROM outbox_events
                WHERE published_at IS NULL ORDER BY created_at, event_id
                LIMIT 1 FOR UPDATE SKIP LOCKED
                """, (rs, index) -> new PendingEvent(rs.getObject(1, UUID.class),
                rs.getObject(2, UUID.class), rs.getString(3), rs.getString(4)));
        if (rows.isEmpty()) {
            return false;
        }

        PendingEvent event = rows.getFirst();
        try {
            var result = kafka.send(event.topic(), event.paymentId().toString(), event.payload())
                    .get(10, TimeUnit.SECONDS);
            jdbc.update("UPDATE outbox_events SET published_at = NOW() WHERE event_id = ?", event.eventId());
            EventTrace.log(mapper, event.payload(), "Published", event.topic(),
                    result.getRecordMetadata().partition());
            return true;
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Interrupted during outbox delivery", ex);
        } catch (Exception ex) {
            throw new IllegalStateException("Outbox delivery failed for " + event.eventId(), ex);
        }
    }

    private record PendingEvent(UUID eventId, UUID paymentId, String topic, String payload) {}
}
