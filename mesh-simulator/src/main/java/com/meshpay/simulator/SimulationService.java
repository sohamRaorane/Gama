package com.meshpay.simulator;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.meshpay.crypto.HybridCryptoService;
import com.meshpay.crypto.PaymentSerializer;
import com.meshpay.crypto.model.MeshPacket;
import com.meshpay.crypto.model.PaymentInstruction;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Service;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientResponseException;
import org.springframework.scheduling.annotation.Scheduled;

import java.security.KeyFactory;
import java.security.spec.X509EncodedKeySpec;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.time.Duration;

@Service
@RequiredArgsConstructor
public class SimulationService {

    private final ObjectMapper objectMapper;
    private final Map<String, SimulationRun> runs = new ConcurrentHashMap<>();

    @Value("${meshpay.gateway-uri:http://localhost:8080}")
    private String gatewayUri;

    public SimulationView create(SimulationRequest request) {
        validate(request);
        RestClient gateway = RestClient.builder().baseUrl(gatewayUri).build();
        String bridgeId = "bridge-" + UUID.randomUUID().toString().substring(0, 8);
        String credentialIdentifier = "meshpay-demo-" + UUID.randomUUID();
        String secret = UUID.randomUUID() + "-Demo!";

        gateway.post().uri("/api/v1/auth/bridges/register")
                .contentType(MediaType.APPLICATION_JSON)
                .body(Map.of("bridgeId", bridgeId, "credentialIdentifier", credentialIdentifier, "secret", secret))
                .retrieve().toBodilessEntity();

        JsonNode tokenResponse = gateway.post().uri("/api/v1/auth/login")
                .contentType(MediaType.APPLICATION_JSON)
                .body(Map.of("credentialIdentifier", credentialIdentifier, "secret", secret))
                .retrieve().body(JsonNode.class);
        String token = requiredText(tokenResponse, "accessToken");
        JsonNode keyResponse = gateway.get().uri("/api/v1/packets/public-key")
                .header(HttpHeaders.AUTHORIZATION, "Bearer " + token)
                .retrieve().body(JsonNode.class);
        String encodedKey = requiredText(keyResponse, "publicKey");

        try {
            byte[] keyBytes = Base64.getDecoder().decode(encodedKey);
            var publicKey = KeyFactory.getInstance("RSA").generatePublic(new X509EncodedKeySpec(keyBytes));
            PaymentInstruction instruction = new PaymentInstruction(
                    request.senderId(), request.recipientId(), request.amountMinor(),
                    UUID.randomUUID().toString(), Instant.now());
            MeshPacket encrypted = HybridCryptoService.encrypt(instruction, publicKey);
            MeshPacket packet = new MeshPacket(encrypted.packetId(), encrypted.wrappedAesKey(),
                    encrypted.iv(), encrypted.ciphertext(), 3, encrypted.createdAt());
            SimulationRun run = new SimulationRun(packet.packetId().toString(), token, bridgeId,
                    request, Instant.now());
            VirtualDevice sender = new VirtualDevice("sender", false);
            VirtualDevice relayOne = new VirtualDevice("relay-01", false);
            VirtualDevice relayTwo = new VirtualDevice("relay-02", false);
            VirtualDevice bridge = new VirtualDevice(bridgeId, true);
            sender.addNeighbor(relayOne);
            relayOne.addNeighbor(relayTwo);
            relayTwo.addNeighbor(bridge);
            bridge.setFlushListener(relayed -> {
                String encryptedPayload;
                try {
                    encryptedPayload = Base64.getEncoder().encodeToString(
                            PaymentSerializer.objectMapper().writeValueAsBytes(relayed));
                } catch (Exception ex) {
                    throw new IllegalStateException("Could not serialize the relayed mesh packet", ex);
                }
                run.hops = List.of(
                        new HopView(sender.getDeviceId(), sender.getPacket(packet.packetId()).ttl(),
                                "Originated encrypted packet"),
                        new HopView(relayOne.getDeviceId(), relayOne.getPacket(packet.packetId()).ttl(),
                                "Stored and relayed; TTL decremented"),
                        new HopView(relayTwo.getDeviceId(), relayTwo.getPacket(packet.packetId()).ttl(),
                                "Stored and relayed; TTL decremented"),
                        new HopView(bridgeId, bridge.getPacket(packet.packetId()).ttl(),
                                "Bridge stored packet and flushed to gateway"));
                JsonNode accepted = gateway.post().uri("/api/v1/packets")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .header("X-Correlation-ID", UUID.randomUUID().toString())
                        .body(Map.of("encryptedPayload", encryptedPayload, "bridgeId", bridgeId,
                                "timestamp", Instant.now().toString(), "senderId", request.senderId(),
                                "recipientId", request.recipientId(), "type", "PAYMENT"))
                        .retrieve().body(JsonNode.class);
                if (accepted != null && accepted.hasNonNull("packetId")) {
                    String acceptedPacketId = accepted.path("packetId").asText();
                    runs.remove(run.packetId, run);
                    run.packetId = acceptedPacketId;
                    runs.put(acceptedPacketId, run);
                }
            });
            purgeExpiredRuns();
            runs.put(run.packetId, run);
            sender.receive(packet);
            return view(run, null);
        } catch (Exception ex) {
            throw new IllegalStateException("Could not encrypt or send the simulated payment", ex);
        }
    }

