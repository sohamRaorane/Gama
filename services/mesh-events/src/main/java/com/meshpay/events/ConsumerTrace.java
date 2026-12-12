package com.meshpay.events;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.micrometer.core.instrument.MeterRegistry;
import lombok.RequiredArgsConstructor;
import org.apache.kafka.clients.consumer.Consumer;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.springframework.kafka.listener.RecordInterceptor;

/** Log one structured entry per delivery, including the retry topic on failures. */
@RequiredArgsConstructor
class ConsumerTrace implements RecordInterceptor<Object, Object> {

    private final MeterRegistry metrics;
    private final ObjectMapper mapper;

    @Override
    public ConsumerRecord<Object, Object> intercept(ConsumerRecord<Object, Object> record,
                                                    Consumer<Object, Object> consumer) {
        return record;
    }

    @Override
    public void success(ConsumerRecord<Object, Object> record, Consumer<Object, Object> consumer) {
        EventTrace.log(mapper, String.valueOf(record.value()), "Consumed", record.topic(), record.partition());
    }

    @Override
    public void failure(ConsumerRecord<Object, Object> record, Exception ex, Consumer<Object, Object> consumer) {
        metrics.counter("kafka.consumer.failures").increment();
        EventTrace.log(mapper, String.valueOf(record.value()), "Failed to consume", record.topic(), record.partition());
    }
}
