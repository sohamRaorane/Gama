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
import java.security.KeyPairGenerator;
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

    private static final String PAUSED_MESSAGE = "Settlement is paused for this demo. "
            + "The accepted payment remains pending until you resume settlement.";

    private final ObjectMapper objectMapper;
    private final Map<String, SimulationRun> runs = new ConcurrentHashMap<>();

    @Value("${meshpay.gateway-uri:http://localhost:8080}")
    private String gatewayUri;

    @Value("${meshpay.settlement-uri:http://localhost:8083}")
    private String settlementUri;

    @Value("${meshpay.simulation-control-enabled:false}")
    private boolean simulationControlEnabled;

    @Value("${meshpay.simulation-control-token:}")
    private String simulationControlToken;

    public SimulationView create(SimulationRequest request) {
        validate(request);
        if (Boolean.FALSE.equals(request.bridgeAvailable())) {
            return createWithoutBridge(request);
        }
        if ("HIGH_AMOUNT_FRAUD".equals(request.scenario()) && request.amountMinor() < 100_000) {
            throw new IllegalArgumentException("The high-amount fraud demo requires an amount of at least $1,000.");
        }
        if ("SETTLEMENT_INTERRUPTION".equals(request.scenario()) && !simulationControlEnabled) {
            throw new IllegalStateException("Settlement interruption controls are disabled for this simulator.");
        }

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
                    request, Instant.now(), true);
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
            if ("SETTLEMENT_INTERRUPTION".equals(request.scenario())) {
                pauseSettlement(run);
            }
            sender.receive(packet);
            return view(run, null);
        } catch (Exception ex) {
            SimulationRun run = runs.values().stream()
                    .filter(candidate -> candidate.request == request && candidate.settlementPaused)
                    .findFirst().orElse(null);
            if (run != null) {
                try {
                    resumeSettlement(run);
                } catch (Exception resumeFailure) {
                    ex.addSuppressed(resumeFailure);
                }
            }
            throw new IllegalStateException("Could not encrypt or send the simulated payment", ex);
        }
    }

    private SimulationView createWithoutBridge(SimulationRequest request) {
        try {
            KeyPairGenerator keyPairGenerator = KeyPairGenerator.getInstance("RSA");
            keyPairGenerator.initialize(2048);
            var localKeyPair = keyPairGenerator.generateKeyPair();
            PaymentInstruction instruction = new PaymentInstruction(
                    request.senderId(), request.recipientId(), request.amountMinor(),
                    UUID.randomUUID().toString(), Instant.now());
            MeshPacket encrypted = HybridCryptoService.encrypt(instruction, localKeyPair.getPublic());
            MeshPacket packet = new MeshPacket(encrypted.packetId(), encrypted.wrappedAesKey(),
                    encrypted.iv(), encrypted.ciphertext(), 3, encrypted.createdAt());
            SimulationRun run = new SimulationRun(packet.packetId().toString(), null, null,
                    request, Instant.now(), false);

            VirtualDevice sender = new VirtualDevice("sender", false);
            VirtualDevice relayOne = new VirtualDevice("relay-01", false);
            VirtualDevice relayTwo = new VirtualDevice("relay-02", false);
            VirtualDevice relayThree = new VirtualDevice("relay-03", false);
            sender.addNeighbor(relayOne);
            relayOne.addNeighbor(relayTwo);
            relayTwo.addNeighbor(relayThree);
            sender.receive(packet);

            run.hops = List.of(
                    new HopView(sender.getDeviceId(), sender.getPacket(packet.packetId()).ttl(),
                            "Encrypted packet originated on device"),
                    new HopView(relayOne.getDeviceId(), relayOne.getPacket(packet.packetId()).ttl(),
                            "Stored and relayed; TTL decremented"),
                    new HopView(relayTwo.getDeviceId(), relayTwo.getPacket(packet.packetId()).ttl(),
                            "Stored and relayed; TTL decremented"),
                    new HopView(relayThree.getDeviceId(), relayThree.getPacket(packet.packetId()).ttl(),
                            "No bridge in range; packet reached TTL 0"));
            runs.put(run.packetId, run);
            return view(run, null, "No bridge device was found before packet TTL expired. "
                    + "The encrypted packet stayed in the offline mesh; no payment was submitted.");
        } catch (Exception ex) {
            throw new IllegalStateException("Could not create the offline mesh simulation", ex);
        }
    }

    public SimulationView status(String packetId) {
        purgeExpiredRuns();
        SimulationRun run = runs.get(packetId);
        if (run == null) {
            return null;
        }
        if (run.settlementPaused) {
            refreshSettlementPauseState(run);
        }
        if (!run.bridgeFound) {
            return view(run, null, "No bridge device was found before packet TTL expired. "
                    + "The encrypted packet stayed in the offline mesh; no payment was submitted.");
        }
        JsonNode paymentStatus = null;
        String error = run.settlementPaused ? PAUSED_MESSAGE : null;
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

    private void refreshSettlementPauseState(SimulationRun run) {
        try {
            JsonNode controlStatus = RestClient.builder().baseUrl(settlementUri).build().get()
                    .uri("/internal/simulation/settlement/status")
                    .header("X-Simulation-Control-Token", simulationControlToken)
                    .retrieve().body(JsonNode.class);
            if (controlStatus != null && controlStatus.has("paused")) {
                run.settlementPaused = controlStatus.path("paused").asBoolean(run.settlementPaused);
            }
        } catch (Exception ignored) {
            // Preserve the last known pause state if settlement status cannot be checked.
        }
    }

    public SimulationView resumeSettlement(String packetId) {
        SimulationRun run = runs.get(packetId);
        if (run == null) {
            return null;
        }
        if (run.settlementPaused) {
            resumeSettlement(run);
        }
        return status(packetId);
    }

    private void pauseSettlement(SimulationRun run) {
        sendSettlementControl("pause");
        run.settlementPaused = true;
    }

    private void resumeSettlement(SimulationRun run) {
        sendSettlementControl("resume");
        run.settlementPaused = false;
    }

    private void sendSettlementControl(String action) {
        if (!simulationControlEnabled || simulationControlToken == null || simulationControlToken.isBlank()) {
            throw new IllegalStateException("Settlement interruption controls need a local demo token.");
        }
        RestClient.builder().baseUrl(settlementUri).build().post()
                .uri("/internal/simulation/settlement/{action}", action)
                .header("X-Simulation-Control-Token", simulationControlToken)
                .retrieve().toBodilessEntity();
    }

    private SimulationView view(SimulationRun run, JsonNode status) {
        return view(run, status, null);
    }

    private SimulationView view(SimulationRun run, JsonNode status, String error) {
        if (run.settlementPaused) {
            error = PAUSED_MESSAGE;
        }
        String paymentStatus = !run.bridgeFound ? "NO_BRIDGE"
                : status == null ? "PENDING" : status.path("status").asText("PENDING");
        boolean processed = !run.bridgeFound ? false : status == null
                ? false
                : status.path("processed").asBoolean("SETTLED".equals(paymentStatus) || "FAILED".equals(paymentStatus));
        boolean createdPublished = status != null && status.path("createdPublished").asBoolean(false);
        boolean resultPublished = status != null && status.path("resultPublished").asBoolean(false);
        List<Map<String, Object>> ledger = new ArrayList<>();
        if (status != null && status.path("ledger").isArray()) {
            status.path("ledger").forEach(entry -> ledger.add(objectMapper.convertValue(entry, Map.class)));
        }
        List<StageView> stages = run.bridgeFound
                ? List.of(
                        new StageView("Mesh Packet Created", "Encrypted on the sender device", true),
                        new StageView("Ingestion Accepted", "Bridge delivered packet to the gateway", true),
                        new StageView("payment.created", createdPublished
                                ? "Creation event published to Kafka" : "Waiting for creation event",
                                createdPublished),
                        new StageView("Settlement Completed", processed
                                ? "Payment " + paymentStatus.toLowerCase()
                                : run.settlementPaused ? "Settlement paused; payment remains pending"
                                        : "Waiting for settlement",
                                processed),
                        new StageView(paymentStatus.equals("FAILED") ? "payment.failed" : "payment.settled",
                                resultPublished ? "Settlement result published to Kafka"
                                        : "Waiting for settlement result event", resultPublished),
                        new StageView("Fraud Evaluated", status != null && status.path("fraudEvaluated").asBoolean(false)
                                ? "Fraud rules evaluated" : "Waiting for fraud evaluation",
                                status != null && status.path("fraudEvaluated").asBoolean(false)),
                        new StageView("Notification Sent", status != null && status.path("notified").asBoolean(false)
                                ? "Notification recorded" : "Waiting for notification",
                                status != null && status.path("notified").asBoolean(false)))
                : List.of(
                        new StageView("Mesh Packet Created", "Encrypted on the sender device", true),
                        new StageView("Ingestion Accepted", "No bridge was found; packet stayed offline", false),
                        new StageView("payment.created", "Not published because no bridge reached the gateway", false),
                        new StageView("Settlement Completed", "Not submitted for settlement", false),
                        new StageView("payment.settled", "No settlement result was produced", false),
                        new StageView("Fraud Evaluated", "Fraud service did not receive the packet", false),
                        new StageView("Notification Sent", "No payment notification was created", false));
        return new SimulationView(run.packetId, run.bridgeId, run.request.amountMinor(), paymentStatus,
                processed, createdPublished, resultPublished,
                status == null ? "LOW" : status.path("risk").asText("LOW"),
                status == null ? 100 : status.path("reputation").asInt(100),
                Duration.between(run.createdAt, Instant.now()).toMillis(),
                status != null && status.path("fraudEvaluated").asBoolean(false),
                status != null && status.path("notified").asBoolean(false),
                status == null ? 0 : status.path("count").asInt(0),
                stages, run.hops, ledger, error, run.createdAt.toString(), run.settlementPaused);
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

    public record SimulationRequest(String senderId, String recipientId, long amountMinor,
                                    Boolean bridgeAvailable, String scenario) {}

    public record SimulationView(String packetId, String bridgeId, long amountMinor, String status,
                                 boolean processed, boolean createdPublished, boolean resultPublished,
                                 String risk, int reputation, long elapsedMs,
                                 boolean fraudEvaluated, boolean notified,
                                 int count, List<StageView> stages, List<HopView> hops,
                                 List<Map<String, Object>> ledger, String error, String startedAt,
                                 boolean settlementPaused) {}

    public record StageView(String name, String detail, boolean complete) {}

    public record HopView(String deviceId, int ttl, String detail) {}

    private static final class SimulationRun {
        private volatile String packetId;
        private final String token;
        private final String bridgeId;
        private final SimulationRequest request;
        private final Instant createdAt;
        private final boolean bridgeFound;
        private volatile List<HopView> hops = List.of();
        private volatile boolean settlementPaused;

        private SimulationRun(String packetId, String token, String bridgeId,
                              SimulationRequest request, Instant createdAt, boolean bridgeFound) {
            this.packetId = packetId;
            this.token = token;
            this.bridgeId = bridgeId;
            this.request = request;
            this.createdAt = createdAt;
            this.bridgeFound = bridgeFound;
        }
    }
}
