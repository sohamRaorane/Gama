package com.meshpay.fraud;

import com.fasterxml.jackson.databind.JsonNode;
import com.meshpay.events.PaymentMetrics.Outcome;
import org.springframework.context.ApplicationEventPublisher;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.dao.EmptyResultDataAccessException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

@Service
@RequiredArgsConstructor
public class FraudEventService {

    private final JdbcTemplate jdbcTemplate;
    private final ObjectMapper objectMapper;
    private final RedisVelocityCounter velocityCounter;
    private final StringRedisTemplate redisTemplate;
    private final ApplicationEventPublisher events;

    @Value("${meshpay.fraud.velocity-window-seconds:60}")
    private long velocityWindowSeconds;

    @Value("${meshpay.fraud.velocity-threshold:5}")
    private long velocityThreshold;

    @Value("${meshpay.fraud.medium-amount-minor:50000}")
    private long mediumAmountMinor;

    @Value("${meshpay.fraud.high-amount-minor:100000}")
    private long highAmountMinor;

    @Value("${meshpay.fraud.repeated-invalid-threshold:3}")
    private int repeatedInvalidThreshold;

    @Transactional
    public void process(String eventJson) {
        try {
            JsonNode event = objectMapper.readTree(eventJson);
            UUID eventId = UUID.fromString(event.path("eventId").asText());
            String eventType = event.path("eventType").asText();
            JsonNode payload = event.path("payload");
            int inserted = jdbcTemplate.update("""
                    INSERT INTO processed_events(event_id, event_type) VALUES (?, ?)
                    ON CONFLICT (event_id) DO NOTHING
                    """, eventId, eventType);
            if (inserted == 0) {
                return;
            }

            String bridgeId = payload.path("bridgeId").asText(null);
            UUID paymentId = paymentId(payload);
            String correlationId = event.path("correlationId").asText(eventId.toString());
            switch (eventType) {
                case "PaymentCreated" -> processCreated(eventId, correlationId, paymentId, bridgeId, payload);
                case "PaymentSettled" -> processSettled(eventId, correlationId, paymentId, bridgeId, payload);
                case "PaymentFailed" -> upsertPayment(paymentId, bridgeId, payload, "FAILED", "LOW");
                case "PaymentInvalid" -> processInvalid(eventId, correlationId, paymentId, bridgeId, payload);
                default -> throw new IllegalArgumentException("Unsupported fraud event: " + eventType);
            }
        } catch (Exception ex) {
            throw new IllegalStateException("Could not process fraud event", ex);
        }
    }

    private void processCreated(UUID causeId, String correlationId, UUID paymentId,
                                String bridgeId, JsonNode payload) {
        String senderId = senderId(payload);
        long amountMinor = payload.path("amountMinor").asLong(0);
        String risk = amountMinor >= highAmountMinor ? "HIGH"
                : amountMinor >= mediumAmountMinor ? "MEDIUM" : "LOW";
        List<String> reasons = new ArrayList<>();
        if ("HIGH".equals(risk)) {
            reasons.add("HIGH_AMOUNT");
        }
        int invalidCount = invalidCount(bridgeId);
        if (invalidCount >= repeatedInvalidThreshold) {
            risk = "HIGH";
            reasons.add("REPEATED_INVALID_PACKETS");
        }
        upsertPayment(paymentId, bridgeId, payload, "PENDING", risk);
        if ("HIGH".equals(risk)) {
            emitFlag(causeId, correlationId, paymentId, bridgeId, senderId, amountMinor, risk, reasons);
        }
    }

    private void processSettled(UUID causeId, String correlationId, UUID paymentId,
                                String bridgeId, JsonNode payload) {
        String senderId = senderId(payload);
        long amountMinor = payload.path("amountMinor").asLong(0);
        long velocity = velocityCounter.recordSettlement(senderId, causeId.toString(),
                System.currentTimeMillis(), velocityWindowSeconds * 1000);
        List<String> reasons = new ArrayList<>();
        String risk = amountMinor >= highAmountMinor ? "HIGH"
                : amountMinor >= mediumAmountMinor ? "MEDIUM" : "LOW";
        if (amountMinor >= highAmountMinor) {
            reasons.add("HIGH_AMOUNT");
        }
        if (velocity > velocityThreshold) {
            risk = "HIGH";
            reasons.add("SENDER_VELOCITY");
        }
        if (invalidCount(bridgeId) >= repeatedInvalidThreshold) {
            risk = "HIGH";
            reasons.add("REPEATED_INVALID_PACKETS");
        }
        upsertPayment(paymentId, bridgeId, payload, "SETTLED", risk);
        if ("HIGH".equals(risk)) {
            emitFlag(causeId, correlationId, paymentId, bridgeId, senderId, amountMinor, risk, reasons);
        }
    }

    private void processInvalid(UUID causeId, String correlationId, UUID paymentId,
                                String bridgeId, JsonNode payload) {
        if (bridgeId == null || bridgeId.isBlank()) {
            return;
        }
        jdbcTemplate.update("""
                INSERT INTO bridge_invalid_events(bridge_id, invalid_count, updated_at)
                VALUES (?, 1, NOW())
                ON CONFLICT (bridge_id) DO UPDATE SET
                    invalid_count = bridge_invalid_events.invalid_count + 1,
                    updated_at = NOW()
                """, bridgeId);
        if (paymentId != null && invalidCount(bridgeId) >= repeatedInvalidThreshold) {
            String senderId = senderId(payload);
            long amountMinor = payload.path("amountMinor").asLong(0);
            upsertPayment(paymentId, bridgeId, payload, "INVALID", "HIGH");
            emitFlag(causeId, correlationId, paymentId, bridgeId, senderId, amountMinor, "HIGH",
                    List.of("REPEATED_INVALID_PACKETS"));
        }
    }

