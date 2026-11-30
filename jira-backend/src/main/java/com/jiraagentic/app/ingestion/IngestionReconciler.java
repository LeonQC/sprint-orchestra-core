package com.jiraagentic.app.ingestion;

import com.jiraagentic.app.repository.CommentRepository;
import com.jiraagentic.app.repository.IssueAttachmentRepository;
import com.jiraagentic.app.repository.IssueRepository;
import com.jiraagentic.app.service.CommentService;
import com.jiraagentic.app.service.IssueAttachmentService;
import com.jiraagentic.app.service.IssueService;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Finds issues, comments and attachments whose Kafka event never reached vectorization-service, and
 * sends the event again.
 *
 * <p>Events are published after commit and fail soft (a log line), so a Kafka outage, or a crash
 * between commit and publish, loses them silently: the item exists here but Ask AI never sees it.
 * This is the cheap repair for that, instead of an outbox.
 *
 * <p>Only catches items that never arrived at all. A lost <em>edit</em> isn't detected: issues
 * publish only when title, description or parent change, so {@code updated_at} can't tell the two
 * apart.
 *
 * <p>Runs a few minutes after startup and then once a day, rather than at a fixed clock time, so an
 * environment that is only up during the day still gets checked. Two replicas may both run it;
 * that's harmless, because ingesting the same item twice changes nothing.
 */
@Component
@ConditionalOnProperty(prefix = "app.ingestion.reconcile", name = "enabled", havingValue = "true")
@Slf4j
public class IngestionReconciler {

    // vectorization-service accepts up to 1000 ids per call.
    private static final int BATCH_SIZE = 500;
    // Anything newer may still be on its way through Kafka.
    private static final Duration IN_FLIGHT_GRACE = Duration.ofMinutes(15);
    private static final List<String> SOURCE_TYPES = List.of("issue", "comment", "attachment");

    private final IssueRepository issueRepository;
    private final CommentRepository commentRepository;
    private final IssueAttachmentRepository attachmentRepository;
    private final IssueService issueService;
    private final CommentService commentService;
    private final IssueAttachmentService attachmentService;
    private final VectorizationIngestionClient vectorization;
    private final MeterRegistry meterRegistry;
    private final int maxResendPerRun;
    // Epoch seconds of the last completed run; 0 until the first one, so the alert ignores it.
    private final AtomicLong lastSuccessEpochSeconds = new AtomicLong(0);

    public IngestionReconciler(
            IssueRepository issueRepository,
            CommentRepository commentRepository,
            IssueAttachmentRepository attachmentRepository,
            IssueService issueService,
            CommentService commentService,
            IssueAttachmentService attachmentService,
            VectorizationIngestionClient vectorization,
            MeterRegistry meterRegistry,
            @Value("${app.ingestion.reconcile.max-resend-per-run:500}") int maxResendPerRun) {
        this.issueRepository = issueRepository;
        this.commentRepository = commentRepository;
        this.attachmentRepository = attachmentRepository;
        this.issueService = issueService;
        this.commentService = commentService;
        this.attachmentService = attachmentService;
        this.vectorization = vectorization;
        this.meterRegistry = meterRegistry;
        this.maxResendPerRun = maxResendPerRun;
        Gauge.builder("ingestion.reconcile.last.success.seconds", lastSuccessEpochSeconds, AtomicLong::get)
                .description("When the ingestion reconciler last finished (epoch seconds)")
                .register(meterRegistry);
        // Create each counter at 0 now. Prometheus's increase() can't see a series whose first
        // sample is already 4, so the first re-send after startup would never alert.
        for (String type : SOURCE_TYPES) {
            resentCounter(type);
        }
    }

    public record Result(boolean dryRun, Map<String, List<Long>> missing, int resent, boolean hitResendLimit) {}

    @Scheduled(
            initialDelayString = "${app.ingestion.reconcile.first-run-delay:PT10M}",
            fixedDelayString = "${app.ingestion.reconcile.interval:PT24H}")
    public void scheduledRun() {
        try {
            run(false);
        } catch (Exception e) {
            // The next run tries again; the "not run in over a day" alert fires if this keeps up.
            log.warn("Ingestion reconcile failed: {}", e.getMessage());
        }
    }

    /** With {@code dryRun}, only reports what is missing and sends nothing. */
    public Result run(boolean dryRun) {
        Instant before = Instant.now().minus(IN_FLIGHT_GRACE);
        Map<String, List<Long>> missing = new LinkedHashMap<>();
        missing.put("issue", findMissing("issue", issueRepository.findIdsCreatedBefore(before)));
        missing.put("comment", findMissing("comment", commentRepository.findIdsCreatedBefore(before)));
        missing.put("attachment", findMissing("attachment", attachmentRepository.findIdsCreatedBefore(before)));

        int resent = 0;
        boolean hitLimit = false;
        if (!dryRun) {
            for (Map.Entry<String, List<Long>> entry : missing.entrySet()) {
                String type = entry.getKey();
                for (Long id : entry.getValue()) {
                    // A cap, so a big backlog (say, after a long Kafka outage) is spread over a few
                    // days instead of flooding ingestion, and its embedding bill, at once.
                    if (resent >= maxResendPerRun) {
                        hitLimit = true;
                        break;
                    }
                    resend(type, id);
                    resentCounter(type).increment();
                    resent++;
                }
            }
            lastSuccessEpochSeconds.set(Instant.now().getEpochSecond());
        }

        log.info("Ingestion reconcile (dryRun={}): missing issues={} comments={} attachments={}, re-sent {}{}",
                dryRun, missing.get("issue").size(), missing.get("comment").size(),
                missing.get("attachment").size(), resent, hitLimit ? " (hit the per-run limit)" : "");
        return new Result(dryRun, missing, resent, hitLimit);
    }

    private Counter resentCounter(String type) {
        return Counter.builder("ingestion.reconcile.resent")
                .description("Items re-sent because their ingestion event was lost")
                .tag("type", type)
                .register(meterRegistry);
    }

    private List<Long> findMissing(String type, List<Long> ids) {
        List<Long> missing = new ArrayList<>();
        for (int start = 0; start < ids.size(); start += BATCH_SIZE) {
            List<Long> batch = ids.subList(start, Math.min(start + BATCH_SIZE, ids.size()));
            missing.addAll(vectorization.findUnindexed(type, batch));
        }
        return missing;
    }

    private void resend(String type, Long id) {
        switch (type) {
            case "issue" -> issueService.resendContentEvent(id);
            case "comment" -> commentService.resendContentEvent(id);
            case "attachment" -> attachmentService.resendUploadedEvent(id);
            default -> throw new IllegalArgumentException("Unknown source type: " + type);
        }
    }
}
