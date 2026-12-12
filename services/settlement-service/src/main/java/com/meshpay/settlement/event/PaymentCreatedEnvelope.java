package com.meshpay.settlement.event;

import java.util.UUID;

/** Incoming event contract written by the Ingestion Service outbox. */
public record PaymentCreatedEnvelope(
        UUID eventId,
        String eventType,
        int eventVersion,
        String occurredAt,
        String correlationId,
        UUID causationId,
        String source,
        Payload payload
) {
    public record Payload(
            UUID packetId,
            String packetHash,
            String encryptedPayload,
            String bridgeId,
            String senderId,
            String recipientId,
            String type,
            String timestamp,
            long amountMinor,
            String nonce,
            String signedAt
    ) {}
}
