package com.meshpay.settlement.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.meshpay.settlement.event.PaymentCreatedEnvelope;
import java.math.BigDecimal;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.DockerImageName;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/** Covers event idempotency, balanced ledger writes and insufficient funds on PostgreSQL. */
@Testcontainers(disabledWithoutDocker = true)
class SettlementServicePostgresTest {

    private static final String DATABASE = "settlement_db";
    private static final String USERNAME = "meshpay";
    private static final String PASSWORD = "meshpay-test";

    @Container
    private static final GenericContainer<?> postgres = new GenericContainer<>(
            DockerImageName.parse("postgres:18"))
            .withEnv("POSTGRES_DB", DATABASE)
            .withEnv("POSTGRES_USER", USERNAME)
            .withEnv("POSTGRES_PASSWORD", PASSWORD)
            .withExposedPorts(5432);

    private static SettlementService settlementService;
    private static JdbcTemplate jdbcTemplate;

    @BeforeAll
    static void initializeDatabase() {
        DriverManagerDataSource dataSource = new DriverManagerDataSource(
                "jdbc:postgresql://" + postgres.getHost() + ":" + postgres.getMappedPort(5432)
                        + "/" + DATABASE,
                USERNAME,
                PASSWORD);
        Flyway.configure().dataSource(dataSource).locations("classpath:db/migration").load().migrate();
        jdbcTemplate = new JdbcTemplate(dataSource);
        settlementService = new SettlementService(
                jdbcTemplate,
                new TransactionTemplate(new DataSourceTransactionManager(dataSource)),
                new ObjectMapper().findAndRegisterModules(),
                new StubRiskCheckService(), event -> {});
    }

