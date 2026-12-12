package com.meshpay.integration;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.meshpay.crypto.HybridCryptoService;
import com.meshpay.crypto.PaymentSerializer;
import com.meshpay.crypto.model.MeshPacket;
import com.meshpay.crypto.model.PaymentInstruction;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.testcontainers.containers.KafkaContainer;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.DockerClientFactory;
import org.testcontainers.utility.DockerImageName;
import org.apache.kafka.clients.admin.AdminClient;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.clients.producer.KafkaProducer;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.common.TopicPartition;
import org.apache.kafka.common.serialization.StringDeserializer;
import org.apache.kafka.common.serialization.StringSerializer;

import java.io.IOException;
import java.net.ServerSocket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Runs packaged MeshPay services against isolated PostgreSQL, Redis, and Kafka containers. */
class MeshPayIT {

    private static final String DB_USER = "meshpay";
    private static final String DB_PASSWORD = "integration-only-password";
    private static final String JWT_SECRET = "meshpay-integration-test-secret-key-32-bytes-minimum";
    private static final List<String> SERVICE_KEYS = List.of(
            "gateway", "auth", "ingestion", "settlement", "fraud", "notification");
    private static final Duration WAIT_LIMIT = Duration.ofSeconds(90);
    private static final ObjectMapper JSON = PaymentSerializer.objectMapper();
    private static final HttpClient HTTP = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(4))
            .build();
    private static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:16-alpine")
            .withDatabaseName("meshpay")
            .withUsername(DB_USER)
            .withPassword(DB_PASSWORD);
    private static final GenericContainer<?> REDIS = new GenericContainer<>(DockerImageName.parse("redis:7.4-alpine"))
            .withExposedPorts(6379);
    private static final KafkaContainer KAFKA = new KafkaContainer(
            DockerImageName.parse("confluentinc/cp-kafka:7.6.1"));

    private static final List<RunningService> SERVICES = new ArrayList<>();
    private static final Map<String, Integer> PORTS = new LinkedHashMap<>();
    private static Path root;
    private static Path resultsFile;
    private static KeyPair encryptionKeyPair;
    private static String baseUrl;
    private static int successes;
    private static int duplicates;
    private static int badPayloads;
    private static int recovered;
    private static int deadLetterObserved;
    private static int retryTopicsObserved;
    private static boolean redisOutageRejected;
    private static boolean correctedReplayRecovered;
    private static boolean highAmountFraudFlagged;
    private static boolean reputationClampedRateLimit;
    private static int reputationInvalidAttempts;
    private static int reputationFlags;
    private static int reputationScore;
    private static int reputationBurstAccepted;
    private static String bridgeToken;
    private static final List<Map<String, Object>> paymentTraces = new ArrayList<>();
    private static final Map<String, String> verifiedMetrics = new LinkedHashMap<>();

    @BeforeAll
    static void startMeshPay() throws Exception {
        root = Path.of(System.getProperty("meshpay.root")).toAbsolutePath().normalize();
        resultsFile = root.resolve("integration-tests/target/e2e-results.json");
        POSTGRES.start();
        REDIS.start();
        KAFKA.start();
        createServiceDatabases();
        encryptionKeyPair = generateEncryptionKey();
        for (String service : List.of("auth", "ingestion", "settlement", "fraud", "notification", "gateway")) {
            PORTS.put(service, randomPort());
        }

        startService("auth", "auth-service", "auth-service", 8081, Map.of(
                "DB_URL", databaseUrl("auth_db"), "DB_USERNAME", DB_USER, "DB_PASSWORD", DB_PASSWORD,
                "JWT_SECRET", JWT_SECRET));
        startService("ingestion", "ingestion-service", "ingestion-service", 8082, Map.ofEntries(
                Map.entry("DB_URL", databaseUrl("ingestion_db")),
                Map.entry("DB_USERNAME", DB_USER), Map.entry("DB_PASSWORD", DB_PASSWORD),
                Map.entry("JWT_SECRET", JWT_SECRET),
                Map.entry("MESH_CRYPTO_PRIVATE_KEY",
                        Base64.getEncoder().encodeToString(encryptionKeyPair.getPrivate().getEncoded())),
                Map.entry("REDIS_HOST", REDIS.getHost()),
                Map.entry("REDIS_PORT", REDIS.getMappedPort(6379).toString()),
                Map.entry("SPRING_DATA_REDIS_TIMEOUT", "1s"),
                Map.entry("SPRING_DATA_REDIS_CONNECT_TIMEOUT", "1s"),
                Map.entry("KAFKA_BOOTSTRAP_SERVERS", KAFKA.getBootstrapServers()),
                Map.entry("SETTLEMENT_SERVICE_URI", "http://127.0.0.1:" + PORTS.get("settlement")),
                Map.entry("FRAUD_SERVICE_URI", "http://127.0.0.1:" + PORTS.get("fraud")),
                Map.entry("NOTIFICATION_SERVICE_URI", "http://127.0.0.1:" + PORTS.get("notification"))));
        startService("settlement", "settlement-service", "settlement-service", 8083, Map.of(
                "DB_URL", databaseUrl("settlement_db"), "DB_USERNAME", DB_USER, "DB_PASSWORD", DB_PASSWORD,
                "KAFKA_BOOTSTRAP_SERVERS", KAFKA.getBootstrapServers()));
        startService("fraud", "fraud-service", "fraud-service", 8084, Map.of(
                "DB_URL", databaseUrl("fraud_db"), "DB_USERNAME", DB_USER, "DB_PASSWORD", DB_PASSWORD,
                "REDIS_HOST", REDIS.getHost(), "REDIS_PORT", REDIS.getMappedPort(6379).toString(),
                "KAFKA_BOOTSTRAP_SERVERS", KAFKA.getBootstrapServers()));
        startService("notification", "notification-service", "notification-service", 8085, Map.of(
                "DB_URL", databaseUrl("notification_db"), "DB_USERNAME", DB_USER, "DB_PASSWORD", DB_PASSWORD,
                "KAFKA_BOOTSTRAP_SERVERS", KAFKA.getBootstrapServers()));

        // Ports are allocated by the OS before service startup and provided through SERVER_PORT.
        startGateway();
        baseUrl = "http://127.0.0.1:" + PORTS.get("gateway");
        registerAndAuthenticateBridge();
    }

    @AfterAll
    static void stopMeshPay() throws Exception {
        List<String> diagnostics = new ArrayList<>();
        for (int index = SERVICES.size() - 1; index >= 0; index--) {
            RunningService service = SERVICES.get(index);
            stop(service);
            diagnostics.add(service.key + " log: " + scrub(service.logPath.toString()));
        }
        if (POSTGRES.isRunning()) POSTGRES.stop();
        if (REDIS.isRunning()) REDIS.stop();
        if (KAFKA.isRunning()) KAFKA.stop();
        writeResults(diagnostics);
    }

    @Test
    void realGatewayToSettlementFraudAndNotificationFlowRecoversAndHandlesDuplicates() throws Exception {
        verifyHighAmountFraud();
        for (int round = 1; round <= 3; round++) {
            long startedAt = System.nanoTime();
            PaymentSubmission payment = submitPayment(1_000L + round, "success-" + round);
            await(() -> finalPaymentStatus(payment.paymentId).equals("SETTLED"),
                    "payment " + payment.paymentId + " to settle");
            await(() -> fraudProcessed(payment.paymentId), "fraud status for " + payment.paymentId);
            await(() -> notificationProcessed(payment.paymentId), "notification status for " + payment.paymentId);
            successes++;
            JsonNode evidence = paymentStatus(payment.paymentId);
            assertEquals("SETTLED", evidence.path("status").asText());
            assertTrue(evidence.path("createdPublished").asBoolean(), "ingestion outbox should be published");
            assertTrue(evidence.path("resultPublished").asBoolean(), "settlement outbox should be published");
            assertTrue(evidence.path("fraudEvaluated").asBoolean(), "fraud consumer should finish");
            assertTrue(evidence.path("notified").asBoolean(), "notification consumer should finish");
            assertEquals(2, evidence.path("ledger").size(), "settled payments need balanced debit/credit evidence");
            assertOutboxContracts(payment.paymentId, payment.correlationId);
            Map<String, Object> trace = new LinkedHashMap<>();
            trace.put("paymentId", payment.paymentId);
            trace.put("correlationId", payment.correlationId);
            trace.put("stages", Map.of(
                    "gatewayAuth", "authenticated",
                    "ingestion", evidence.path("createdPublished").asBoolean(),
                    "settlement", evidence.path("status").asText(),
                    "settlementOutbox", evidence.path("resultPublished").asBoolean(),
                    "fraud", evidence.path("fraudEvaluated").asBoolean(),
                    "notification", evidence.path("notified").asBoolean(),
                    "ledgerEntries", evidence.path("ledger").size()));
            trace.put("elapsedMs", TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedAt));
            paymentTraces.add(trace);
            assertStablePartitionForDuplicateOutboxMessage(payment.paymentId);
        }

        PaymentSubmission duplicate = submitPayment(2_000L, "duplicate-same-request");
        await(() -> finalPaymentStatus(duplicate.paymentId).equals("SETTLED"), "duplicate fixture payment");
        HttpResponse<String> duplicateResponse = postPacket(duplicate.requestBody, UUID.randomUUID().toString());
        assertEquals(409, duplicateResponse.statusCode(), "the same encrypted packet must be idempotently rejected");
        duplicates++;

        HttpResponse<String> badPayload = postPacket(packetRequest("not-base64", "bad-payload"), UUID.randomUUID().toString());
        assertEquals(400, badPayload.statusCode(), "malformed encrypted payload must be rejected");
        badPayloads++;

        verifyRedisFailsClosed();
        PaymentSubmission kafkaRecovery = verifyKafkaOutboxRecovers();
        await(() -> finalPaymentStatus(kafkaRecovery.paymentId).equals("SETTLED"),
                "payment to recover after Kafka is restored");
        recovered++;

        stopService("settlement");
        PaymentSubmission queued = submitPayment(3_000L, "settlement-outage-recovery");
        await(() -> paymentStatus(queued.paymentId).path("status").asText().equals("PENDING"),
                "payment to stay pending while settlement is offline");
        assertTrue(outboxRowCount("ingestion_db", queued.paymentId) > 0,
                "accepted payment must remain durable in ingestion outbox during settlement outage");
        startService("settlement", "settlement-service", "settlement-service", 8083, Map.of(
                "DB_URL", databaseUrl("settlement_db"), "DB_USERNAME", DB_USER, "DB_PASSWORD", DB_PASSWORD,
                "KAFKA_BOOTSTRAP_SERVERS", KAFKA.getBootstrapServers()));
        await(() -> finalPaymentStatus(queued.paymentId).equals("SETTLED"),
                "outbox event to recover after settlement restarts");
        recovered++;

        replaySettlementDeadLetter();
        verifyPrometheusMetrics();
        assertEquals(3, successes, "the core end-to-end path must pass three times");
        assertEquals(1, duplicates);
        assertEquals(1, badPayloads);
        assertEquals(2, recovered);
        assertEquals(1, deadLetterObserved);
        assertEquals(2, retryTopicsObserved);
        assertTrue(redisOutageRejected);
        assertTrue(correctedReplayRecovered);
        verifyReputationClampsRateLimit();
    }

    private static void registerAndAuthenticateBridge() throws Exception {
        bridgeToken = registerBridgeAndLogin("bridge-integration", "bridge-integration-user");
    }

    private static String registerBridgeAndLogin(String bridgeId, String identifier) throws Exception {
        String authUrl = baseGatewayUri() + "/api/v1/auth";
        String secret = UUID.randomUUID() + "-Integration!";
        HttpResponse<String> register = postJson(authUrl + "/bridges/register", """
                {"bridgeId":"%s","credentialIdentifier":"%s","secret":"%s"}
                """.formatted(bridgeId, identifier, secret), null);
        assertTrue(register.statusCode() == 201 || register.statusCode() == 409,
                "bridge registration response was " + register.statusCode() + ": " + scrub(register.body()));
        HttpResponse<String> login = postJson(authUrl + "/login", """
                {"credentialIdentifier":"%s","secret":"%s"}
                """.formatted(identifier, secret), null);
        assertEquals(200, login.statusCode(), "auth service login through gateway failed: " + scrub(login.body()));
        String token = JSON.readTree(login.body()).path("accessToken").asText();
        assertFalse(token.isBlank(), "auth response must contain a bearer token");
        return token;
    }

    private static PaymentSubmission submitPayment(long amountMinor, String nonce) throws Exception {
        String body = packetRequest(encryptedPacket(amountMinor, nonce), nonce);
        String correlationId = UUID.randomUUID().toString();
        HttpResponse<String> response = postPacket(body, correlationId);
        assertEquals(202, response.statusCode(), "packet ingestion failed: " + scrub(response.body()));
        String packetId = JSON.readTree(response.body()).path("packetId").asText();
        assertNotNull(packetId);
        return new PaymentSubmission(packetId, body, correlationId);
    }

    private static String encryptedPacket(long amountMinor, String nonce) throws Exception {
        PaymentInstruction instruction = new PaymentInstruction("user-123", "user-456", amountMinor,
                nonce, Instant.now());
        MeshPacket packet = HybridCryptoService.encrypt(instruction, encryptionKeyPair.getPublic());
        return Base64.getEncoder().encodeToString(JSON.writeValueAsBytes(packet));
    }

    private static String packetRequest(String encryptedPayload, String nonce) throws Exception {
        return packetRequest(encryptedPayload, nonce, "bridge-integration");
    }

    private static String packetRequest(String encryptedPayload, String nonce, String bridgeId) throws Exception {
        return JSON.writeValueAsString(Map.of(
                "encryptedPayload", encryptedPayload,
                "bridgeId", bridgeId,
                "timestamp", Instant.now().toString(),
                "senderId", "user-123",
                "recipientId", "user-456",
                "type", "PAYMENT"));
    }

    private static HttpResponse<String> postPacket(String body, String correlationId) throws Exception {
        return postPacket(body, correlationId, bridgeToken);
    }

    private static HttpResponse<String> postPacket(String body, String correlationId, String token) throws Exception {
        return HTTP.send(HttpRequest.newBuilder(URI.create(baseGatewayUri() + "/api/v1/packets"))
                .timeout(Duration.ofSeconds(10))
                .header("Content-Type", "application/json")
                .header("Authorization", "Bearer " + token)
                .header("X-Correlation-ID", correlationId)
                .POST(HttpRequest.BodyPublishers.ofString(body))
                .build(), HttpResponse.BodyHandlers.ofString());
    }

    private static HttpResponse<String> postJson(String url, String body, String token) throws Exception {
        HttpRequest.Builder request = HttpRequest.newBuilder(URI.create(url))
                .timeout(Duration.ofSeconds(10))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body));
        if (token != null) request.header("Authorization", "Bearer " + token);
        return HTTP.send(request.build(), HttpResponse.BodyHandlers.ofString());
    }

    private static JsonNode paymentStatus(String paymentId) {
        return getJson(baseGatewayUri() + "/api/v1/packets/" + paymentId);
    }

    private static String finalPaymentStatus(String paymentId) {
        JsonNode status = paymentStatus(paymentId);
        return status.path("status").asText("UNKNOWN");
    }

    private static boolean fraudProcessed(String paymentId) {
        return getJson("http://127.0.0.1:" + PORTS.get("fraud") + "/internal/payments/" + paymentId)
                .path("processed").asBoolean(false);
    }

    private static void verifyHighAmountFraud() throws Exception {
        PaymentSubmission payment = submitPayment(100_000L, "high-amount-" + UUID.randomUUID());
        await(() -> finalPaymentStatus(payment.paymentId).equals("SETTLED"),
                "high-amount payment to settle");
        await(() -> fraudProcessed(payment.paymentId), "high-amount payment to reach fraud service");
        JsonNode fraudStatus = getJson("http://127.0.0.1:" + PORTS.get("fraud")
                + "/internal/payments/" + payment.paymentId);
        assertEquals("HIGH", fraudStatus.path("risk").asText(),
                "amounts at or above the high-risk threshold must be flagged");
        assertTrue(fraudFlagReasons(payment.paymentId).contains("HIGH_AMOUNT"),
                "fraud flag should explain that the amount crossed the threshold");
        highAmountFraudFlagged = true;
    }

    private static String fraudFlagReasons(String paymentId) throws Exception {
        try (Connection connection = DriverManager.getConnection(databaseUrl("fraud_db"), DB_USER, DB_PASSWORD);
             var statement = connection.prepareStatement(
                     "SELECT reasons FROM fraud_flags WHERE payment_id = ?")) {
            statement.setObject(1, UUID.fromString(paymentId));
            try (var result = statement.executeQuery()) {
                assertTrue(result.next(), "high-amount fraud flag should be persisted");
                return result.getString("reasons");
            }
        }
    }

    private static boolean notificationProcessed(String paymentId) {
        return getJson("http://127.0.0.1:" + PORTS.get("notification") + "/internal/payments/" + paymentId)
                .path("processed").asBoolean(false);
    }

    private static JsonNode getJson(String url) {
        try {
            HttpRequest.Builder request = HttpRequest.newBuilder(URI.create(url))
                    .timeout(Duration.ofSeconds(5)).GET();
            if (url.startsWith(baseGatewayUri())) {
                request.header("Authorization", "Bearer " + bridgeToken)
                        .header("X-Correlation-ID", UUID.randomUUID().toString());
            }
            HttpResponse<String> response = HTTP.send(request.build(), HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() < 200 || response.statusCode() >= 300) return JSON.createObjectNode();
            return JSON.readTree(response.body());
        } catch (Exception ignored) {
            return JSON.createObjectNode();
        }
    }

    private static void replaySettlementDeadLetter() throws Exception {
        String topic = "payment.created-settlement-service-dlt";
        UUID paymentId = UUID.randomUUID();
        UUID eventId = UUID.randomUUID();
        String key = paymentId.toString();
        String correlationId = "e2e-replay-" + UUID.randomUUID();
        String recoveredEvent = paymentCreatedEvent(eventId, paymentId, correlationId);
        Path payloadFile = root.resolve("integration-tests/target/replay-event-" + eventId + ".json");
        Files.createDirectories(payloadFile.getParent());
        Files.writeString(payloadFile, recoveredEvent, StandardCharsets.UTF_8);
        JsonNode invalidEvent = JSON.readTree(recoveredEvent);
        ((com.fasterxml.jackson.databind.node.ObjectNode) invalidEvent).put("eventType", "PaymentCreatedBroken");
        try (KafkaProducer<String, String> producer = new KafkaProducer<>(
                Map.of("bootstrap.servers", KAFKA.getBootstrapServers(), "acks", "all"),
                new StringSerializer(), new StringSerializer())) {
            producer.send(new ProducerRecord<>("payment.created", key, JSON.writeValueAsString(invalidEvent)))
                    .get(10, TimeUnit.SECONDS);
        }
        String retry0 = "payment.created-settlement-service-retry-0";
        String retry1 = "payment.created-settlement-service-retry-1";
        awaitDeadLetter(retry0, key, 1);
        awaitDeadLetter(retry1, key, 1);
        retryTopicsObserved = 2;
        ConsumerRecord<String, String> parked = awaitDeadLetter(topic, key, 1);
        deadLetterObserved++;
        com.meshpay.events.ReplayDeadLetter.main(new String[]{KAFKA.getBootstrapServers(), topic,
                Integer.toString(parked.partition()), Long.toString(parked.offset()), payloadFile.toString()});
        await(() -> settlementStatus(paymentId.toString()).path("status").asText().equals("SETTLED"),
                "corrected DLT replay to settle");
        await(() -> fraudProcessed(paymentId.toString()), "fraud consumer to process recovered replay");
        await(() -> notificationProcessed(paymentId.toString()), "notification consumer to process recovered replay");
        assertEquals(2, settlementLedger(paymentId.toString()).size());
        assertEquals(1, databaseCount("settlement_db", "SELECT COUNT(*) FROM processed_events WHERE event_id = ?", eventId));
        assertEquals(2, databaseCount("settlement_db", "SELECT COUNT(*) FROM ledger_entries WHERE payment_id = ?", paymentId));
        JsonNode savedSettlement = outboxPayload("settlement_db", paymentId.toString(), "payment.settled");
        assertEquals(correlationId, savedSettlement.path("correlationId").asText());
        correctedReplayRecovered = true;
    }

    private static String paymentCreatedEvent(UUID eventId, UUID paymentId, String correlationId) throws Exception {
        Instant now = Instant.now();
        return JSON.writeValueAsString(Map.of(
                "eventId", eventId,
                "eventType", "PaymentCreated",
                "eventVersion", 1,
                "occurredAt", now.toString(),
                "correlationId", correlationId,
                "causationId", eventId,
                "source", "integration-test",
                "payload", Map.ofEntries(
                        Map.entry("packetId", paymentId),
                        Map.entry("packetHash", "e2e-" + paymentId),
                        Map.entry("encryptedPayload", "test-only-payload"),
                        Map.entry("bridgeId", "bridge-integration"),
                        Map.entry("type", "PAYMENT"),
                        Map.entry("timestamp", now.toString()),
                        Map.entry("senderId", "user-123"),
                        Map.entry("recipientId", "user-456"),
                        Map.entry("amountMinor", 500),
                        Map.entry("nonce", "replay-" + paymentId),
                        Map.entry("signedAt", now.toString()))));
    }

    private static JsonNode settlementStatus(String paymentId) {
        return getJson("http://127.0.0.1:" + PORTS.get("settlement") + "/internal/payments/" + paymentId);
    }

    private static JsonNode settlementLedger(String paymentId) {
        return getJson("http://127.0.0.1:" + PORTS.get("settlement") + "/internal/payments/" + paymentId + "/ledger");
    }

    private static void verifyRedisFailsClosed() throws Exception {
        long packetsBefore = databaseCount("ingestion_db", "SELECT COUNT(*) FROM packets", null);
        long eventsBefore = databaseCount("ingestion_db", "SELECT COUNT(*) FROM outbox_events", null);
        pause(REDIS.getContainerId());
        try {
            HttpResponse<String> response = postPacket(
                    packetRequest(encryptedPacket(400, "redis-outage-" + UUID.randomUUID()), "redis-outage"),
                    UUID.randomUUID().toString());
            assertEquals(429, response.statusCode(), "Redis outage should fail closed at the rate limiter");
            assertEquals(packetsBefore, databaseCount("ingestion_db", "SELECT COUNT(*) FROM packets", null),
                    "Redis outage must reject before packet persistence");
            assertEquals(eventsBefore, databaseCount("ingestion_db", "SELECT COUNT(*) FROM outbox_events", null),
                    "Redis outage must reject before outbox persistence");
            redisOutageRejected = true;
        } finally {
            unpause(REDIS.getContainerId());
        }
    }

    private static PaymentSubmission verifyKafkaOutboxRecovers() throws Exception {
        pause(KAFKA.getContainerId());
        PaymentSubmission payment;
        try {
            payment = submitPayment(700, "kafka-outage-" + UUID.randomUUID());
            await(() -> unpublishedOutboxCount(payment.paymentId) > 0,
                    "ingestion outbox row to remain unpublished while Kafka is unavailable");
        } finally {
            unpause(KAFKA.getContainerId());
        }
        await(() -> publishedOutboxCount(payment.paymentId) > 0,
                "ingestion outbox publisher to deliver the pending event after Kafka recovers");
        return payment;
    }

    private static void pause(String containerId) {
        DockerClientFactory.instance().client().pauseContainerCmd(containerId).exec();
    }

    private static void unpause(String containerId) {
        DockerClientFactory.instance().client().unpauseContainerCmd(containerId).exec();
    }

    private static long unpublishedOutboxCount(String paymentId) {
        try {
            return databaseCount("ingestion_db",
                    "SELECT COUNT(*) FROM outbox_events WHERE aggregate_id = ? AND published_at IS NULL",
                    UUID.fromString(paymentId));
        } catch (Exception ex) {
            return 0;
        }
    }

    private static long publishedOutboxCount(String paymentId) {
        try {
            return databaseCount("ingestion_db",
                    "SELECT COUNT(*) FROM outbox_events WHERE aggregate_id = ? AND published_at IS NOT NULL",
                    UUID.fromString(paymentId));
        } catch (Exception ex) {
            return 0;
        }
    }

    private static long databaseCount(String database, String sql, UUID id) throws Exception {
        try (Connection connection = DriverManager.getConnection(databaseUrl(database), DB_USER, DB_PASSWORD);
             var statement = connection.prepareStatement(sql)) {
            if (sql.contains("?")) statement.setObject(1, id);
            try (var result = statement.executeQuery()) {
                result.next();
                return result.getLong(1);
            }
        }
    }

    private static ConsumerRecord<String, String> awaitDeadLetter(String topic, String key, int expectedCount)
            throws Exception {
        long deadline = System.nanoTime() + WAIT_LIMIT.toNanos();
        ConsumerRecord<String, String> match = null;
        while (System.nanoTime() < deadline) {
            try (KafkaConsumer<String, String> consumer = new KafkaConsumer<>(
                    Map.of("bootstrap.servers", KAFKA.getBootstrapServers(),
                            "group.id", "meshpay-it-dlt-" + UUID.randomUUID(),
                            "auto.offset.reset", "earliest", "enable.auto.commit", "false"),
                    new StringDeserializer(), new StringDeserializer())) {
                List<TopicPartition> partitions = topicPartitions(topic);
                if (!partitions.isEmpty()) {
                    consumer.assign(partitions);
                    consumer.seekToBeginning(partitions);
                    long pollUntil = System.nanoTime() + Duration.ofSeconds(3).toNanos();
                    int count = 0;
                    while (System.nanoTime() < pollUntil) {
                        for (ConsumerRecord<String, String> record : consumer.poll(Duration.ofMillis(300))) {
                            if (key.equals(record.key())) {
                                count++;
                                match = record;
                            }
                        }
                        if (count >= expectedCount) return match;
                    }
                }
            } catch (Exception ignored) {
                // Retry while Kafka creates the retry and dead-letter topics.
            }
            Thread.sleep(400);
        }
        throw new AssertionError("Expected " + expectedCount + " matching records on " + topic + " for " + key);
    }

    private static List<TopicPartition> topicPartitions(String topic) throws Exception {
        try (AdminClient admin = AdminClient.create(Map.of("bootstrap.servers", KAFKA.getBootstrapServers()))) {
            return admin.describeTopics(List.of(topic)).allTopicNames().get(5, TimeUnit.SECONDS).get(topic)
                    .partitions().stream().map(partition -> new TopicPartition(topic, partition.partition())).toList();
        }
    }

    private static void assertStablePartitionForDuplicateOutboxMessage(String paymentId) throws Exception {
        String payload;
        try (Connection connection = DriverManager.getConnection(databaseUrl("ingestion_db"), DB_USER, DB_PASSWORD);
             var statement = connection.prepareStatement(
                     "SELECT payload FROM outbox_events WHERE aggregate_id = ? AND topic = 'payment.created'")) {
            statement.setObject(1, UUID.fromString(paymentId));
            try (var result = statement.executeQuery()) {
                assertTrue(result.next(), "payment.created outbox event missing for " + paymentId);
                payload = result.getString(1);
            }
        }
        int firstPartition;
        int secondPartition;
        try (KafkaProducer<String, String> producer = new KafkaProducer<>(
                Map.of("bootstrap.servers", KAFKA.getBootstrapServers(), "acks", "all"),
                new StringSerializer(), new StringSerializer())) {
            firstPartition = producer.send(new ProducerRecord<>("payment.created", paymentId, payload))
                    .get(10, TimeUnit.SECONDS).partition();
            secondPartition = producer.send(new ProducerRecord<>("payment.created", paymentId, payload))
                    .get(10, TimeUnit.SECONDS).partition();
        }
        assertEquals(firstPartition, secondPartition,
                "same payment key on one topic must map to the same Kafka partition");
    }

    private static void assertOutboxContracts(String paymentId, String correlationId) throws Exception {
        JsonNode created = outboxPayload("ingestion_db", paymentId, "payment.created");
        JsonNode settled = outboxPayload("settlement_db", paymentId, "payment.settled");
        assertEquals(correlationId, created.path("correlationId").asText(),
                "ingestion should carry the request correlation ID into PaymentCreated");
        assertEquals(paymentId, created.path("payload").path("packetId").asText());
        assertEquals(correlationId, settled.path("correlationId").asText(),
                "settlement should preserve the incoming correlation ID");
        assertEquals(paymentId, settled.path("payload").path("paymentId").asText());
        assertEquals("SETTLED", settled.path("payload").path("status").asText());
    }

    private static JsonNode outboxPayload(String database, String paymentId, String topic) throws Exception {
        try (Connection connection = DriverManager.getConnection(databaseUrl(database), DB_USER, DB_PASSWORD);
             var statement = connection.prepareStatement(
                     "SELECT payload FROM outbox_events WHERE aggregate_id = ? AND topic = ? AND published_at IS NOT NULL")) {
            statement.setObject(1, UUID.fromString(paymentId));
            statement.setString(2, topic);
            try (var result = statement.executeQuery()) {
                assertTrue(result.next(), "published " + topic + " event missing for " + paymentId);
                return JSON.readTree(result.getString(1));
            }
        }
    }

    private static void verifyPrometheusMetrics() throws Exception {
        Map<String, String> metrics = new LinkedHashMap<>();
        for (String service : SERVICE_KEYS) {
            HttpResponse<String> response = HTTP.send(HttpRequest.newBuilder(URI.create(
                            "http://127.0.0.1:" + PORTS.get(service) + "/actuator/prometheus"))
                    .timeout(Duration.ofSeconds(5)).GET().build(), HttpResponse.BodyHandlers.ofString());
            assertEquals(200, response.statusCode(), service + " Prometheus endpoint should be available");
            assertTrue(response.body().contains("jvm_memory_used_bytes"),
                    service + " Prometheus scrape should contain JVM metrics");
            metrics.put(service, "available");
        }
        String settlementMetrics = metricsFor("settlement");
        assertTrue(settlementMetrics.contains("payments_settled_total"),
                "settlement Prometheus scrape should expose settled payment count");
        metrics.put("settlementPaymentsSettled", "observed");
        verifiedMetrics.putAll(metrics);
    }

    private static void verifyReputationClampsRateLimit() throws Exception {
        String bridgeId = "bridge-reputation-it";
        String token = registerBridgeAndLogin(bridgeId, "bridge-reputation-it-user");
        assertEquals(0, bridgeInvalidCount(bridgeId), "reputation scenario starts with no invalid attempts");
        int invalidCount = 0;
        int score = reputationScore(bridgeId);
        while (score > 70) {
            HttpResponse<String> response = postPacket(
                    packetRequest("not-base64", "reputation-invalid-" + UUID.randomUUID(), bridgeId),
                    UUID.randomUUID().toString(), token);
            assertEquals(400, response.statusCode(), "authenticated malformed packet should be rejected");
            reputationInvalidAttempts++;
            int nextInvalidCount = invalidCount + 1;
            await(() -> bridgeInvalidCount(bridgeId) >= nextInvalidCount,
                    "PaymentInvalid to increment the bridge's fraud count");
            invalidCount = nextInvalidCount;
            score = reputationScore(bridgeId);
        }

        await(() -> bridgeFlagCount(bridgeId) >= 3, "three fraud flags to lower bridge reputation to 70");
        score = reputationScore(bridgeId);
        assertTrue(score <= 70, "three repeated-invalid flags should lower reputation to 70 or less");
        assertEquals(5, invalidCount, "three unique invalid-attempt flags require five attempts at threshold 3");
        reputationFlags = bridgeFlagCount(bridgeId);
        reputationScore = score;

        Thread.sleep(2_200);
        for (int index = 0; index < 3; index++) {
            HttpResponse<String> response = postPacket(
                    packetRequest("not-base64", "reputation-burst-" + UUID.randomUUID(), bridgeId),
                    UUID.randomUUID().toString(), token);
            if (index < 2) {
                assertEquals(400, response.statusCode(), "the two clamped burst tokens should be accepted");
                reputationBurstAccepted++;
            } else {
                assertEquals(429, response.statusCode(), "reputation-clamped bucket should reject after two requests");
            }
        }
        assertEquals(2, reputationBurstAccepted,
                "reputation 70 or lower must accept two burst requests before returning 429");
        reputationClampedRateLimit = true;
    }

    private static int bridgeInvalidCount(String bridgeId) {
        try {
            return Math.toIntExact(databaseCount("fraud_db",
                    "SELECT COALESCE(MAX(invalid_count), 0) FROM bridge_invalid_events WHERE bridge_id = '"
                            + bridgeId + "'",
                    null));
        } catch (Exception ex) {
            return 0;
        }
    }

    private static int bridgeFlagCount(String bridgeId) {
        try {
            return Math.toIntExact(databaseCount("fraud_db",
                    "SELECT COUNT(*) FROM fraud_flags WHERE bridge_id = '" + bridgeId + "'", null));
        } catch (Exception ex) {
            return 0;
        }
    }

    private static int reputationScore(String bridgeId) {
        try {
            var result = REDIS.execInContainer("redis-cli", "GET", "meshpay:reputation:" + bridgeId);
            if (result.getExitCode() != 0 || result.getStdout().isBlank()) return 100;
            return Integer.parseInt(result.getStdout().trim());
        } catch (Exception ex) {
            throw new IllegalStateException("Could not read fraud reputation from isolated Redis", ex);
        }
    }

    private static String metricsFor(String service) throws Exception {
        return HTTP.send(HttpRequest.newBuilder(URI.create(
                        "http://127.0.0.1:" + PORTS.get(service) + "/actuator/prometheus"))
                .timeout(Duration.ofSeconds(5)).GET().build(), HttpResponse.BodyHandlers.ofString()).body();
    }

    private static long outboxRowCount(String database, String packetId) throws Exception {
        try (Connection connection = DriverManager.getConnection(databaseUrl(database), DB_USER, DB_PASSWORD);
             var statement = connection.prepareStatement(
                     "SELECT COUNT(*) FROM outbox_events WHERE aggregate_id = ?")) {
            statement.setObject(1, UUID.fromString(packetId));
            try (var result = statement.executeQuery()) {
                result.next();
                return result.getLong(1);
            }
        }
    }

    private static void createServiceDatabases() throws Exception {
        try (Connection connection = DriverManager.getConnection(databaseUrl("postgres"), DB_USER, DB_PASSWORD);
             Statement statement = connection.createStatement()) {
            for (String database : List.of("auth_db", "ingestion_db", "settlement_db", "fraud_db", "notification_db")) {
                statement.execute("CREATE DATABASE " + database);
            }
        }
    }

    private static String databaseUrl(String database) {
        String base = POSTGRES.getJdbcUrl();
        return base.substring(0, base.lastIndexOf('/') + 1) + database;
    }

    private static void startGateway() throws Exception {
        int port = PORTS.get("gateway");
        startService("gateway", "gateway-service", "gateway", port, Map.of(
                "AUTH_SERVICE_URI", "http://127.0.0.1:" + PORTS.get("auth"),
                "INGESTION_SERVICE_URI", "http://127.0.0.1:" + PORTS.get("ingestion")));
    }

    private static void startService(String key, String artifactDirectory, String jarBaseName,
                                     int preferredPort, Map<String, String> environment) throws Exception {
        if (SERVICES.stream().anyMatch(service -> service.key.equals(key))) return;
        Integer assignedPort = PORTS.get(key);
        if (assignedPort == null) {
            assignedPort = preferredPort == 8081 || preferredPort == 8082 || preferredPort == 8083
                    || preferredPort == 8084 || preferredPort == 8085 ? randomPort() : preferredPort;
            PORTS.put(key, assignedPort);
        }
        int port = assignedPort;
        Path jar = root.resolve("services").resolve(artifactDirectory).resolve("target")
                .resolve(jarBaseName + "-0.0.1-SNAPSHOT.jar");
        if (!Files.isRegularFile(jar)) {
            throw new IllegalStateException("Packaged service jar is missing: " + jar
                    + ". Run the reactor through package before Failsafe.");
        }
        Path logs = root.resolve("integration-tests/target/e2e-logs");
        Files.createDirectories(logs);
        Path log = logs.resolve(key + ".log");
        ProcessBuilder builder = new ProcessBuilder(
                javaExecutable(), "-Xms32m", "-Xmx256m", "-XX:MaxMetaspaceSize=128m",
                "-Duser.timezone=UTC", "-jar", jar.toString(), "--server.port=" + port,
                "--management.server.port=" + port);
        builder.directory(root.toFile());
        builder.redirectErrorStream(true);
        builder.redirectOutput(ProcessBuilder.Redirect.appendTo(log.toFile()));
        Map<String, String> processEnvironment = builder.environment();
        processEnvironment.putAll(environment);
        processEnvironment.put("SERVER_PORT", Integer.toString(port));
        processEnvironment.put("JAVA_TOOL_OPTIONS", "-XX:MaxRAMPercentage=65.0");
        Process process = builder.start();
        RunningService service = new RunningService(key, artifactDirectory, jarBaseName, preferredPort,
                Map.copyOf(environment), process, log);
        SERVICES.add(service);
        await(() -> healthy(port), key + " health endpoint");
    }

    private static void stopService(String key) throws Exception {
        RunningService service = SERVICES.stream().filter(candidate -> candidate.key.equals(key))
                .findFirst().orElseThrow();
        stop(service);
        SERVICES.remove(service);
    }

    private static void stop(RunningService service) throws Exception {
        if (!service.process.isAlive()) return;
        service.process.destroy();
        if (!service.process.waitFor(8, TimeUnit.SECONDS)) {
            service.process.destroyForcibly();
            service.process.waitFor(5, TimeUnit.SECONDS);
        }
    }

    private static boolean healthy(int port) {
        try {
            HttpResponse<String> response = HTTP.send(HttpRequest.newBuilder(
                    URI.create("http://127.0.0.1:" + port + "/actuator/health"))
                    .timeout(Duration.ofSeconds(2)).GET().build(), HttpResponse.BodyHandlers.ofString());
            return response.statusCode() == 200;
        } catch (Exception ignored) {
            return false;
        }
    }

    private static void await(BooleanSupplier condition, String description) throws Exception {
        long deadline = System.nanoTime() + WAIT_LIMIT.toNanos();
        while (System.nanoTime() < deadline) {
            if (condition.getAsBoolean()) return;
            Thread.sleep(350);
        }
        String processDetails = SERVICES.stream()
                .map(service -> service.key + " alive=" + service.process.isAlive()
                        + " log=" + service.logPath)
                .toList().toString();
        throw new AssertionError("Timed out waiting for " + description + ". Processes: " + processDetails);
    }

    private static KeyPair generateEncryptionKey() throws Exception {
        KeyPairGenerator generator = KeyPairGenerator.getInstance("RSA");
        generator.initialize(2048);
        return generator.generateKeyPair();
    }

    private static String javaExecutable() {
        String executable = System.getProperty("os.name").toLowerCase().contains("win") ? "java.exe" : "java";
        return Path.of(System.getProperty("java.home"), "bin", executable).toString();
    }

    private static int randomPort() throws IOException {
        try (ServerSocket socket = new ServerSocket(0)) {
            return socket.getLocalPort();
        }
    }

    private static String baseGatewayUri() {
        return "http://127.0.0.1:" + PORTS.get("gateway");
    }

    private static String scrub(String value) {
        if (value == null) return "";
        return value.replaceAll("(?i)(bearer\\s+)[A-Za-z0-9._-]+", "$1[redacted]")
                .replace(JWT_SECRET, "[redacted]")
                .replace(DB_PASSWORD, "[redacted]")
                .replaceAll("[\\r\\n]+", " ");
    }

    private static void writeResults(List<String> diagnostics) throws IOException {
        Files.createDirectories(resultsFile.getParent());
        Map<String, Object> results = new LinkedHashMap<>();
        results.put("runAt", Instant.now().toString());
        results.put("services", List.of("gateway", "auth-service", "ingestion-service", "settlement-service",
                "fraud-service", "notification-service"));
        results.put("successfulEndToEndPayments", successes);
        results.put("duplicateSubmissionsRejected", duplicates);
        results.put("malformedPayloadsRejected", badPayloads);
        results.put("settlementOutageRecoveries", recovered);
        results.put("settlementDeadLetterRecordsObserved", deadLetterObserved);
        results.put("settlementRetryTopicsObserved", retryTopicsObserved);
        results.put("redisOutageRejectedBeforePersistence", redisOutageRejected);
        results.put("correctedDeadLetterReplayRecovered", correctedReplayRecovered);
        results.put("highAmountFraudFlagged", highAmountFraudFlagged);
        results.put("reputationClampedRateLimit", reputationClampedRateLimit);
        results.put("reputationInvalidAttempts", reputationInvalidAttempts);
        results.put("reputationFlags", reputationFlags);
        results.put("reputationScore", reputationScore);
        results.put("reputationBurstAccepted", reputationBurstAccepted);
        results.put("paymentTraces", paymentTraces);
        results.put("prometheusChecks", verifiedMetrics);
        results.put("diagnostics", diagnostics.stream().map(MeshPayIT::scrub).toList());
        Files.writeString(resultsFile, JSON.writerWithDefaultPrettyPrinter().writeValueAsString(results),
                StandardCharsets.UTF_8);
    }

    private record PaymentSubmission(String paymentId, String requestBody, String correlationId) {}

    private record RunningService(String key, String artifactDirectory, String jarBaseName,
                                  int configuredPort, Map<String, String> environment,
                                  Process process, Path logPath) {}
}