    private void upsertPayment(UUID paymentId, String bridgeId, JsonNode payload, String status, String risk) {
        if (paymentId == null) {
            return;
        }
        jdbcTemplate.update("""
                INSERT INTO payment_risk(payment_id, sender_id, recipient_id, bridge_id, amount_minor, status, risk)
                VALUES (?, ?, ?, ?, ?, ?, ?)
                ON CONFLICT (payment_id) DO UPDATE SET
                    status = CASE
                        WHEN payment_risk.status IN ('SETTLED', 'FAILED', 'INVALID') THEN payment_risk.status
                        ELSE EXCLUDED.status
                    END,
                    risk = CASE
                        WHEN payment_risk.risk = 'HIGH' OR EXCLUDED.risk = 'HIGH' THEN 'HIGH'
                        WHEN payment_risk.risk = 'MEDIUM' OR EXCLUDED.risk = 'MEDIUM' THEN 'MEDIUM'
                        ELSE 'LOW'
                    END,
                    updated_at = NOW()
                """, paymentId, senderId(payload), recipientId(payload), bridgeId,
                payload.path("amountMinor").asLong(0), status, risk);
    }

    private void emitFlag(UUID causeId, String correlationId, UUID paymentId, String bridgeId,
                          String senderId, long amountMinor,
                          String risk, List<String> reasons) {
        UUID eventId = UUID.nameUUIDFromBytes(
                ("fraud.flagged:" + paymentId).getBytes(StandardCharsets.UTF_8));
        try {
            String payload = objectMapper.writeValueAsString(new FraudFlagPayload(
                    paymentId, bridgeId, senderId, amountMinor, risk, reasons));
            String envelope = objectMapper.writeValueAsString(new FraudFlagEnvelope(
                    eventId, "FraudFlagged", 1, Instant.now().toString(), correlationId,
                    causeId, "fraud-service", objectMapper.readTree(payload)));
            int inserted = jdbcTemplate.update("""
                    INSERT INTO fraud_flags(event_id, payment_id, bridge_id, sender_id, risk, reasons)
                    VALUES (?, ?, ?, ?, ?, ?)
                    ON CONFLICT (payment_id) DO NOTHING
                    """, eventId, paymentId, bridgeId, senderId, risk, String.join(",", reasons));
            if (inserted == 0) {
                return;
            }
            jdbcTemplate.update("""
                    INSERT INTO outbox_events(event_id, event_type, topic, aggregate_id, payload)
                    VALUES (?, 'FraudFlagged', 'fraud.flagged', ?, ?)
                    """, eventId, paymentId, envelope);
            updateReputation(bridgeId, eventId);
            events.publishEvent(Outcome.FLAGGED);
        } catch (Exception ex) {
            throw new IllegalStateException("Could not create fraud flag event", ex);
        }
    }

    private void updateReputation(String bridgeId, UUID eventId) {
        if (bridgeId == null || bridgeId.isBlank()) {
            return;
        }
        DefaultRedisScript<Long> updateScript = new DefaultRedisScript<>("""
                if redis.call('SADD', KEYS[2], ARGV[1]) == 0 then
                    return tonumber(redis.call('GET', KEYS[1]) or '100')
                end
                if redis.call('EXISTS', KEYS[1]) == 0 then
                    redis.call('SET', KEYS[1], 100)
                end
                local score = redis.call('INCRBY', KEYS[1], -10)
                if score < 0 then
                    redis.call('SET', KEYS[1], 0)
                    return 0
                end
                return score
                """, Long.class);
        redisTemplate.execute(updateScript,
                List.of("meshpay:reputation:" + bridgeId, "meshpay:reputation:flags:" + bridgeId),
                eventId.toString());
    }

    private int invalidCount(String bridgeId) {
        if (bridgeId == null || bridgeId.isBlank()) {
            return 0;
        }
        try {
            Integer count = jdbcTemplate.queryForObject(
                    "SELECT invalid_count FROM bridge_invalid_events WHERE bridge_id = ?", Integer.class, bridgeId);
            return count == null ? 0 : count;
        } catch (EmptyResultDataAccessException ex) {
            return 0;
        }
    }

    private UUID paymentId(JsonNode payload) {
        String value = payload.hasNonNull("paymentId")
                ? payload.path("paymentId").asText()
                : payload.path("packetId").asText(null);
        return value == null || value.isBlank() ? null : UUID.fromString(value);
    }

    private String senderId(JsonNode payload) {
        return payload.path("instructionSenderId").asText(payload.path("senderId").asText("unknown"));
    }

    private String recipientId(JsonNode payload) {
        return payload.path("instructionReceiverId").asText(payload.path("recipientId").asText("unknown"));
    }

    private record FraudFlagPayload(UUID paymentId, String bridgeId, String senderId,
                                    long amountMinor, String risk, List<String> reasons) {}

    private record FraudFlagEnvelope(UUID eventId, String eventType, int eventVersion,
                                     String occurredAt, String correlationId, UUID causationId,
                                     String source, JsonNode payload) {}
}
