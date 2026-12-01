package com.jiraagentic.app.kafka;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.jiraagentic.app.logging.RequestIdFilter;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.common.errors.RecordTooLargeException;
import org.apache.kafka.common.errors.TimeoutException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.slf4j.MDC;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.support.SendResult;
import org.springframework.transaction.support.TransactionTemplate;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class IngestionOutboxRelayTest {

    private final IngestionOutboxRepository repository = mock(IngestionOutboxRepository.class);
    @SuppressWarnings("unchecked")
    private final KafkaTemplate<String, Object> kafka = mock(KafkaTemplate.class);
    private final ObjectMapper objectMapper = new ObjectMapper();
    private final IngestionOutboxRelay relay = new IngestionOutboxRelay(
            repository, kafka, objectMapper, mock(TransactionTemplate.class), new SimpleMeterRegistry());

    private static IngestionOutboxRepository.OutboxRow row(long id) {
        return new IngestionOutboxRepository.OutboxRow(id, "jira.content.ingestion", "ATC-1",
                "{\"eventType\":\"issue_upserted\",\"issueId\":" + id + "}", "req-" + id);
    }

    private static CompletableFuture<SendResult<String, Object>> acked() {
        return CompletableFuture.completedFuture(null);
    }

    private static CompletableFuture<SendResult<String, Object>> brokerDown() {
        return CompletableFuture.failedFuture(new TimeoutException("Topic not present in metadata after 2000 ms."));
    }

    private static CompletableFuture<SendResult<String, Object>> tooLarge() {
        return CompletableFuture.failedFuture(new RecordTooLargeException("The message is 2097300 bytes"));
    }

    @BeforeEach
    void lockIsFree() {
        when(repository.tryRelayLock()).thenReturn(true);
    }

    @AfterEach
    void clearMdc() {
        MDC.clear();
    }

    @Test
    void sendsRowsInOrderAndMarksEachSentOnceKafkaAcks() {
        when(repository.findUnsent(100)).thenReturn(List.of(row(1), row(2)));
        when(kafka.send(any(ProducerRecord.class))).thenReturn(acked());

        assertThat(relay.sendBatch()).isEqualTo(2);

        @SuppressWarnings("unchecked")
        ArgumentCaptor<ProducerRecord<String, Object>> sent = ArgumentCaptor.forClass(ProducerRecord.class);
        verify(kafka, times(2)).send(sent.capture());
        ProducerRecord<String, Object> first = sent.getAllValues().get(0);
        assertThat(first.key()).isEqualTo("ATC-1");
        assertThat(first.value().toString()).contains("\"issueId\":1");  // the JSON object, not a quoted string
        assertThat(new String(first.headers().lastHeader("x-request-id").value(), StandardCharsets.UTF_8))
                .isEqualTo("req-1");
        verify(repository).markSent(1L);
        verify(repository).markSent(2L);
    }

    @Test
    void stopsAtTheFirstFailureSoAnIssuesEventsStayInOrder() {
        when(repository.findUnsent(100)).thenReturn(List.of(row(1), row(2), row(3)));
        when(kafka.send(any(ProducerRecord.class))).thenReturn(acked(), brokerDown());

        assertThat(relay.sendBatch()).isEqualTo(1);

        verify(repository).markSent(1L);
        verify(repository).markFailed(eq(2L), anyString());
        verify(repository, never()).markSent(3L);  // tried again next tick, after row 2
    }

    @Test
    void setsAsideAnEventKafkaWillNeverTakeAndKeepsSendingTheRest() {
        when(repository.findUnsent(100)).thenReturn(List.of(row(1), row(2), row(3)));
        when(kafka.send(any(ProducerRecord.class))).thenReturn(acked(), tooLarge(), acked());

        assertThat(relay.sendBatch()).isEqualTo(2);

        verify(repository).markSent(1L);
        verify(repository).markDead(eq(2L), anyString());
        verify(repository).markSent(3L);  // not stuck behind row 2 forever
        verify(repository, never()).markFailed(anyLong(), anyString());
    }

    @Test
    void leavesTheWorkToTheReplicaHoldingTheLock() {
        when(repository.tryRelayLock()).thenReturn(false);

        assertThat(relay.sendBatch()).isZero();

        verify(repository, never()).findUnsent(anyInt());
        verify(repository, never()).markSent(anyLong());
    }

    @Test
    void writingAnEventSavesItsJsonAndTheCurrentRequestId() {
        MDC.put(RequestIdFilter.MDC_KEY, "a1b2c3");
        IngestionOutbox outbox = new IngestionOutbox(repository, objectMapper);

        outbox.add("jira.content.ingestion", "ATC-7", Map.of("eventType", "issue_deleted"));

        verify(repository).insert("jira.content.ingestion", "ATC-7", "{\"eventType\":\"issue_deleted\"}", "a1b2c3");
    }

    @Test
    void savesTheRealReasonASendFailed() {
        Exception wrapped = new java.util.concurrent.ExecutionException(
                new TimeoutException("Topic not present in metadata after 2000 ms."));

        assertThat(IngestionOutboxRelay.describe(wrapped))
                .isEqualTo("TimeoutException: Topic not present in metadata after 2000 ms.");
    }
}
