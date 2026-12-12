package com.meshpay.ingestion.controller;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.meshpay.crypto.HybridCryptoService;
import com.meshpay.crypto.RsaOaepCipher;
import com.meshpay.crypto.model.PaymentInstruction;
import com.meshpay.ingestion.decryption.MeshPacketCodec;
import com.meshpay.ingestion.dto.IngestionRequest;
import io.jsonwebtoken.Jwts;
import io.jsonwebtoken.security.Keys;
import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.time.Instant;
import java.util.Base64;
import java.util.Date;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.RepeatedTest;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

/**
 * Three independent bridges deliver the same ciphertext together. Exercise the
 * real JWT filter, Redis claim, decryption and transaction through the HTTP handler.
 */
@Testcontainers
@SpringBootTest(properties = "meshpay.events.enabled=false")
@AutoConfigureMockMvc
class ConcurrentAcceptanceTest {

    private static final KeyPair KEY_PAIR = RsaOaepCipher.generateKeyPair();
    private static final String SECRET = UUID.randomUUID().toString();

    @Container
    static GenericContainer<?> redis = new GenericContainer<>("redis:8.10.1").withExposedPorts(6379);
    @Container
    static GenericContainer<?> postgres = new GenericContainer<>("postgres:18")
            .withEnv("POSTGRES_PASSWORD", SECRET).withExposedPorts(5432);

    @DynamicPropertySource
    static void configure(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", () -> "jdbc:postgresql://" + postgres.getHost()
                + ":" + postgres.getMappedPort(5432) + "/postgres");
        registry.add("spring.datasource.username", () -> "postgres");
        registry.add("spring.datasource.password", () -> SECRET);
        registry.add("spring.data.redis.host", redis::getHost);
        registry.add("spring.data.redis.port", () -> redis.getMappedPort(6379));
        registry.add("app.jwt.secret", () -> SECRET);
        registry.add("meshpay.crypto.private-key",
                () -> Base64.getEncoder().encodeToString(KEY_PAIR.getPrivate().getEncoded()));
    }

    @Autowired private MockMvc mvc;
    @Autowired private JdbcTemplate database;
    @Autowired private ObjectMapper mapper;
    @Autowired private MeshPacketCodec codec;

    @RepeatedTest(5)
    void shouldAcceptExactlyOneOfThreeSimultaneousDeliveries() throws Exception {
        PaymentInstruction payment = payment();
        String payload = encrypt(payment);
        CyclicBarrier start = new CyclicBarrier(3);
        try (var pool = Executors.newFixedThreadPool(3)) {
            var requests = List.of("bridge-a", "bridge-b", "bridge-c").stream()
                    .map(bridge -> pool.submit(() -> {
                        start.await(10, TimeUnit.SECONDS);
                        return submit(bridge, payload, payment.signedAt());
                    })).toList();
            var statuses = new java.util.ArrayList<Integer>();
            for (var result : requests) {
                statuses.add(result.get(20, TimeUnit.SECONDS));
            }
            assertEquals(List.of(202, 409, 409), statuses.stream().sorted().toList());
        }

        // Changing the ciphertext defeats a packet-hash comparison alone.
        assertEquals(400, submit("bridge-d", encrypt(payment), payment.signedAt()));
        assertEquals(1, database.queryForObject("""
                SELECT count(*) FROM packets p JOIN outbox_events e ON e.aggregate_id = p.packet_id
                WHERE p.payment_nonce = ? AND p.status = 'PENDING' AND e.topic = 'payment.created'
                """, Integer.class, payment.nonce()));
    }

    @Test
    void shouldRollBackThePacketWhenTheOutboxRejectsTheInsert() throws Exception {
        PaymentInstruction payment = payment();
        database.execute("ALTER TABLE outbox_events ADD CONSTRAINT reject_new CHECK (false) NOT VALID");
        try {
            assertEquals(500, submit("bridge-rollback", encrypt(payment), payment.signedAt()));
            assertEquals(0, database.queryForObject("SELECT count(*) FROM packets WHERE payment_nonce = ?",
                    Integer.class, payment.nonce()));
        } finally {
            database.execute("ALTER TABLE outbox_events DROP CONSTRAINT reject_new");
        }
    }

    @Test
    void shouldRecordOnlyTheAuthenticatedBridgeForAnInvalidPayment() throws Exception {
        assertEquals(400, submit("bridge-invalid", "unreadable", Instant.now()));
        assertEquals(1, database.queryForObject("""
                SELECT count(*) FROM outbox_events
                WHERE topic = 'payment.invalid'
                  AND payload::jsonb->'payload'->>'bridgeId' = 'bridge-invalid'
                  AND payload NOT LIKE '%unreadable%'
                """, Integer.class));
    }

    private PaymentInstruction payment() {
        return new PaymentInstruction("user-123", "user-456", 1500, UUID.randomUUID().toString(), Instant.now());
    }

    private String encrypt(PaymentInstruction payment) {
        return codec.encode(HybridCryptoService.encrypt(payment, KEY_PAIR.getPublic()));
    }

    private int submit(String bridge, String payload, Instant timestamp) throws Exception {
        String token = Jwts.builder().issuer("meshpay-auth").subject(bridge)
                .expiration(Date.from(Instant.now().plusSeconds(60)))
                .signWith(Keys.hmacShaKeyFor(SECRET.getBytes(StandardCharsets.UTF_8))).compact();
        IngestionRequest request = new IngestionRequest(payload, bridge, timestamp.toString(),
                "user-123", "user-456", "PAYMENT");
        return mvc.perform(post("/api/v1/packets").contentType("application/json")
                .header("Authorization", "Bearer " + token).content(mapper.writeValueAsBytes(request)))
                .andReturn().getResponse().getStatus();
    }
}
