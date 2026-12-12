package com.meshpay.events;

import io.micrometer.core.instrument.MeterRegistry;
import java.util.List;
import org.springframework.transaction.event.TransactionalEventListener;

/** Count committed effects once, even if settlement retries a transaction. */
public class PaymentMetrics {

    public enum Outcome {
        INGESTED("payments.ingested"),
        INVALID("payments.invalid"),
        DUPLICATE("payments.duplicate"),
        SETTLED("payments.settled"),
        FAILED("payments.failed"),
        FLAGGED("fraud.flags");

        private final String counter;

        Outcome(String counter) {
            this.counter = counter;
        }
    }

    private final MeterRegistry registry;

    public PaymentMetrics(MeterRegistry registry) {
        this.registry = registry;
        // Pre-register zeros so dashboards show quiet periods from startup.
        for (Outcome outcome : Outcome.values()) {
            registry.counter(outcome.counter);
        }
        List.of("outbox.publish.failures", "kafka.consumer.failures").forEach(registry::counter);
    }

    // HTTP responses are recorded outside a transaction, after the service returns.
    @TransactionalEventListener(fallbackExecution = true)
    public void count(Outcome outcome) {
        registry.counter(outcome.counter).increment();
    }
}
