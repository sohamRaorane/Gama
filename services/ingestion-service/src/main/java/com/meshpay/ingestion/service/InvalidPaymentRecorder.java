package com.meshpay.ingestion.service;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.meshpay.ingestion.entity.OutboxEvent;
import com.meshpay.ingestion.repository.OutboxEventRepository;
import java.time.Instant;
import java.util.Map;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * A rejected submission has no payment row. Assign it a separate attempt ID
 * and forward only the authenticated bridge identity and rejection category.
 */
@Service
@RequiredArgsConstructor
public class InvalidPaymentRecorder {

    private final OutboxEventRepository outbox;
    private final ObjectMapper mapper;

    public record InvalidAttempt(String bridgeId, String correlationId, String reason) {}

    @EventListener
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void record(InvalidAttempt attempt) throws JsonProcessingException {
        UUID eventId = UUID.randomUUID();
        UUID attemptId = UUID.randomUUID();
        var event = mapper.createObjectNode();
        event.put("eventId", eventId.toString());
        event.put("eventType", "PaymentInvalid");
        event.put("eventVersion", 1);
        event.put("occurredAt", Instant.now().toString());
        event.put("correlationId", attempt.correlationId());
        event.putNull("causationId");
        event.put("source", "ingestion-service");
        event.set("payload", mapper.valueToTree(Map.of("paymentId", attemptId,
                "bridgeId", attempt.bridgeId(), "reason", attempt.reason())));
        outbox.save(new OutboxEvent(eventId, "PaymentInvalid", "payment.invalid",
                attemptId, mapper.writeValueAsString(event), null, null));
    }
}
