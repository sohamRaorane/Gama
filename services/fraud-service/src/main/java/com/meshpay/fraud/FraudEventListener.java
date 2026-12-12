package com.meshpay.fraud;

import lombok.RequiredArgsConstructor;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.stereotype.Component;

@Component
@RequiredArgsConstructor
public class FraudEventListener {

    private final FraudEventService eventService;

    @KafkaListener(topics = {"payment.created", "payment.settled", "payment.failed", "payment.invalid"},
            groupId = "${spring.kafka.consumer.group-id}")
    public void onPaymentEvent(String eventJson) {
        eventService.process(eventJson);
    }
}
