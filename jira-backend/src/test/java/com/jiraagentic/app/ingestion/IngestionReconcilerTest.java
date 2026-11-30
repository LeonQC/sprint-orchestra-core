package com.jiraagentic.app.ingestion;

import com.jiraagentic.app.repository.CommentRepository;
import com.jiraagentic.app.repository.IssueAttachmentRepository;
import com.jiraagentic.app.repository.IssueRepository;
import com.jiraagentic.app.repository.SpaceRepository;
import com.jiraagentic.app.kafka.IngestionOutboxRepository;
import com.jiraagentic.app.entity.Space;
import com.jiraagentic.app.service.CommentService;
import com.jiraagentic.app.service.IssueAttachmentService;
import com.jiraagentic.app.service.IssueService;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class IngestionReconcilerTest {

    private final IssueRepository issues = mock(IssueRepository.class);
    private final CommentRepository comments = mock(CommentRepository.class);
    private final IssueAttachmentRepository attachments = mock(IssueAttachmentRepository.class);
    private final SpaceRepository spaces = mock(SpaceRepository.class);
    private final IngestionOutboxRepository outbox = mock(IngestionOutboxRepository.class);
    private final IssueService issueService = mock(IssueService.class);
    private final CommentService commentService = mock(CommentService.class);
    private final IssueAttachmentService attachmentService = mock(IssueAttachmentService.class);
    private final VectorizationIngestionClient vectorization = mock(VectorizationIngestionClient.class);
    private final SimpleMeterRegistry meters = new SimpleMeterRegistry();

    @BeforeEach
    void noMissingByDefault() {
        when(issues.findIdsCreatedBefore(any())).thenReturn(List.of());
        when(comments.findIdsCreatedBefore(any())).thenReturn(List.of());
        when(attachments.findIdsCreatedBefore(any())).thenReturn(List.of());
        when(comments.findEditTimesBefore(any())).thenReturn(List.of());
        when(vectorization.findUnindexed(any(), anyList())).thenReturn(List.of());
        when(vectorization.findOutdatedComments(anyList())).thenReturn(List.of());
        when(vectorization.indexedIds(any(), anyLong())).thenReturn(List.of());
    }

    private static CommentRepository.IdAndUpdatedAt edited(long id, Instant at) {
        return new CommentRepository.IdAndUpdatedAt() {
            public Long getId() { return id; }
            public Instant getUpdatedAt() { return at; }
        };
    }

    private IngestionReconciler reconciler(int maxResend) {
        return new IngestionReconciler(issues, comments, attachments, spaces, outbox, issueService, commentService,
                attachmentService, vectorization, meters, maxResend, 500);
    }

    @Test
    void resendsEachMissingItemThroughItsOwnService() {
        when(issues.findIdsCreatedBefore(any())).thenReturn(List.of(1L, 2L));
        when(comments.findIdsCreatedBefore(any())).thenReturn(List.of(10L));
        when(attachments.findIdsCreatedBefore(any())).thenReturn(List.of(20L));
        when(vectorization.findUnindexed(eq("issue"), anyList())).thenReturn(List.of(2L));
        when(vectorization.findUnindexed(eq("comment"), anyList())).thenReturn(List.of(10L));
        when(vectorization.findUnindexed(eq("attachment"), anyList())).thenReturn(List.of(20L));

        IngestionReconciler.Result result = reconciler(500).run();

        assertThat(result.resent()).isEqualTo(3);
        verify(issueService).resendContentEvent(2L);
        verify(issueService, never()).resendContentEvent(1L);
        verify(commentService).resendContentEvent(10L);
        verify(attachmentService).resendUploadedEvent(20L);
        assertThat(meters.counter("ingestion.reconcile.repaired", "type", "issue", "reason", "never_arrived").count())
                .isEqualTo(1);
        assertThat(meters.get("ingestion.reconcile.last.success.seconds").gauge().value()).isPositive();
    }

    @Test
    void countersExistAtZeroBeforeAnythingIsResent() {
        reconciler(500);

        // Prometheus only alerts on an increase it saw start from a known value.
        assertThat(meters.counter("ingestion.reconcile.repaired", "type", "attachment", "reason", "never_arrived").count())
                .isZero();
        assertThat(meters.counter("ingestion.reconcile.repaired", "type", "comment", "reason", "edit_lost").count())
                .isZero();
    }

    @Test
    void resendsACommentWhoseLastEditNeverReachedTheIndex() {
        CommentRepository.IdAndUpdatedAt comment = edited(10L, Instant.parse("2026-11-29T10:05:00Z"));
        when(comments.findEditTimesBefore(any())).thenReturn(List.of(comment));
        when(vectorization.findOutdatedComments(List.of(comment))).thenReturn(List.of(10L));

        IngestionReconciler.Result result = reconciler(500).run();

        assertThat(result.commentEditsLost()).containsExactly(10L);
        verify(commentService).resendContentEvent(10L);
        assertThat(meters.counter("ingestion.reconcile.repaired", "type", "comment", "reason", "edit_lost").count())
                .isEqualTo(1);
    }

    @Test
    void listsEachResentItemByNameForTheAlertEmail() {
        when(comments.findEditTimesBefore(any())).thenReturn(List.of(edited(10L, Instant.now())));
        when(vectorization.findOutdatedComments(anyList())).thenReturn(List.of(10L));
        when(commentService.resendContentEvent(10L))
                .thenReturn(Optional.of(new SourceName("ST3-10", "Space Test 3", "comment #10")));

        reconciler(500).run();

        Gauge row = meters.get("ingestion.reconcile.repaired.item").gauge();
        assertThat(row.value()).isEqualTo(1);
        assertThat(row.getId().getTag("issue")).isEqualTo("ST3-10");
        assertThat(row.getId().getTag("space")).isEqualTo("Space Test 3");
        assertThat(row.getId().getTag("name")).isEqualTo("comment #10");
        assertThat(row.getId().getTag("reason")).isEqualTo("edit_lost");
    }

    @Test
    void removesWhatTheIndexStillHoldsButWasDeletedHere() {
        when(vectorization.indexedIds("issue", 0L)).thenReturn(List.of(5L, 6L));
        when(issues.findExistingIds(List.of(5L, 6L))).thenReturn(List.of(5L));  // 6 was deleted here
        when(vectorization.remove("issue", List.of(6L))).thenReturn(List.of(
                new VectorizationIngestionClient.RemovedSource(6L, 3L, "DVQ-6", "issue \"Old title\"")));
        when(spaces.findById(3L)).thenReturn(Optional.of(space("Test space")));

        IngestionReconciler.Result result = reconciler(500).run();

        assertThat(result.deleteLost().get("issue")).containsExactly(6L);
        assertThat(result.removed()).isEqualTo(1);
        Gauge row = meters.get("ingestion.reconcile.repaired.item").gauge();
        assertThat(row.getId().getTag("reason")).isEqualTo("delete_lost");
        assertThat(row.getId().getTag("space")).isEqualTo("Test space");
        assertThat(row.getId().getTag("name")).isEqualTo("issue \"Old title\"");
    }

    @Test
    void neverRemovesMoreThanTheLimitInOneRun() {
        when(vectorization.indexedIds("comment", 0L)).thenReturn(List.of(1L, 2L, 3L));
        when(comments.findExistingIds(anyList())).thenReturn(List.of());  // looks like all were deleted
        when(vectorization.remove(eq("comment"), anyList())).thenReturn(List.of());

        IngestionReconciler reconciler = new IngestionReconciler(issues, comments, attachments, spaces, outbox,
                issueService, commentService, attachmentService, vectorization, meters, 500, 2);
        IngestionReconciler.Result result = reconciler.run();

        verify(vectorization).remove("comment", List.of(1L, 2L));
        assertThat(result.hitLimit()).isTrue();
    }

    private static Space space(String name) {
        Space space = new Space();
        space.setName(name);
        return space;
    }

    @Test
    void sendsNothingAgainWhileKafkaIsDownAndTheOutboxIsBackedUp() {
        when(outbox.oldestUnsentAgeSeconds()).thenReturn(3600L);
        when(issues.findIdsCreatedBefore(any())).thenReturn(List.of(2L));
        when(vectorization.findUnindexed(eq("issue"), anyList())).thenReturn(List.of(2L));

        IngestionReconciler.Result result = reconciler(500).run();

        assertThat(result.resent()).isZero();
        verify(issueService, never()).resendContentEvent(any());
    }

    @Test
    void asksVectorizationInBatches() {
        List<Long> ids = new ArrayList<>();
        for (long id = 1; id <= 1200; id++) {
            ids.add(id);
        }
        when(issues.findIdsCreatedBefore(any())).thenReturn(ids);

        reconciler(500).run();

        // 1200 ids -> 500 + 500 + 200.
        verify(vectorization, times(3)).findUnindexed(eq("issue"), anyList());
    }

    @Test
    void stopsAtThePerRunLimit() {
        when(issues.findIdsCreatedBefore(any())).thenReturn(List.of(1L, 2L, 3L));
        when(vectorization.findUnindexed(eq("issue"), anyList())).thenReturn(List.of(1L, 2L, 3L));

        IngestionReconciler.Result result = reconciler(2).run();

        assertThat(result.resent()).isEqualTo(2);
        assertThat(result.hitLimit()).isTrue();
        verify(issueService, never()).resendContentEvent(3L);
    }
}
