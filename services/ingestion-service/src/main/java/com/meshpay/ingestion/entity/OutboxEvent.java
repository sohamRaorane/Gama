package com.meshpay.ingestion.entity;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import java.time.Instant;
import java.util.UUID;
import lombok.AllArgsConstructor;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;
import org.hibernate.annotations.CreationTimestamp;

/**
 * Durable event record written in the same transaction as packet acceptance.
 * A later publisher can retry unpublished rows without losing the accepted payment.
 */
@Entity
@Table(name = "outbox_events")
@Getter
@Setter
@NoArgsConstructor
@AllArgsConstructor
public class OutboxEvent {

    @Id
    @Column(name = "event_id", nullable = false, updatable = false)
    private UUID eventId;

    @Column(name = "event_type", nullable = false, length = 100)
    private String eventType;

    @Column(name = "topic", nullable = false, length = 100)
    private String topic;

    @Column(name = "aggregate_id", nullable = false)
    private UUID aggregateId;

    @Column(name = "payload", nullable = false, columnDefinition = "TEXT")
    private String payload;

    @CreationTimestamp
    @Column(name = "created_at", nullable = false, updatable = false)
    private Instant createdAt;

    @Column(name = "published_at")
    private Instant publishedAt;

    /**
     * Creates the pending outbox record for an accepted packet.
     *
     * @param eventId stable identity retained across publisher retries
     * @param packetId identifier used as the payment aggregate key
     * @param payload serialized event payload
     */
    public static OutboxEvent paymentCreated(UUID eventId, UUID packetId, String payload) {
        return new OutboxEvent(
                eventId,
                "PaymentCreated",
                "payment.created",
                packetId,
                payload,
                null,
                null
        );
    }
}
