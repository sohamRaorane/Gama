package com.meshpay.settlement.controller;

import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** Internal read-only endpoints for settlement status and ledger evidence. */
@RestController
@RequestMapping("/internal/payments")
public class SettlementController {

    private final JdbcTemplate jdbcTemplate;

    public SettlementController(JdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = jdbcTemplate;
    }

    @GetMapping("/{id}")
    public ResponseEntity<Map<String, Object>> payment(@PathVariable UUID id) {
        List<Map<String, Object>> rows = jdbcTemplate.queryForList("""
                SELECT p.payment_id, p.sender_id, p.recipient_id, p.bridge_id,
                       p.amount_minor, p.status, p.correlation_id,
                       EXISTS (SELECT 1 FROM outbox_events o
                               WHERE o.aggregate_id = p.payment_id
                                 AND o.topic IN ('payment.settled', 'payment.failed')
                                 AND o.published_at IS NOT NULL) AS published
                FROM payments p WHERE p.payment_id = ?
                """, id);
        if (rows.isEmpty()) {
            return ResponseEntity.status(HttpStatus.NOT_FOUND).build();
        }
        return ResponseEntity.ok(rows.getFirst());
    }

    @GetMapping("/{id}/ledger")
    public List<Map<String, Object>> ledger(@PathVariable UUID id) {
        return jdbcTemplate.queryForList("""
                SELECT entry_id, payment_id, account_id, entry_type, amount, created_at
                FROM ledger_entries WHERE payment_id = ? ORDER BY created_at, entry_id
                """, id);
    }
}
