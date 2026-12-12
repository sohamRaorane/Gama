package com.meshpay.notification;

import lombok.RequiredArgsConstructor;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.stereotype.Component;

@Component
@RequiredArgsConstructor
public class NotificationEventListener {

    private final NotificationEventService eventService;

    @KafkaListener(topics = {"payment.settled", "payment.failed", "fraud.flagged"},
            groupId = "${spring.kafka.consumer.group-id}")
    public void onPaymentEvent(String eventJson) {
        eventService.process(eventJson);
    }
}
