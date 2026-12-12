package com.meshpay.settlement.messaging;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.meshpay.settlement.event.PaymentCreatedEnvelope;
import com.meshpay.settlement.service.SettlementService;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.stereotype.Component;

/** Consumes payment.created and lets failures reach Kafka for redelivery. */
@Component
public class PaymentCreatedListener {

    private final ObjectMapper objectMapper;
    private final SettlementService settlementService;

    public PaymentCreatedListener(ObjectMapper objectMapper, SettlementService settlementService) {
        this.objectMapper = objectMapper;
        this.settlementService = settlementService;
    }

    @KafkaListener(id = "payment-created-listener",
            topics = "${meshpay.kafka.payment-created-topic:payment.created}")
    public void onPaymentCreated(String message) throws Exception {
        PaymentCreatedEnvelope event = objectMapper.readValue(message, PaymentCreatedEnvelope.class);
        if (!"PaymentCreated".equals(event.eventType()) || event.eventVersion() != 1) {
            throw new IllegalArgumentException("Unsupported payment.created event contract");
        }
        settlementService.process(event);
    }
}
