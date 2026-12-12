package com.meshpay.notification;

import lombok.RequiredArgsConstructor;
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
public class NotificationStatusController {

    private final JdbcTemplate jdbcTemplate;

    @GetMapping("/{paymentId}")
    public Map<String, Object> getPaymentStatus(@PathVariable UUID paymentId) {
        return jdbcTemplate.query("""
                SELECT status, risk, notification_count
                FROM payment_status WHERE payment_id = ?
                """, rs -> {
            if (!rs.next()) {
                return Map.of("paymentId", paymentId, "processed", false,
                        "status", "UNKNOWN", "risk", "LOW", "count", 0);
            }
            String status = rs.getString("status");
            return Map.of("paymentId", paymentId,
                    "processed", true,
                    "status", status,
                    "risk", rs.getString("risk"),
                    "count", rs.getInt("notification_count"));
        }, paymentId);
    }
}
