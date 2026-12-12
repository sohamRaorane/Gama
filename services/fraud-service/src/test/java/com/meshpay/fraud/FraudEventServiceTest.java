package com.meshpay.fraud;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.util.ReflectionTestUtils;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class FraudEventServiceTest {

    private final JdbcTemplate jdbcTemplate = mock(JdbcTemplate.class);
    private final RedisVelocityCounter velocityCounter = mock(RedisVelocityCounter.class);
    private final StringRedisTemplate redisTemplate = mock(StringRedisTemplate.class);
    private final ObjectMapper objectMapper = new ObjectMapper();
    private final FraudEventService service = new FraudEventService(
            jdbcTemplate, objectMapper, velocityCounter, redisTemplate, event -> {});

    FraudEventServiceTest() {
        ReflectionTestUtils.setField(service, "velocityWindowSeconds", 60L);
        ReflectionTestUtils.setField(service, "velocityThreshold", 5L);
        ReflectionTestUtils.setField(service, "mediumAmountMinor", 50000L);
        ReflectionTestUtils.setField(service, "highAmountMinor", 100000L);
        ReflectionTestUtils.setField(service, "repeatedInvalidThreshold", 3);
    }

    @Test
    void shouldRecordLowRiskCreatedPaymentWithoutPublishingFlag() {
        when(jdbcTemplate.update(anyString(), any(Object[].class))).thenReturn(1);
        when(jdbcTemplate.queryForObject(anyString(), org.mockito.ArgumentMatchers.eq(Integer.class), anyString()))
                .thenReturn(0);

        service.process(event("PaymentCreated", "750", "bridge-001"));

        verify(jdbcTemplate).update(contains("INSERT INTO payment_risk"), any(Object[].class));
        verify(jdbcTemplate, never()).update(contains("INSERT INTO outbox_events"), any(Object[].class));
    }

    @Test
    void shouldFlagHighAmountAndWriteCanonicalOutboxEvent() throws Exception {
        when(jdbcTemplate.update(anyString(), any(Object[].class))).thenReturn(1);
        when(jdbcTemplate.queryForObject(anyString(), org.mockito.ArgumentMatchers.eq(Integer.class), anyString()))
                .thenReturn(0);
        service.process(event("PaymentCreated", "150000", "bridge-001"));

        var payloadCaptor = org.mockito.ArgumentCaptor.forClass(Object[].class);
        verify(jdbcTemplate).update(contains("INSERT INTO outbox_events"), payloadCaptor.capture());
        String outboxJson = (String) payloadCaptor.getValue()[2];
        JsonNode envelope = objectMapper.readTree(outboxJson);
        assertEquals("FraudFlagged", envelope.path("eventType").asText());
        assertEquals("fraud-service", envelope.path("source").asText());
        assertEquals("trace-001", envelope.path("correlationId").asText());
        assertEquals("c9c51967-d6f2-4bc0-bbb0-9101e1256848", envelope.path("causationId").asText());
        assertEquals("HIGH", envelope.path("payload").path("risk").asText());
        verify(redisTemplate).execute(any(DefaultRedisScript.class), anyList(), anyString());
    }

    @Test
    void shouldFlagOnlyAfterSettlementVelocityExceedsThreshold() {
        when(jdbcTemplate.update(anyString(), any(Object[].class))).thenReturn(1);
        when(jdbcTemplate.queryForObject(anyString(), org.mockito.ArgumentMatchers.eq(Integer.class), anyString()))
                .thenReturn(0);
        when(velocityCounter.recordSettlement(anyString(), anyString(), anyLong(), anyLong()))
                .thenReturn(6L);
        service.process(event("PaymentSettled", "1000", "bridge-001"));

        verify(jdbcTemplate).update(contains("INSERT INTO outbox_events"), any(Object[].class));
    }

    private String event(String eventType, String amount, String bridgeId) {
        return """
                {"eventId":"c9c51967-d6f2-4bc0-bbb0-9101e1256848",
                 "eventType":"%s","eventVersion":1,"occurredAt":"2026-12-12T12:00:00Z",
                 "correlationId":"trace-001","causationId":null,"source":"ingestion-service",
                 "payload":{"packetId":"bca131f2-a1a3-4de5-9231-0a2f8110428c",
                   "packetHash":"abc","bridgeId":"%s","senderId":"sender-1",
                   "recipientId":"recipient-1","instructionSenderId":"sender-1",
                   "instructionReceiverId":"recipient-1","amountMinor":%s,"nonce":"n1","signedAt":"2026-12-12T12:00:00Z"}}
                """.formatted(eventType, bridgeId, amount);
    }
}
