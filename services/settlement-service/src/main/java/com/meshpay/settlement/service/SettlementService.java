package com.meshpay.settlement.service;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.meshpay.events.PaymentMetrics.Outcome;
import com.meshpay.settlement.event.PaymentCreatedEnvelope;
import org.springframework.context.ApplicationEventPublisher;
import java.math.BigDecimal;
import java.time.Instant;
import java.util.UUID;
import java.util.logging.Logger;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

/** Applies an idempotent payment event to balances, ledger and settlement outbox. */
@Service
public class SettlementService {

    private static final Logger log = Logger.getLogger(SettlementService.class.getName());
    private static final int MAX_OPTIMISTIC_ATTEMPTS = 3;

    private final JdbcTemplate jdbcTemplate;
    private final TransactionTemplate transactionTemplate;
    private final ObjectMapper objectMapper;
    private final RiskCheckService riskCheckService;
    private final ApplicationEventPublisher events;

    public SettlementService(JdbcTemplate jdbcTemplate,
                             TransactionTemplate transactionTemplate,
                             ObjectMapper objectMapper,
                             RiskCheckService riskCheckService,
                             ApplicationEventPublisher events) {
        this.events = events;
        this.jdbcTemplate = jdbcTemplate;
        this.transactionTemplate = transactionTemplate;
        this.objectMapper = objectMapper;
        this.riskCheckService = riskCheckService;
    }

    /** Retries the entire transaction after a version conflict, never a partial write. */
    public void process(PaymentCreatedEnvelope event) {
        for (int attempt = 1; attempt <= MAX_OPTIMISTIC_ATTEMPTS; attempt++) {
            try {
                transactionTemplate.executeWithoutResult(status -> processOnce(event));
                return;
            } catch (OptimisticConflictException ex) {
                if (attempt == MAX_OPTIMISTIC_ATTEMPTS) {
                    throw ex;
                }
                log.info("Retrying settlement after optimistic conflict; attempt=" + (attempt + 1));
            }
        }
    }

    private void processOnce(PaymentCreatedEnvelope event) {
        int inserted = jdbcTemplate.update("""
                INSERT INTO processed_events (event_id) VALUES (?)
                ON CONFLICT (event_id) DO NOTHING
                """, event.eventId());
        if (inserted == 0) {
            return;
        }

        PaymentCreatedEnvelope.Payload payload = event.payload();
        UUID paymentId = payload.packetId();
        String senderId = payload.senderId();
        String recipientId = payload.recipientId();
        BigDecimal amount = BigDecimal.valueOf(payload.amountMinor(), 2);

        jdbcTemplate.update("""
                INSERT INTO payments (payment_id, sender_id, recipient_id, bridge_id, amount_minor,
                                      status, correlation_id)
                VALUES (?, ?, ?, ?, ?, 'PENDING', ?)
                ON CONFLICT (payment_id) DO NOTHING
                """, paymentId, senderId, recipientId, payload.bridgeId(), payload.amountMinor(),
                event.correlationId());

        String currentStatusValue = jdbcTemplate.queryForObject(
                "SELECT status FROM payments WHERE payment_id = ?", String.class, paymentId);
        PaymentStatus currentStatus = PaymentStatus.valueOf(currentStatusValue);
        if (currentStatus != PaymentStatus.PENDING) {
            return;
        }
        transitionPayment(paymentId, currentStatus, PaymentStatus.PROCESSING);

        if (!riskCheckService.allows(event)) {
            finishFailed(paymentId, event, payload, senderId, recipientId, amount);
            return;
        }

        if (!accountExists(senderId) || !accountExists(recipientId)) {
            finishFailed(paymentId, event, payload, senderId, recipientId, amount);
            return;
        }
        if (senderId.equals(recipientId)) {
            finishFailed(paymentId, event, payload, senderId, recipientId, amount);
            return;
        }

        // Apply both balance changes in stable key order. The version predicate makes
        // concurrent settlements retry from a fresh snapshot; the surrounding transaction
        // rolls back the first update if the second account conflicts.
        Account sender = account(senderId);
        Account recipient = account(recipientId);
        if (sender.balance().compareTo(amount) < 0) {
            finishFailed(paymentId, event, payload, senderId, recipientId, amount);
            return;
        }
        Account first = senderId.compareTo(recipientId) < 0 ? sender : recipient;
        Account second = first == sender ? recipient : sender;
        if (!updateBalance(first, first == sender ? amount.negate() : amount)) {
            throw new OptimisticConflictException();
        }
        if (!updateBalance(second, second == sender ? amount.negate() : amount)) {
            throw new OptimisticConflictException();
        }

        jdbcTemplate.update("""
                INSERT INTO ledger_entries (entry_id, payment_id, account_id, entry_type, amount)
                VALUES (?, ?, ?, 'DEBIT', ?), (?, ?, ?, 'CREDIT', ?)
                """, UUID.randomUUID(), paymentId, senderId, amount,
                UUID.randomUUID(), paymentId, recipientId, amount);
        transitionPayment(paymentId, PaymentStatus.PROCESSING, PaymentStatus.SETTLED);
        saveOutbox(event, paymentId, senderId, recipientId, payload.bridgeId(), amount, "SETTLED");
    }

