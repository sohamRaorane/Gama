package com.meshpay.ingestion.service;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.meshpay.crypto.model.PaymentInstruction;
import com.meshpay.ingestion.decryption.PacketDecryptionService;
import com.meshpay.ingestion.dto.IngestionRequest;
import com.meshpay.ingestion.dto.IngestionResponse;
import com.meshpay.ingestion.entity.IngestedPacket;
import com.meshpay.ingestion.entity.OutboxEvent;
import com.meshpay.ingestion.exception.DuplicatePacketException;
import com.meshpay.ingestion.exception.InvalidEncryptedPacketException;
import com.meshpay.ingestion.freshness.PacketFreshnessValidator;
import com.meshpay.ingestion.idempotency.IdempotencyService;
import com.meshpay.ingestion.idempotency.PacketFingerprintService;
import com.meshpay.ingestion.repository.IngestedPacketRepository;
import com.meshpay.ingestion.repository.OutboxEventRepository;
import java.util.UUID;
import java.time.Instant;
import org.hibernate.exception.ConstraintViolationException;
import org.springframework.dao.DataIntegrityViolationException;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Core service that handles incoming encrypted mesh packets from bridges.
 * Creates packet metadata and a durable event record, then acknowledges acceptance.
 *
 * Security: validates the authenticated bridgeId (from JWT) against the
 * request body's bridgeId to prevent identity spoofing. A bridge authenticated
 * as bridge-001 cannot submit a packet claiming to be bridge-999.
 *
 * Pipeline (Day 10 → Day 15), in this exact order:
 *
 * <pre>
 *   identity check          (400 spoofing)
 *       ↓
 *   canonical fingerprint   (Day 12, SHA-256)
 *       ↓
 *   Redis idempotency claim (Day 12, SET NX EX → 409 duplicate)
 *       ↓                    ★ claim failure STOPS here: decryption is never reached
 *   freshness validation    (Day 13, clock + window → 400 stale/invalid timestamp)
 *       ↓                    ★ staleness STOPS here: decryption is never reached
 *   HybridCryptoService     (Day 13, decrypt → PaymentInstruction)
 *       ↓
 *   persistence             (packet, nonce and payment.created in one transaction)
 * </pre>
 *
 * Authentication (401) and rate limiting (429) already ran in
 * JwtAuthenticationFilter; bean validation already ran in the controller.
 *
 * The ordering is architectural, not documentary: a duplicate packet costs one
 * Redis round-trip and never triggers RSA/AES work, and a stale packet is
 * rejected before any cryptography runs.
 */
@Service
@RequiredArgsConstructor
public class IngestionService {

    private final IngestedPacketRepository repository;
    private final PacketFingerprintService fingerprintService;
    private final IdempotencyService idempotencyService;
    private final PacketFreshnessValidator freshnessValidator;
    private final PacketDecryptionService decryptionService;
    private final OutboxEventRepository outboxRepository;
    private final ObjectMapper objectMapper;

    /**
     * Accepts an encrypted packet from a bridge, validates identity, claims it in
     * Redis for idempotency, validates freshness, decrypts it, persists it, and
     * returns an acknowledgment.
     *
     * @param request the incoming packet submission (includes body bridgeId + timestamp)
     * @param authenticatedBridgeId the bridgeId extracted from the JWT by the auth filter
     * @return acknowledgment with a unique packetId for correlation
     * @throws IllegalArgumentException if body bridgeId does not match authenticated bridgeId
     * @throws DuplicatePacketException if the packet fingerprint is already claimed in Redis
     * @throws com.meshpay.ingestion.exception.StalePacketException if the packet is outside the freshness window
     * @throws com.meshpay.ingestion.exception.InvalidPacketTimestampException if the timestamp is invalid or too far in the future
     * @throws com.meshpay.ingestion.exception.InvalidEncryptedPacketException if a fresh, claimed packet cannot be decrypted
     */
    @Transactional
    public IngestionResponse ingest(IngestionRequest request, String authenticatedBridgeId) {
        return ingest(request, authenticatedBridgeId, UUID.randomUUID().toString());
    }

