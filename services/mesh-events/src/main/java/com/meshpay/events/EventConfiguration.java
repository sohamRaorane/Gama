package com.meshpay.events;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.micrometer.core.instrument.MeterRegistry;
import java.util.stream.Stream;
import org.apache.kafka.clients.admin.NewTopic;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.kafka.annotation.EnableKafkaRetryTopic;
import org.springframework.kafka.config.TopicBuilder;
import org.springframework.kafka.core.KafkaAdmin;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.retrytopic.RetryTopicConfiguration;
import org.springframework.kafka.retrytopic.RetryTopicConfigurationBuilder;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Each application owns its database, consumer group and retries. Only the
 * delivery mechanics are shared. Notification has an inbox but no outbox.
 */
@AutoConfiguration
@EnableScheduling
@EnableKafkaRetryTopic
@ConditionalOnProperty(name = "meshpay.events.enabled", havingValue = "true", matchIfMissing = true)
public class EventConfiguration {

    @Bean
    PaymentMetrics paymentMetrics(MeterRegistry metrics) {
        return new PaymentMetrics(metrics);
    }

    @Bean
    ConsumerTrace consumerTrace(MeterRegistry metrics, ObjectMapper mapper) {
        return new ConsumerTrace(metrics, mapper);
    }

    @Bean
    KafkaAdmin.NewTopics paymentTopics() {
        return new KafkaAdmin.NewTopics(Stream.of("payment.created", "payment.settled",
                        "payment.failed", "payment.invalid", "fraud.flagged")
                .map(name -> TopicBuilder.name(name).partitions(3).replicas(1).build())
                .toArray(NewTopic[]::new));
    }

    @Bean
    @ConditionalOnProperty(name = "spring.kafka.consumer.group-id")
    RetryTopicConfiguration retries(KafkaTemplate<String, String> kafka,
                                     @Value("${spring.application.name}") String service) {
        // A notification retry must never trigger a second fraud evaluation.
        return RetryTopicConfigurationBuilder.newInstance()
                .maxAttempts(3)
                .exponentialBackoff(1000, 2.0, 2000)
                .retryTopicSuffix("-" + service + "-retry")
                .suffixTopicsWithIndexValues()
                .dltSuffix("-" + service + "-dlt")
                .autoStartDltHandler(false)
                .autoCreateTopicsWith(3, (short) 1)
                .create(kafka);
    }

    @Bean
    @ConditionalOnProperty(name = "meshpay.events.outbox", havingValue = "true")
    OutboxPublisher outboxPublisher(JdbcTemplate jdbc, TransactionTemplate transactions,
                                    KafkaTemplate<String, String> kafka, MeterRegistry metrics,
                                    ObjectMapper mapper) {
        return new OutboxPublisher(jdbc, transactions, kafka, metrics, mapper);
    }
}
