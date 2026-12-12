package com.meshpay.notification;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class NotificationEventServiceTest {

    private final JdbcTemplate jdbcTemplate = mock(JdbcTemplate.class);
    private final NotificationEventService service =
            new NotificationEventService(jdbcTemplate, new ObjectMapper());

    @Test
    void shouldIgnoreAnEventAlreadyRecordedInTheInbox() {
        when(jdbcTemplate.update(anyString(), any(Object[].class))).thenReturn(0);

        assertDoesNotThrow(() -> service.process(event("PaymentSettled")));

        verify(jdbcTemplate).update(anyString(), any(Object[].class));
        verify(jdbcTemplate, never()).update(org.mockito.ArgumentMatchers.contains("INSERT INTO notifications"),
                any(Object[].class));
    }

    @Test
    void shouldPersistOneNotificationAndUpdateStatusForANewSettlement() {
        when(jdbcTemplate.update(anyString(), any(Object[].class))).thenReturn(1);

        service.process(event("PaymentSettled"));

        verify(jdbcTemplate).update(org.mockito.ArgumentMatchers.contains("INSERT INTO notifications"),
                any(Object[].class));
        verify(jdbcTemplate).update(org.mockito.ArgumentMatchers.contains("INSERT INTO payment_status"),
                any(Object[].class));
    }

    private String event(String eventType) {
        return """
                {"eventId":"2f0ac56c-26b7-40b2-95ea-b1298b1fc8a1",
                 "eventType":"%s","eventVersion":1,"occurredAt":"2026-12-12T12:00:00Z",
                 "correlationId":"trace-001","causationId":null,"source":"settlement-service",
                 "payload":{"paymentId":"bca131f2-a1a3-4de5-9231-0a2f8110428c","status":"SETTLED"}}
                """.formatted(eventType);
    }
}
