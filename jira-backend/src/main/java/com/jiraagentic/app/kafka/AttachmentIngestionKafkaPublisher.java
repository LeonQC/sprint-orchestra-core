package com.jiraagentic.app.kafka;

import com.jiraagentic.app.event.AttachmentDeletedEvent;
import com.jiraagentic.app.event.AttachmentUploadedEvent;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;

import java.util.UUID;

/**
 * Turns attachment uploads and deletes into RAG ingestion events, written to the ingestion outbox in
 * the change's own transaction; see ContentIngestionKafkaPublisher.
 */
@Component
@ConditionalOnProperty(prefix = "app.kafka.attachment-ingestion", name = "enabled", havingValue = "true")
@RequiredArgsConstructor
public class AttachmentIngestionKafkaPublisher {

    private final IngestionOutbox outbox;

    @Value("${app.kafka.attachment-ingestion.topic}")
    private String topic;

    @TransactionalEventListener(phase = TransactionPhase.BEFORE_COMMIT)
    public void onAttachmentUploaded(AttachmentUploadedEvent event) {
        outbox.add(topic, event.issueKey(), AttachmentUploadedTrackingMessage.from(event, UUID.randomUUID()));
    }

    @TransactionalEventListener(phase = TransactionPhase.BEFORE_COMMIT)
    public void onAttachmentDeleted(AttachmentDeletedEvent event) {
        outbox.add(topic, event.issueKey(), AttachmentDeletedTrackingMessage.from(event, UUID.randomUUID()));
    }
}
