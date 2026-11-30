package com.jiraagentic.app.kafka;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import lombok.extern.slf4j.Slf4j;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.common.errors.RetriableException;
import org.springframework.boot.autoconfigure.condition.ConditionalOnExpression;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Sends the ingestion_outbox rows to Kafka, oldest first, and marks each one sent once Kafka acks it.
 *
 * <ul>
 *   <li>Kafka down (a retriable error): the batch stops, so events stay in order, and the row is tried
 *       again a second later. Nothing is lost, only delayed; the IngestionEventsNotPublished alert
 *       fires after 5 minutes and resolves by itself once the backlog has gone out.</li>
 *   <li>An event Kafka will never take (say, over its 1 MB limit): retrying can't help, and stopping
 *       would block every event behind it forever. It is set aside as a dead letter and the batch goes
 *       on; the IngestionOutboxDeadLetters alert reports it.</li>
 *   <li>Two replicas: a Postgres advisory lock lets one relay at a time, so events keep their order.</li>
 *   <li>A crash between the Kafka ack and marking the row sent means the row is sent again: Kafka gets
 *       it twice, which is fine because ingestion is idempotent (at-least-once).</li>
 * </ul>
 */
@Component
@ConditionalOnExpression("${app.kafka.content-ingestion.enabled:true} or ${app.kafka.attachment-ingestion.enabled:true}")
@Slf4j
public class IngestionOutboxRelay {

    private static final int BATCH_SIZE = 100;
    private static final long SEND_TIMEOUT_SECONDS = 10;
    private static final int KEEP_SENT_DAYS = 7;

    private final IngestionOutboxRepository repository;
    private final KafkaTemplate<String, Object> kafkaTemplate;
    private final ObjectMapper objectMapper;
    private final TransactionTemplate transactionTemplate;
    private final AtomicLong unsent = new AtomicLong();
    private final AtomicLong oldestUnsentAgeSeconds = new AtomicLong();
    private final AtomicLong dead = new AtomicLong();

    public IngestionOutboxRelay(IngestionOutboxRepository repository, KafkaTemplate<String, Object> kafkaTemplate,
                                ObjectMapper objectMapper, TransactionTemplate transactionTemplate,
                                MeterRegistry meterRegistry) {
        this.repository = repository;
        this.kafkaTemplate = kafkaTemplate;
        this.objectMapper = objectMapper;
        this.transactionTemplate = transactionTemplate;
        Gauge.builder("ingestion.outbox.unsent", unsent, AtomicLong::get)
                .description("Ingestion events waiting to be sent to Kafka")
                .register(meterRegistry);
        Gauge.builder("ingestion.outbox.oldest.unsent.age.seconds", oldestUnsentAgeSeconds, AtomicLong::get)
                .description("How long the oldest unsent ingestion event has been waiting; 0 when none")
                .register(meterRegistry);
        Gauge.builder("ingestion.outbox.dead", dead, AtomicLong::get)
                .description("Ingestion events Kafka will never take, set aside as dead letters")
                .register(meterRegistry);
    }

    @Scheduled(fixedDelayString = "PT1S")
    public void relay() {
        try {
            transactionTemplate.executeWithoutResult(status -> sendBatch());
            unsent.set(repository.countUnsent());
            oldestUnsentAgeSeconds.set(repository.oldestUnsentAgeSeconds());
            dead.set(repository.countDead());
        } catch (Exception e) {
            // e.g. the database is down: try again next tick.
            log.warn("Ingestion outbox relay failed: {}", e.getMessage());
        }
    }

    /** Sends unsent rows in order until one fails. Returns how many were sent. */
    int sendBatch() {
        if (!repository.tryRelayLock()) {
            return 0;  // another replica is relaying
        }
        int sent = 0;
        for (IngestionOutboxRepository.OutboxRow row : repository.findUnsent(BATCH_SIZE)) {
            try {
                ProducerRecord<String, Object> record =
                        new ProducerRecord<>(row.topic(), row.messageKey(), objectMapper.readTree(row.payload()));
                KafkaRequestIdHeader.addTo(record, row.requestId());
                kafkaTemplate.send(record).get(SEND_TIMEOUT_SECONDS, TimeUnit.SECONDS);
                repository.markSent(row.id());
                sent++;
            } catch (Exception e) {
                if (isRetriable(e)) {
                    repository.markFailed(row.id(), describe(e));
                    // Stop here: sending later rows first would put an issue's events out of order.
                    break;
                }
                repository.markDead(row.id(), describe(e));
                log.error("Ingestion outbox row {} can never be sent and was set aside: {}", row.id(), describe(e));
            }
        }
        return sent;
    }

    /** Kafka marks the errors worth retrying (broker down, timeouts) with RetriableException. */
    static boolean isRetriable(Throwable e) {
        Throwable cause = e;
        while (cause != null) {
            if (cause instanceof RetriableException || cause instanceof java.util.concurrent.TimeoutException) {
                return true;
            }
            cause = cause.getCause() == cause ? null : cause.getCause();
        }
        return false;
    }

    /** The innermost cause: a failed send arrives wrapped, often with a null message of its own. */
    static String describe(Throwable e) {
        Throwable cause = e;
        while (cause.getCause() != null && cause.getCause() != cause) {
            cause = cause.getCause();
        }
        return cause.getClass().getSimpleName() + (cause.getMessage() != null ? ": " + cause.getMessage() : "");
    }

    /** Sent rows are only kept a week, for looking back at what went out. */
    @Scheduled(fixedDelayString = "PT1H")
    public void deleteOldSentRows() {
        try {
            int deleted = repository.deleteSentBefore(KEEP_SENT_DAYS);
            if (deleted > 0) {
                log.info("Deleted {} sent ingestion outbox rows older than {} days", deleted, KEEP_SENT_DAYS);
            }
        } catch (Exception e) {
            log.warn("Ingestion outbox cleanup failed: {}", e.getMessage());
        }
    }
}
