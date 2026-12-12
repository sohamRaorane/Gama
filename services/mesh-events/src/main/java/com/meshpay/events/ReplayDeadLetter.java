package com.meshpay.events;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.clients.producer.KafkaProducer;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.common.TopicPartition;
import org.apache.kafka.common.serialization.StringDeserializer;
import org.apache.kafka.common.serialization.StringSerializer;

/**
 * Replays one parked record after the cause of a consumer failure has been fixed.
 * Select an exact partition and offset. No consumer group's offsets are changed.
 * An optional payload file allows operators to replay a corrected event while
 * preserving the parked record's key.
 */
public final class ReplayDeadLetter {

    private static final Pattern DLT = Pattern.compile(
            "(payment[.](created|settled|failed|invalid)|fraud[.]flagged)-(settlement|notification|fraud)-service-dlt");

    private ReplayDeadLetter() {}

    public static void main(String[] args) throws Exception {
        if (args.length != 4 && args.length != 5) {
            throw new IllegalArgumentException(
                    "Expected broker dead-letter-topic partition offset [corrected-payload-file]");
        }
        var match = DLT.matcher(args[1]);
        if (!match.matches()) {
            throw new IllegalArgumentException("Expected a MeshPay dead-letter topic");
        }
        TopicPartition source = new TopicPartition(args[1], Integer.parseInt(args[2]));
        long offset = Long.parseLong(args[3]);
        Map<String, Object> settings = Map.of("bootstrap.servers", args[0], "enable.auto.commit", false,
                "auto.offset.reset", "none", "allow.auto.create.topics", false);
        try (var consumer = new KafkaConsumer<>(settings, new StringDeserializer(), new StringDeserializer());
             var producer = new KafkaProducer<>(Map.of("bootstrap.servers", args[0], "acks", "all"),
                     new StringSerializer(), new StringSerializer())) {
            consumer.assign(List.of(source));
            consumer.seek(source, offset);
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(15);
            while (System.nanoTime() < deadline) {
                var records = consumer.poll(Duration.ofMillis(500)).records(source);
                if (records.isEmpty()) {
                    continue;
                }
                var parked = records.getFirst();
                if (parked.offset() != offset || parked.key() == null || parked.value() == null) {
                    break;
                }
                // Drop the previous attempt's retry headers. This is a fresh delivery.
                String value = args.length == 5 ? Files.readString(Path.of(args[4])) : parked.value();
                var result = producer.send(new ProducerRecord<>(match.group(1), parked.key(), value))
                        .get(15, TimeUnit.SECONDS);
                System.out.println("Replayed " + source + " offset " + offset + " to " + result);
                return;
            }
            throw new IllegalArgumentException("No keyed event at the requested offset");
        }
    }
}