    @Transactional
    public IngestionResponse ingest(IngestionRequest request, String authenticatedBridgeId,
                                    String correlationId) {
        // Bridge identity spoofing prevention:
        // The authenticated bridgeId comes from the verified JWT (set by JwtAuthenticationFilter).
        // The body bridgeId is what the bridge claims in its request payload.
        // If they disagree, the bridge is attempting to impersonate another identity.
        if (authenticatedBridgeId == null || !authenticatedBridgeId.equals(request.bridgeId())) {
            throw new IllegalArgumentException(
                    "Bridge identity mismatch: authenticated as '" + authenticatedBridgeId
                            + "' but request claims '" + request.bridgeId() + "'");
        }

        // Day 12, Layer 1: deterministic SHA-256 fingerprint of the logical packet.
        // bridgeId is excluded from the fingerprint, so Bridge A and Bridge B
        // submitting the same packet produce the same packetHash.
        String packetHash = fingerprintService.fingerprint(request);

        // Day 12, Layer 2: atomic SET packet_hash:{packetHash} claimed NX EX ttl.
        // First submission claims the packet and continues; a duplicate never
        // overwrites the claim, never reaches freshness, and never reaches decryption.
        if (!idempotencyService.tryClaim(packetHash)) {
            throw new DuplicatePacketException(packetHash);
        }

        // Day 13, Layer 1: freshness gate (UTC instants, injected Clock, configurable window).
        // Runs AFTER the claim and BEFORE decryption: a stale packet is rejected
        // with 400 without spending any cryptographic work.
        freshnessValidator.validate(request.timestamp());

        // Day 13, Layer 2: decryption — the most expensive step, reachable only when
        // the packet is both unseen (claim won) and fresh. Delegates to
        // HybridCryptoService; failures surface as 400, never as leaked crypto detail.
        PaymentInstruction instruction = decryptionService.decrypt(request);
        // Re-encryption changes the packet fingerprint. Only the decrypted sender,
        // nonce and signing time identify the original payment in that case.
        freshnessValidator.validate(instruction.signedAt().toString());
        if (instruction.nonce().isBlank() || instruction.nonce().length() > 128
                || instruction.senderId().isBlank() || instruction.senderId().length() > 64
                || instruction.receiverId().isBlank() || instruction.receiverId().length() > 64) {
            throw new InvalidEncryptedPacketException("Invalid payment metadata");
        }

        // Persist the packet. bridgeId is now guaranteed to match the JWT identity.
        // timestamp is stored for downstream correlation with the freshness decision.
        IngestedPacket packet = IngestedPacket.create(
                packetHash,
                request.encryptedPayload(),
                request.bridgeId(),
                instruction.senderId(),
                instruction.receiverId(),
                request.type(),
                request.timestamp()
        );

        if ("PAYMENT".equals(packet.getType())) {
            packet.setPaymentNonce(instruction.nonce());
        }

        // Flush the packet insert now so a database-level fingerprint collision can
        // be reported as the same 409 as Redis, even if that Redis claim expired.
        try {
            repository.saveAndFlush(packet);
        } catch (DataIntegrityViolationException ex) {
            String constraint = constraintName(ex);
            if ("uq_packets_packet_hash".equals(constraint)) {
                throw new DuplicatePacketException(packetHash);
            }
            if ("uq_packets_sender_nonce".equals(constraint)) {
                throw new InvalidEncryptedPacketException("Payment nonce already used");
            }
            throw ex;
        }

        // The outbox row shares this transaction with the packet row. If either write
        // fails, Spring rolls both back; Kafka publication is handled in a later phase.
        // HEARTBEAT and STATUS messages must never initiate a transfer.
        if ("PAYMENT".equals(packet.getType())) {
            outboxRepository.save(createPaymentCreatedEvent(packet, instruction, correlationId));
        }

        return IngestionResponse.acknowledged(packet.getPacketId().toString());
    }

    private OutboxEvent createPaymentCreatedEvent(IngestedPacket packet, PaymentInstruction instruction,
                                                  String correlationId) {
        UUID eventId = UUID.randomUUID();
        PaymentCreatedEnvelope event = new PaymentCreatedEnvelope(
                eventId,
                "PaymentCreated",
                1,
                Instant.now().toString(),
                correlationId == null || correlationId.isBlank()
                        ? eventId.toString()
                        : correlationId,
                null,
                "ingestion-service",
                new PaymentCreatedPayload(
                        packet.getPacketId(),
                        packet.getPacketHash(),
                        packet.getEncryptedPayload(),
                        packet.getBridgeId(),
                        packet.getType(),
                        packet.getTimestamp(),
                        instruction.senderId(),
                        instruction.receiverId(),
                        instruction.amountMinor(),
                        instruction.nonce(),
                        instruction.signedAt().toString()
                )
        );
        try {
            return OutboxEvent.paymentCreated(
                    eventId,
                    packet.getPacketId(),
                    objectMapper.writeValueAsString(event)
            );
        } catch (JsonProcessingException ex) {
            throw new IllegalStateException("Could not serialize payment.created outbox payload", ex);
        }
    }

    private String constraintName(DataIntegrityViolationException exception) {
        Throwable cause = exception;
        while (cause != null) {
            if (cause instanceof ConstraintViolationException constraintViolation) {
                return constraintViolation.getConstraintName();
            }
            cause = cause.getCause();
        }
        return null;
    }

    private record PaymentCreatedPayload(
            UUID packetId,
            String packetHash,
            String encryptedPayload,
            String bridgeId,
            String type,
            String timestamp,
            String senderId,
            String recipientId,
            long amountMinor,
            String nonce,
            String signedAt
    ) {}

    private record PaymentCreatedEnvelope(
            UUID eventId,
            String eventType,
            int eventVersion,
            String occurredAt,
            String correlationId,
            UUID causationId,
            String source,
            PaymentCreatedPayload payload
    ) {}
}