    public SimulationView status(String packetId) {
        purgeExpiredRuns();
        SimulationRun run = runs.get(packetId);
        if (run == null) {
            return null;
        }
        JsonNode paymentStatus = null;
        String error = null;
        try {
            paymentStatus = RestClient.builder().baseUrl(gatewayUri).build().get()
                    .uri("/api/v1/packets/{packetId}", packetId)
                    .header(HttpHeaders.AUTHORIZATION, "Bearer " + run.token)
                    .retrieve().body(JsonNode.class);
        } catch (RestClientResponseException ex) {
            if (ex.getStatusCode().value() >= 500) {
                error = "Payment status service is temporarily unavailable.";
            }
        } catch (Exception ex) {
            error = "Could not reach the payment status service.";
        }
        return view(run, paymentStatus, error);
    }

    private SimulationView view(SimulationRun run, JsonNode status) {
        return view(run, status, null);
    }

    private SimulationView view(SimulationRun run, JsonNode status, String error) {
        String paymentStatus = status == null ? "PENDING" : status.path("status").asText("PENDING");
        boolean processed = status == null
                ? false
                : status.path("processed").asBoolean("SETTLED".equals(paymentStatus) || "FAILED".equals(paymentStatus));
        boolean createdPublished = status != null && status.path("createdPublished").asBoolean(false);
        boolean resultPublished = status != null && status.path("resultPublished").asBoolean(false);
        List<Map<String, Object>> ledger = new ArrayList<>();
        if (status != null && status.path("ledger").isArray()) {
            status.path("ledger").forEach(entry -> ledger.add(objectMapper.convertValue(entry, Map.class)));
        }
        return new SimulationView(run.packetId, run.bridgeId, run.request.amountMinor(), paymentStatus,
                processed, createdPublished, resultPublished,
                status == null ? "LOW" : status.path("risk").asText("LOW"),
                status == null ? 100 : status.path("reputation").asInt(100),
                Duration.between(run.createdAt, Instant.now()).toMillis(),
                status != null && status.path("fraudEvaluated").asBoolean(false),
                status != null && status.path("notified").asBoolean(false),
                status == null ? 0 : status.path("count").asInt(0),
                List.of(
                        new StageView("Mesh Packet Created", "Encrypted on the sender device", true),
                        new StageView("Ingestion Accepted", "Bridge delivered packet to the gateway", true),
                        new StageView("payment.created", createdPublished
                                ? "Creation event published to Kafka" : "Waiting for creation event",
                                createdPublished),
                        new StageView("Settlement Completed", processed
                                ? "Payment " + paymentStatus.toLowerCase() : "Waiting for settlement",
                                processed),
                        new StageView(paymentStatus.equals("FAILED") ? "payment.failed" : "payment.settled",
                                resultPublished ? "Settlement result published to Kafka"
                                        : "Waiting for settlement result event", resultPublished),
                        new StageView("Fraud Evaluated", status != null && status.path("fraudEvaluated").asBoolean(false)
                                ? "Fraud rules evaluated" : "Waiting for fraud evaluation",
                                status != null && status.path("fraudEvaluated").asBoolean(false)),
                        new StageView("Notification Sent", status != null && status.path("notified").asBoolean(false)
                                ? "Notification recorded" : "Waiting for notification",
                                status != null && status.path("notified").asBoolean(false))),
                run.hops, ledger, error, run.createdAt.toString());
    }

    private String requiredText(JsonNode node, String property) {
        String value = node == null ? null : node.path(property).asText(null);
        if (value == null || value.isBlank()) {
            throw new IllegalStateException("Gateway response did not include " + property);
        }
        return value;
    }

    @Scheduled(fixedDelay = 60_000)
    void purgeExpiredRuns() {
        Instant expiration = Instant.now().minus(Duration.ofMinutes(15));
        runs.entrySet().removeIf(entry -> entry.getValue().createdAt.isBefore(expiration));
    }

    private void validate(SimulationRequest request) {
        if (request == null || request.senderId() == null || request.senderId().isBlank()
                || request.recipientId() == null || request.recipientId().isBlank()
                || request.amountMinor() <= 0) {
            throw new IllegalArgumentException("senderId, recipientId and a positive amountMinor are required");
        }
    }

    public record SimulationRequest(String senderId, String recipientId, long amountMinor) {}

    public record SimulationView(String packetId, String bridgeId, long amountMinor, String status,
                                 boolean processed, boolean createdPublished, boolean resultPublished,
                                 String risk, int reputation, long elapsedMs,
                                 boolean fraudEvaluated, boolean notified,
                                 int count, List<StageView> stages, List<HopView> hops,
                                 List<Map<String, Object>> ledger, String error, String startedAt) {}

    public record StageView(String name, String detail, boolean complete) {}

    public record HopView(String deviceId, int ttl, String detail) {}

    private static final class SimulationRun {
        private volatile String packetId;
        private final String token;
        private final String bridgeId;
        private final SimulationRequest request;
        private final Instant createdAt;
        private volatile List<HopView> hops = List.of();

        private SimulationRun(String packetId, String token, String bridgeId,
                              SimulationRequest request, Instant createdAt) {
            this.packetId = packetId;
            this.token = token;
            this.bridgeId = bridgeId;
            this.request = request;
            this.createdAt = createdAt;
        }
    }
}
