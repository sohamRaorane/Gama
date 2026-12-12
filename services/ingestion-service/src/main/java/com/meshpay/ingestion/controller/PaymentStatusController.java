package com.meshpay.ingestion.controller;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.meshpay.ingestion.repository.IngestedPacketRepository;
import com.meshpay.ingestion.repository.OutboxEventRepository;
import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.PrivateKey;
import java.security.interfaces.RSAPrivateCrtKey;
import java.security.spec.RSAPublicKeySpec;
import java.time.Duration;
import java.util.Base64;
import java.util.Map;
import java.util.UUID;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.ResponseEntity;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;

/**
 * Reads the owning bridge's view of a payment. Each service is responsible for
 * its own status. A delayed consumer leaves its stage pending on the next poll.
 */
@RestController
@RequestMapping("/api/v1/packets")
@Slf4j
public class PaymentStatusController {

    private final IngestedPacketRepository packets;
    private final OutboxEventRepository outbox;
    private final RestClient client;
    private final String settlement;
    private final String fraud;
    private final String notification;
    private final String publicKey;

    public PaymentStatusController(IngestedPacketRepository packets, OutboxEventRepository outbox,
                                   PrivateKey privateKey,
                                   @Value("${SETTLEMENT_SERVICE_URI:http://localhost:8083}") String settlement,
                                   @Value("${FRAUD_SERVICE_URI:http://localhost:8084}") String fraud,
                                   @Value("${NOTIFICATION_SERVICE_URI:http://localhost:8085}") String notification)
            throws GeneralSecurityException {
        this.packets = packets;
        this.outbox = outbox;
        this.settlement = settlement;
        this.fraud = fraud;
        this.notification = notification;

        // Bound the time spent waiting on a stopped service.
        var factory = new SimpleClientHttpRequestFactory();
        factory.setConnectTimeout(Duration.ofMillis(500));
        factory.setReadTimeout(Duration.ofSeconds(1));
        this.client = RestClient.builder().requestFactory(factory).build();

        RSAPrivateCrtKey rsa = (RSAPrivateCrtKey) privateKey;
        var spec = new RSAPublicKeySpec(rsa.getModulus(), rsa.getPublicExponent());
        this.publicKey = Base64.getEncoder().encodeToString(KeyFactory.getInstance("RSA")
                .generatePublic(spec).getEncoded());
    }

    /** The simulator encrypts locally using the current X.509 public key. */
    @GetMapping("/public-key")
    public Map<String, String> publicKey() {
        return Map.of("publicKey", publicKey);
    }

    @GetMapping("/{id}")
    public ResponseEntity<PaymentStatus> status(@PathVariable UUID id, Authentication bridge,
            @RequestHeader(value = "X-Correlation-ID", required = false) String correlationId) {
        // Unknown IDs and another bridge's packets receive the same response.
        var packet = packets.findByPacketId(id).filter(row -> bridge.getName().equals(row.getBridgeId()));
        if (packet.isEmpty() || !"PAYMENT".equals(packet.get().getType())) {
            return ResponseEntity.notFound().build();
        }

        String trace = correlationId == null ? UUID.randomUUID().toString() : correlationId;
        boolean created = outbox.existsByAggregateIdAndPublishedAtIsNotNull(id);
        String path = "/internal/payments/" + id;
        JsonNode result = read(settlement + path, trace);
        JsonNode risk = read(fraud + path, trace);
        JsonNode delivery = read(notification + path, trace);
        JsonNode ledger = result.path("status").asText().equals("SETTLED")
                ? read(settlement + path + "/ledger", trace) : JsonNodeFactory.instance.arrayNode();
        return ResponseEntity.ok(new PaymentStatus(id, created, result.path("status").asText("PENDING"),
                result.path("published").asBoolean(), risk.path("risk").asText("UNKNOWN"),
                risk.path("processed").asBoolean(), delivery.path("processed").asBoolean(),
                risk.path("reputation").asInt(100),
                ledger.isArray() ? ledger : JsonNodeFactory.instance.arrayNode()));
    }

    private JsonNode read(String url, String trace) {
        try {
            JsonNode body = client.get().uri(url).header("X-Correlation-ID", trace)
                    .retrieve().body(JsonNode.class);
            if (body != null) {
                return body;
            }
        } catch (HttpClientErrorException.NotFound ex) {
            // The consumer may not have committed its first row yet.
        } catch (RestClientException ex) {
            log.atWarn().addKeyValue("correlationId", trace).log("Payment status temporarily unavailable");
        }
        return JsonNodeFactory.instance.objectNode();
    }

    public record PaymentStatus(UUID packetId, boolean createdPublished, String status,
                                boolean resultPublished, String risk, boolean fraudEvaluated,
                                boolean notified, int reputation, JsonNode ledger) {}
}
