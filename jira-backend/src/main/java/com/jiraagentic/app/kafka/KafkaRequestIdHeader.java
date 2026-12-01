package com.jiraagentic.app.kafka;

import org.apache.kafka.clients.producer.ProducerRecord;

import java.nio.charset.StandardCharsets;

/**
 * Puts the id of the request that made a change into its Kafka message, so vectorization-service
 * logs the same id when it handles the event. The id is saved with the outbox row (IngestionOutbox),
 * because by the time the relay sends it, that request is long over.
 */
final class KafkaRequestIdHeader {

    static final String NAME = "x-request-id";

    private KafkaRequestIdHeader() {
    }

    static void addTo(ProducerRecord<String, Object> record, String requestId) {
        if (requestId != null) {
            record.headers().add(NAME, requestId.getBytes(StandardCharsets.UTF_8));
        }
    }
}
