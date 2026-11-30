package com.jiraagentic.app.ingestion;

import com.jiraagentic.app.repository.CommentRepository;
import com.jiraagentic.app.repository.IssueAttachmentRepository;
import com.jiraagentic.app.repository.IssueRepository;
import com.jiraagentic.app.service.CommentService;
import com.jiraagentic.app.service.IssueAttachmentService;
import com.jiraagentic.app.service.IssueService;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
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
        when(vectorization.findUnindexed(any(), anyList())).thenReturn(List.of());
    }

    private IngestionReconciler reconciler(int maxResend) {
        return new IngestionReconciler(issues, comments, attachments, issueService, commentService,
                attachmentService, vectorization, meters, maxResend);
    }

    @Test
    void resendsEachMissingItemThroughItsOwnService() {
        when(issues.findIdsCreatedBefore(any())).thenReturn(List.of(1L, 2L));
        when(comments.findIdsCreatedBefore(any())).thenReturn(List.of(10L));
        when(attachments.findIdsCreatedBefore(any())).thenReturn(List.of(20L));
        when(vectorization.findUnindexed(eq("issue"), anyList())).thenReturn(List.of(2L));
        when(vectorization.findUnindexed(eq("comment"), anyList())).thenReturn(List.of(10L));
        when(vectorization.findUnindexed(eq("attachment"), anyList())).thenReturn(List.of(20L));

        IngestionReconciler.Result result = reconciler(500).run(false);

        assertThat(result.resent()).isEqualTo(3);
        verify(issueService).resendContentEvent(2L);
        verify(issueService, never()).resendContentEvent(1L);
        verify(commentService).resendContentEvent(10L);
        verify(attachmentService).resendUploadedEvent(20L);
        assertThat(meters.counter("ingestion.reconcile.resent", "type", "issue").count()).isEqualTo(1);
        assertThat(meters.get("ingestion.reconcile.last.success.seconds").gauge().value()).isPositive();
    }

    @Test
    void countersExistAtZeroBeforeAnythingIsResent() {
        reconciler(500);

        // Prometheus only alerts on an increase it saw start from a known value.
        assertThat(meters.counter("ingestion.reconcile.resent", "type", "attachment").count()).isZero();
    }

    @Test
    void dryRunReportsButSendsNothing() {
        when(issues.findIdsCreatedBefore(any())).thenReturn(List.of(2L));
        when(vectorization.findUnindexed(eq("issue"), anyList())).thenReturn(List.of(2L));

        IngestionReconciler.Result result = reconciler(500).run(true);

        assertThat(result.missing().get("issue")).containsExactly(2L);
        assertThat(result.resent()).isZero();
        verify(issueService, never()).resendContentEvent(any());
        // A dry run isn't a completed reconcile, so it must not silence the "hasn't run" alert.
        assertThat(meters.get("ingestion.reconcile.last.success.seconds").gauge().value()).isZero();
    }

    @Test
    void asksVectorizationInBatches() {
        List<Long> ids = new ArrayList<>();
        for (long id = 1; id <= 1200; id++) {
            ids.add(id);
        }
        when(issues.findIdsCreatedBefore(any())).thenReturn(ids);

        reconciler(500).run(true);

        // 1200 ids -> 500 + 500 + 200.
        verify(vectorization, times(3)).findUnindexed(eq("issue"), anyList());
    }

    @Test
    void stopsAtThePerRunLimit() {
        when(issues.findIdsCreatedBefore(any())).thenReturn(List.of(1L, 2L, 3L));
        when(vectorization.findUnindexed(eq("issue"), anyList())).thenReturn(List.of(1L, 2L, 3L));

        IngestionReconciler.Result result = reconciler(2).run(false);

        assertThat(result.resent()).isEqualTo(2);
        assertThat(result.hitResendLimit()).isTrue();
        verify(issueService, never()).resendContentEvent(3L);
    }
}