    private boolean accountExists(String accountId) {
        Integer count = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM accounts WHERE account_id = ?", Integer.class, accountId);
        return count != null && count > 0;
    }

    private Account account(String accountId) {
        return jdbcTemplate.queryForObject("""
                SELECT account_id, balance, version FROM accounts WHERE account_id = ?
                """, (rs, rowNum) -> new Account(rs.getString("account_id"),
                rs.getBigDecimal("balance"), rs.getLong("version")), accountId);
    }

    private boolean updateBalance(Account account, BigDecimal delta) {
        BigDecimal nextBalance = account.balance().add(delta);
        if (nextBalance.signum() < 0) {
            return false;
        }
        return jdbcTemplate.update("""
                UPDATE accounts SET balance = ?, version = version + 1, updated_at = NOW()
                WHERE account_id = ? AND version = ?
                """, nextBalance, account.accountId(), account.version()) == 1;
    }

    private void finishFailed(UUID paymentId, PaymentCreatedEnvelope event,
                              PaymentCreatedEnvelope.Payload payload, String senderId,
                              String recipientId, BigDecimal amount) {
        transitionPayment(paymentId, PaymentStatus.PROCESSING, PaymentStatus.FAILED);
        saveOutbox(event, paymentId, senderId, recipientId, payload.bridgeId(), amount, "FAILED");
    }

    private void transitionPayment(UUID paymentId, PaymentStatus current, PaymentStatus next) {
        current.requireTransitionTo(next);
        int updated = jdbcTemplate.update("""
                UPDATE payments SET status = ?, updated_at = NOW()
                WHERE payment_id = ? AND status = ?
                """, next.name(), paymentId, current.name());
        if (updated != 1) {
            throw new IllegalStateException("Payment status changed during settlement: " + paymentId);
        }
    }

    private void saveOutbox(PaymentCreatedEnvelope cause, UUID paymentId, String senderId,
                            String recipientId, String bridgeId, BigDecimal amount, String status) {
        UUID eventId = UUID.randomUUID();
        SettlementEvent outgoing = new SettlementEvent(
                eventId, status.equals("SETTLED") ? "PaymentSettled" : "PaymentFailed", 1,
                Instant.now().toString(), cause.correlationId(), cause.eventId(), "settlement-service",
                new SettlementEvent.Payload(paymentId, senderId, recipientId, bridgeId,
                        amount.movePointRight(2).longValueExact(), status));
        String topic = status.equals("SETTLED") ? "payment.settled" : "payment.failed";
        events.publishEvent(status.equals("SETTLED") ? Outcome.SETTLED : Outcome.FAILED);
        try {
            jdbcTemplate.update("""
                    INSERT INTO outbox_events (event_id, event_type, topic, aggregate_id, payload)
                    VALUES (?, ?, ?, ?, ?)
                    """, eventId, outgoing.eventType(), topic, paymentId, objectMapper.writeValueAsString(outgoing));
        } catch (JsonProcessingException ex) {
            throw new IllegalStateException("Could not serialize settlement outbox event", ex);
        }
    }

    private record Account(String accountId, BigDecimal balance, long version) {}

    private record SettlementEvent(UUID eventId, String eventType, int eventVersion, String occurredAt,
                                   String correlationId, UUID causationId, String source, Payload payload) {
        private record Payload(UUID paymentId, String senderId, String recipientId, String bridgeId,
                               long amountMinor, String status) {}
    }

    private static final class OptimisticConflictException extends DataAccessException {
        private OptimisticConflictException() {
            super("Account version changed during settlement");
        }
    }
}
