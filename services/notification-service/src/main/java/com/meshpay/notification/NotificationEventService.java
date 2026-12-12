package com.meshpay.notification;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.UUID;

@Service
@RequiredArgsConstructor
public class NotificationEventService {

    private final JdbcTemplate jdbcTemplate;
    private final ObjectMapper objectMapper;

    @Transactional
    public void process(String eventJson) {
        try {
            JsonNode event = objectMapper.readTree(eventJson);
            UUID eventId = UUID.fromString(event.path("eventId").asText());
            String eventType = event.path("eventType").asText();
            JsonNode payload = event.path("payload");
            String paymentIdValue = payload.hasNonNull("paymentId")
                    ? payload.path("paymentId").asText()
                    : payload.path("packetId").asText();
            UUID paymentId = UUID.fromString(paymentIdValue);
            String status = switch (eventType) {
                case "PaymentSettled" -> "SETTLED";
                case "PaymentFailed" -> "FAILED";
                case "FraudFlagged" -> "FRAUD_FLAGGED";
                default -> throw new IllegalArgumentException("Unsupported notification event: " + eventType);
            };

            int inserted = jdbcTemplate.update("""
                    INSERT INTO processed_events (event_id, event_type)
                    VALUES (?, ?)
                    ON CONFLICT (event_id) DO NOTHING
                    """, eventId, eventType);
            if (inserted == 0) {
                return;
            }

            jdbcTemplate.update("""
                    INSERT INTO notifications (notification_id, event_id, payment_id, notification_type, status)
                    VALUES (?, ?, ?, ?, ?)
                    """, UUID.randomUUID(), eventId, paymentId, eventType, status);
            jdbcTemplate.update("""
                    INSERT INTO payment_status (payment_id, status, risk, notification_count, updated_at)
                    VALUES (?, ?, ?, 1, NOW())
                    ON CONFLICT (payment_id) DO UPDATE SET
                        -- A later alert adds risk information to a terminal payment.
                        status = CASE WHEN payment_status.status IN ('SETTLED', 'FAILED')
                                      THEN payment_status.status ELSE EXCLUDED.status END,
                        risk = CASE WHEN EXCLUDED.risk = 'HIGH' THEN 'HIGH' ELSE payment_status.risk END,
                        notification_count = payment_status.notification_count + 1,
                        updated_at = NOW()
                    """, paymentId, status, payload.path("risk").asText("LOW"));
        } catch (Exception ex) {
            throw new IllegalStateException("Could not process notification event", ex);
        }
    }
}
