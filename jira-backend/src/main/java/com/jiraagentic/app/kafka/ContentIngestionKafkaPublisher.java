package com.jiraagentic.app.kafka;

import com.jiraagentic.app.event.CommentContentChangedEvent;
import com.jiraagentic.app.event.CommentDeletedEvent;
import com.jiraagentic.app.event.IssueContentChangedEvent;
import com.jiraagentic.app.event.IssueDeletedEvent;
import com.jiraagentic.app.event.SprintContentChangedEvent;
import com.jiraagentic.app.event.SprintDeletedEvent;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;

import java.util.UUID;

/**
 * Turns issue, comment and sprint changes into RAG ingestion events. Each event is written to the
 * ingestion outbox inside the change's own transaction (BEFORE_COMMIT), so it commits or rolls back
 * with the change; IngestionOutboxRelay then sends it to Kafka. Every message is keyed by
 * {@code issueKey}, so events for one issue stay in order.
 */
@Component
@ConditionalOnProperty(prefix = "app.kafka.content-ingestion", name = "enabled", havingValue = "true")
@RequiredArgsConstructor
public class ContentIngestionKafkaPublisher {

    private final IngestionOutbox outbox;

    @Value("${app.kafka.content-ingestion.topic}")
    private String topic;

    @TransactionalEventListener(phase = TransactionPhase.BEFORE_COMMIT)
    public void onIssueContentChanged(IssueContentChangedEvent event) {
        outbox.add(topic, event.issueKey(), IssueIngestionMessage.upserted(event, UUID.randomUUID()));
    }

    @TransactionalEventListener(phase = TransactionPhase.BEFORE_COMMIT)
    public void onIssueDeleted(IssueDeletedEvent event) {
        outbox.add(topic, event.issueKey(), IssueIngestionMessage.deleted(event, UUID.randomUUID()));
    }

    @TransactionalEventListener(phase = TransactionPhase.BEFORE_COMMIT)
    public void onSprintContentChanged(SprintContentChangedEvent event) {
        outbox.add(topic, "sprint:" + event.sprintId(), SprintIngestionMessage.upserted(event, UUID.randomUUID()));
    }

    @TransactionalEventListener(phase = TransactionPhase.BEFORE_COMMIT)
    public void onSprintDeleted(SprintDeletedEvent event) {
        outbox.add(topic, "sprint:" + event.sprintId(), SprintIngestionMessage.deleted(event, UUID.randomUUID()));
    }

    @TransactionalEventListener(phase = TransactionPhase.BEFORE_COMMIT)
    public void onCommentContentChanged(CommentContentChangedEvent event) {
        outbox.add(topic, event.issueKey(), CommentIngestionMessage.upserted(event, UUID.randomUUID()));
    }

    @TransactionalEventListener(phase = TransactionPhase.BEFORE_COMMIT)
    public void onCommentDeleted(CommentDeletedEvent event) {
        outbox.add(topic, event.issueKey(), CommentIngestionMessage.deleted(event, UUID.randomUUID()));
    }
}
