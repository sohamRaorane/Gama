package com.meshpay.events;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** Log identifiers only. A malformed event must still reach the listener's error handler. */
final class EventTrace {

    private static final Logger logger = LoggerFactory.getLogger(EventTrace.class);

    private EventTrace() {}

    static void log(ObjectMapper mapper, String message, String action, String topic, int partition) {
        try {
            JsonNode event = mapper.readTree(message);
            JsonNode payload = event.path("payload");
            logger.atInfo()
                    .addKeyValue("correlationId", event.path("correlationId").asText(""))
                    .addKeyValue("eventId", event.path("eventId").asText(""))
                    .addKeyValue("causationId", event.path("causationId").asText(""))
                    .addKeyValue("paymentId", payload.path("paymentId").asText(payload.path("packetId").asText("")))
                    .addKeyValue("packetHash", payload.path("packetHash").asText(""))
                    .addKeyValue("topic", topic)
                    .addKeyValue("partition", partition)
                    .log("{} payment event", action);
        } catch (Exception ex) {
            logger.warn("Could not trace envelope on {} partition {}", topic, partition);
        }
    }
}