    @Test
    void shouldSettleOnceAndWriteBalancedLedgerAndOutbox() {
        UUID paymentId = UUID.randomUUID();
        UUID eventId = UUID.randomUUID();
        BigDecimal senderBefore = balance("user-123");
        BigDecimal recipientBefore = balance("user-456");
        PaymentCreatedEnvelope event = event(eventId, paymentId, 1500L);

        settlementService.process(event);
        settlementService.process(event);

        assertEquals(senderBefore.subtract(new BigDecimal("15.00")), balance("user-123"));
        assertEquals(recipientBefore.add(new BigDecimal("15.00")), balance("user-456"));
        assertEquals(2, ledgerCount(paymentId));
        assertEquals(0, jdbcTemplate.queryForObject(
                "SELECT COALESCE(SUM(CASE WHEN entry_type = 'DEBIT' THEN amount ELSE -amount END), 0) "
                        + "FROM ledger_entries WHERE payment_id = ?", BigDecimal.class, paymentId)
                .compareTo(BigDecimal.ZERO));
        assertEquals(1, jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM outbox_events WHERE aggregate_id = ? AND topic = 'payment.settled'",
                Integer.class, paymentId));
        assertEquals("SETTLED", status(paymentId));
    }

    @Test
    void shouldFailInsufficientBalanceWithoutLedgerEntries() {
        UUID paymentId = UUID.randomUUID();
        BigDecimal senderBefore = balance("user-123");

        settlementService.process(event(UUID.randomUUID(), paymentId, 999_999_999L));

        assertEquals(senderBefore, balance("user-123"));
        assertEquals(0, ledgerCount(paymentId));
        assertEquals("FAILED", status(paymentId));
        assertEquals(1, jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM outbox_events WHERE aggregate_id = ? AND topic = 'payment.failed'",
                Integer.class, paymentId));
    }

    @Test
    void shouldRetryConcurrentSettlementsWithoutLostBalanceUpdates() throws Exception {
        UUID firstPayment = UUID.randomUUID();
        UUID secondPayment = UUID.randomUUID();
        BigDecimal senderBefore = balance("user-123");
        BigDecimal recipientBefore = balance("user-456");
        CountDownLatch ready = new CountDownLatch(2);
        CountDownLatch start = new CountDownLatch(1);

        try (ExecutorService executor = Executors.newFixedThreadPool(2)) {
            Future<?> first = executor.submit(() -> processAtSameTime(
                    event(UUID.randomUUID(), firstPayment, 2500L), ready, start));
            Future<?> second = executor.submit(() -> processAtSameTime(
                    event(UUID.randomUUID(), secondPayment, 2500L), ready, start));
            ready.await();
            start.countDown();
            first.get();
            second.get();
        }

        assertEquals(senderBefore.subtract(new BigDecimal("50.00")), balance("user-123"));
        assertEquals(recipientBefore.add(new BigDecimal("50.00")), balance("user-456"));
        assertEquals("SETTLED", status(firstPayment));
        assertEquals("SETTLED", status(secondPayment));
    }

    @Test
    void shouldRollbackBalancesAndInboxWhenOutboxWriteFails() throws Exception {
        UUID paymentId = UUID.randomUUID();
        UUID eventId = UUID.randomUUID();
        BigDecimal senderBefore = balance("user-123");
        BigDecimal recipientBefore = balance("user-456");
        jdbcTemplate.execute("""
                CREATE FUNCTION reject_settlement_outbox() RETURNS trigger AS $$
                BEGIN RAISE EXCEPTION 'forced outbox failure'; END;
                $$ LANGUAGE plpgsql
                """);
        jdbcTemplate.execute("""
                CREATE TRIGGER reject_settlement_outbox_trigger BEFORE INSERT ON outbox_events
                FOR EACH ROW WHEN (NEW.topic IN ('payment.settled', 'payment.failed'))
                EXECUTE FUNCTION reject_settlement_outbox()
                """);

        try {
            assertThrows(RuntimeException.class,
                    () -> settlementService.process(event(eventId, paymentId, 1500L)));
        } finally {
            jdbcTemplate.execute("DROP TRIGGER reject_settlement_outbox_trigger ON outbox_events");
            jdbcTemplate.execute("DROP FUNCTION reject_settlement_outbox()");
        }

        assertEquals(senderBefore, balance("user-123"));
        assertEquals(recipientBefore, balance("user-456"));
        assertEquals(0, jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM processed_events WHERE event_id = ?", Integer.class, eventId));
        assertEquals(0, ledgerCount(paymentId));
        assertEquals(0, jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM payments WHERE payment_id = ?", Integer.class, paymentId));
    }

    @Test
    void shouldRejectLedgerUpdatesAndDeletes() {
        UUID paymentId = UUID.randomUUID();
        settlementService.process(event(UUID.randomUUID(), paymentId, 100L));

        assertThrows(RuntimeException.class, () -> jdbcTemplate.update(
                "UPDATE ledger_entries SET amount = 0.01 WHERE payment_id = ?", paymentId));
        assertThrows(RuntimeException.class, () -> jdbcTemplate.update(
                "DELETE FROM ledger_entries WHERE payment_id = ?", paymentId));
    }

    private static PaymentCreatedEnvelope event(UUID eventId, UUID paymentId, long amountMinor) {
        PaymentCreatedEnvelope.Payload payload = new PaymentCreatedEnvelope.Payload(
                paymentId, "fingerprint", "encrypted-packet", "bridge-001", "user-123", "user-456",
                "PAYMENT", "2026-12-12T12:00:00Z", amountMinor,
                "nonce-test", "2026-12-12T12:00:00Z");
        return new PaymentCreatedEnvelope(eventId, "PaymentCreated", 1, "2026-12-12T12:00:01Z",
                "trace-123", null, "ingestion-service", payload);
    }

    private static void processAtSameTime(PaymentCreatedEnvelope event,
                                          CountDownLatch ready, CountDownLatch start) {
        ready.countDown();
        try {
            start.await();
            settlementService.process(event);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(ex);
        }
    }

    private static BigDecimal balance(String accountId) {
        return jdbcTemplate.queryForObject("SELECT balance FROM accounts WHERE account_id = ?",
                BigDecimal.class, accountId);
    }

    private static int ledgerCount(UUID paymentId) {
        return jdbcTemplate.queryForObject("SELECT COUNT(*) FROM ledger_entries WHERE payment_id = ?",
                Integer.class, paymentId);
    }

    private static String status(UUID paymentId) {
        return jdbcTemplate.queryForObject("SELECT status FROM payments WHERE payment_id = ?",
                String.class, paymentId);
    }
}
