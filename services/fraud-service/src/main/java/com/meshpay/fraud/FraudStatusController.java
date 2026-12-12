package com.meshpay.fraud;

import lombok.RequiredArgsConstructor;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;
import java.util.UUID;

@RestController
@RequestMapping("/internal/payments")
@RequiredArgsConstructor
public class FraudStatusController {

    private final JdbcTemplate jdbcTemplate;
    private final StringRedisTemplate redisTemplate;

    @GetMapping("/{paymentId}")
    public Map<String, Object> getPaymentStatus(@PathVariable UUID paymentId) {
        return jdbcTemplate.query("""
                SELECT status, risk, bridge_id FROM payment_risk WHERE payment_id = ?
                """, rs -> {
            if (!rs.next()) {
                return Map.of("paymentId", paymentId, "processed", false,
                        "status", "UNKNOWN", "risk", "LOW", "count", 0, "reputation", 100);
            }
            String status = rs.getString("status");
            String bridgeId = rs.getString("bridge_id");
            String score = bridgeId == null ? null
                    : redisTemplate.opsForValue().get("meshpay:reputation:" + bridgeId);
            int reputation = score == null ? 100 : Integer.parseInt(score);
            int flags = jdbcTemplate.queryForObject(
                    "SELECT COUNT(*) FROM fraud_flags WHERE payment_id = ?", Integer.class, paymentId);
            return Map.of("paymentId", paymentId,
                    "processed", "SETTLED".equals(status) || "FAILED".equals(status),
                    "status", status,
                    "risk", rs.getString("risk"),
                    "count", flags,
                    "reputation", reputation);
        }, paymentId);
    }
}
