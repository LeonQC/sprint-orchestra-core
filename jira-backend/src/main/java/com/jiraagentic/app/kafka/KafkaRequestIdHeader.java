package com.jiraagentic.app.kafka;

import com.jiraagentic.app.logging.RequestIdFilter;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.slf4j.MDC;

import java.nio.charset.StandardCharsets;

/**
 * Copies the current request id into a Kafka header, so vectorization-service logs the same id
 * when it handles the event.
 */
final class KafkaRequestIdHeader {

    static final String NAME = "x-request-id";

    private KafkaRequestIdHeader() {
    }

    static void addTo(ProducerRecord<String, Object> record) {
        String requestId = MDC.get(RequestIdFilter.MDC_KEY);
        if (requestId != null) {
            record.headers().add(NAME, requestId.getBytes(StandardCharsets.UTF_8));
        }
    }
}
