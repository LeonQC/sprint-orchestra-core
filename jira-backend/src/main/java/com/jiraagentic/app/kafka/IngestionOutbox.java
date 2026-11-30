package com.jiraagentic.app.kafka;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.jiraagentic.app.logging.RequestIdFilter;
import lombok.RequiredArgsConstructor;
import org.slf4j.MDC;
import org.springframework.stereotype.Component;

/**
 * Queues an ingestion event in the ingestion_outbox table, in the caller's transaction.
 *
 * <p>Publishing straight to Kafka after commit lost the event whenever Kafka was down or the process
 * died in between. Written here, the event commits together with the change it describes, and
 * IngestionOutboxRelay sends it once Kafka takes it, however long that is.
 */
@Component
@RequiredArgsConstructor
public class IngestionOutbox {

    private final IngestionOutboxRepository repository;
    private final ObjectMapper objectMapper;

    public void add(String topic, String messageKey, Object message) {
        String payload;
        try {
            payload = objectMapper.writeValueAsString(message);
        } catch (JsonProcessingException e) {
            // Our own records; failing here is a bug, and it must fail the change rather than lose the event.
            throw new IllegalStateException("Could not serialize ingestion event " + message, e);
        }
        repository.insert(topic, messageKey, payload, MDC.get(RequestIdFilter.MDC_KEY));
    }
}
