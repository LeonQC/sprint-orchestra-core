package com.jiraagentic.app.ingestion;

import com.jiraagentic.app.entity.Space;
import com.jiraagentic.app.kafka.IngestionOutboxRepository;
import com.jiraagentic.app.repository.CommentRepository;
import com.jiraagentic.app.repository.IssueAttachmentRepository;
import com.jiraagentic.app.repository.IssueRepository;
import com.jiraagentic.app.repository.SpaceRepository;
import com.jiraagentic.app.service.CommentService;
import com.jiraagentic.app.service.IssueAttachmentService;
import com.jiraagentic.app.service.IssueService;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.MultiGauge;
import io.micrometer.core.instrument.Tags;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Keeps vectorization-service's index in step with this database when Kafka events are lost.
 * Events are published after commit and fail soft (a log line), so a Kafka outage, or a crash
 * between commit and publish, loses them silently. Three kinds of repair (the `reason` label):
 *
 * <ul>
 *   <li>never_arrived: an issue, comment or attachment ingestion has no trace of. Its event is sent again.</li>
 *   <li>edit_lost: a comment edited after ingestion last handled it. Its event is sent again. Comments
 *       only, because a comment's {@code updated_at} moves only when its text changes; an issue's also
 *       moves on a status change, which publishes nothing.</li>
 *   <li>delete_lost: something ingestion still holds that no longer exists here. vectorization-service
 *       deletes it, so Ask AI stops answering from deleted content.</li>
 * </ul>
 *
 * <p>Runs a few minutes after startup and then once a day, rather than at a fixed clock time, so an
 * environment that is only up during the day still gets checked. Two replicas may both run it;
 * that's harmless, because ingesting or deleting the same item twice changes nothing.
 */
@Component
@ConditionalOnProperty(prefix = "app.ingestion.reconcile", name = "enabled", havingValue = "true")
@Slf4j
public class IngestionReconciler {

    // vectorization-service accepts up to 1000 ids per check and 500 per delete.
    private static final int BATCH_SIZE = 500;
    // Anything created or edited more recently may still be on its way through Kafka.
    private static final Duration IN_FLIGHT_GRACE = Duration.ofMinutes(15);
    private static final List<String> SOURCE_TYPES = List.of("issue", "comment", "attachment");
    private static final String NEVER_ARRIVED = "never_arrived";
    private static final String EDIT_LOST = "edit_lost";
    private static final String DELETE_LOST = "delete_lost";
    // How long a repaired item stays listed for the alert: long enough for one email, short enough
    // not to be repeated (Alertmanager repeats every 4 hours).
    private static final Duration LIST_REPAIRED_FOR = Duration.ofHours(1);

    private final IssueRepository issueRepository;
    private final CommentRepository commentRepository;
    private final IssueAttachmentRepository attachmentRepository;
    private final SpaceRepository spaceRepository;
    private final IngestionOutboxRepository outbox;
    private final IssueService issueService;
    private final CommentService commentService;
    private final IssueAttachmentService attachmentService;
    private final VectorizationIngestionClient vectorization;
    private final MeterRegistry meterRegistry;
    private final int maxResendPerRun;
    private final int maxRemovePerRun;
    // Epoch seconds of the last completed run; 0 until the first one, so the alert ignores it.
    private final AtomicLong lastSuccessEpochSeconds = new AtomicLong(0);
    // One series per item repaired in the last hour, labelled with which item, so the alert email
    // can say which space, issue and comment or file it was.
    private final MultiGauge repairedItems;
    private final List<RecentRepair> recentRepairs = new ArrayList<>();

    public IngestionReconciler(
            IssueRepository issueRepository,
            CommentRepository commentRepository,
            IssueAttachmentRepository attachmentRepository,
            SpaceRepository spaceRepository,
            IngestionOutboxRepository outbox,
            IssueService issueService,
            CommentService commentService,
            IssueAttachmentService attachmentService,
            VectorizationIngestionClient vectorization,
            MeterRegistry meterRegistry,
            @Value("${app.ingestion.reconcile.max-resend-per-run:500}") int maxResendPerRun,
            @Value("${app.ingestion.reconcile.max-remove-per-run:500}") int maxRemovePerRun) {
        this.issueRepository = issueRepository;
        this.commentRepository = commentRepository;
        this.attachmentRepository = attachmentRepository;
        this.spaceRepository = spaceRepository;
        this.outbox = outbox;
        this.issueService = issueService;
        this.commentService = commentService;
        this.attachmentService = attachmentService;
        this.vectorization = vectorization;
        this.meterRegistry = meterRegistry;
        this.maxResendPerRun = maxResendPerRun;
        this.maxRemovePerRun = maxRemovePerRun;
        Gauge.builder("ingestion.reconcile.last.success.seconds", lastSuccessEpochSeconds, AtomicLong::get)
                .description("When the ingestion reconciler last finished (epoch seconds)")
                .register(meterRegistry);
        this.repairedItems = MultiGauge.builder("ingestion.reconcile.repaired.item")
                .description("1 for each item repaired in the last hour")
                .register(meterRegistry);
        // Create each counter at 0 now. Prometheus's increase() can't see a series whose first
        // sample is already 4, so the first repair after startup would never show.
        for (String type : SOURCE_TYPES) {
            repairedCounter(type, NEVER_ARRIVED);
            repairedCounter(type, DELETE_LOST);
        }
        repairedCounter("comment", EDIT_LOST);
    }

    public record Result(Map<String, List<Long>> neverArrived, List<Long> commentEditsLost,
                         Map<String, List<Long>> deleteLost, int resent, int removed, boolean hitLimit) {}

    private record Repair(String type, Long id, String reason) {}

    private record RecentRepair(Repair item, SourceName source, Instant at) {}

    @Scheduled(
            initialDelayString = "${app.ingestion.reconcile.first-run-delay:PT10M}",
            fixedDelayString = "${app.ingestion.reconcile.interval:PT24H}")
    public void scheduledRun() {
        try {
            run();
        } catch (Exception e) {
            // The next run tries again; the "not run in over a day" alert fires if this keeps up.
            log.warn("Ingestion reconcile failed: {}", e.getMessage());
        }
    }

    public Result run() {
        // 1. Find what's out of step.
        Instant before = Instant.now().minus(IN_FLIGHT_GRACE);
        Map<String, List<Long>> neverArrived = new LinkedHashMap<>();
        neverArrived.put("issue", findUnindexed("issue", issueRepository.findIdsCreatedBefore(before)));
        neverArrived.put("comment", findUnindexed("comment", commentRepository.findIdsCreatedBefore(before)));
        neverArrived.put("attachment", findUnindexed("attachment", attachmentRepository.findIdsCreatedBefore(before)));
        List<Long> commentEditsLost = findOutdatedComments(commentRepository.findEditTimesBefore(before));
        Map<String, List<Long>> deleteLost = new LinkedHashMap<>();
        for (String type : SOURCE_TYPES) {
            deleteLost.put(type, findDeletedHere(type));
        }

        // 2. Send the events again. A cap, so a big backlog (say, after a long Kafka outage) is spread
        //    over a few days instead of flooding ingestion, and its embedding bill, at once.
        List<Repair> toResend = new ArrayList<>();
        for (Map.Entry<String, List<Long>> entry : neverArrived.entrySet()) {
            for (Long id : entry.getValue()) {
                toResend.add(new Repair(entry.getKey(), id, NEVER_ARRIVED));
            }
        }
        for (Long id : commentEditsLost) {
            toResend.add(new Repair("comment", id, EDIT_LOST));
        }
        // Events older than the grace period still waiting in the outbox mean Kafka is down. Whatever
        // looks missing is then most likely just queued there, and re-sending would only queue it twice.
        boolean kafkaBacklog = outbox.oldestUnsentAgeSeconds() > IN_FLIGHT_GRACE.toSeconds();
        if (kafkaBacklog) {
            log.warn("Ingestion reconcile: not re-sending anything, the outbox has events waiting for Kafka");
        }
        int resent = 0;
        for (Repair item : toResend) {
            if (kafkaBacklog || resent >= maxResendPerRun) {
                break;
            }
            Optional<SourceName> source = resend(item.type(), item.id());
            repairedCounter(item.type(), item.reason()).increment();
            // Empty when it was deleted meanwhile: counted, but there is nothing to name in the email.
            source.ifPresent(name -> listForAlert(item, name));
            resent++;
        }

        // 3. Delete what no longer exists here. Also capped: if this database were ever read wrong
        //    (it looked empty), one run could otherwise wipe the whole index.
        List<Repair> toRemove = new ArrayList<>();
        for (Map.Entry<String, List<Long>> entry : deleteLost.entrySet()) {
            for (Long id : entry.getValue()) {
                if (toRemove.size() < maxRemovePerRun) {
                    toRemove.add(new Repair(entry.getKey(), id, DELETE_LOST));
                }
            }
        }
        int removed = 0;
        for (String type : SOURCE_TYPES) {
            List<Long> ids = new ArrayList<>();
            for (Repair item : toRemove) {
                if (item.type().equals(type)) {
                    ids.add(item.id());
                }
            }
            for (int start = 0; start < ids.size(); start += BATCH_SIZE) {
                List<Long> batch = ids.subList(start, Math.min(start + BATCH_SIZE, ids.size()));
                for (VectorizationIngestionClient.RemovedSource gone : vectorization.remove(type, batch)) {
                    repairedCounter(type, DELETE_LOST).increment();
                    listForAlert(new Repair(type, gone.source_id(), DELETE_LOST), nameOfRemoved(gone));
                    removed++;
                }
            }
        }

        int deleteLostCount = 0;
        for (List<Long> ids : deleteLost.values()) {
            deleteLostCount += ids.size();
        }
        boolean hitLimit = resent < toResend.size() || toRemove.size() < deleteLostCount;
        refreshRepairedItems();
        lastSuccessEpochSeconds.set(Instant.now().getEpochSecond());
        log.info("Ingestion reconcile: never arrived {}, comment edits lost {}, deleted here but still indexed {};"
                        + " re-sent {}, removed {}{}",
                sizes(neverArrived), commentEditsLost.size(), sizes(deleteLost), resent, removed,
                hitLimit ? " (hit the per-run limit)" : "");
        return new Result(neverArrived, commentEditsLost, deleteLost, resent, removed, hitLimit);
    }

    /** Drops items repaired over an hour ago from the per-item gauge; their alert then ends. */
    @Scheduled(fixedDelayString = "PT1M")
    public void refreshRepairedItems() {
        Instant cutoff = Instant.now().minus(LIST_REPAIRED_FOR);
        List<MultiGauge.Row<?>> rows = new ArrayList<>();
        synchronized (recentRepairs) {
            recentRepairs.removeIf(r -> r.at().isBefore(cutoff));
            for (RecentRepair r : recentRepairs) {
                Tags tags = Tags.of(
                        "type", r.item().type(),
                        "id", String.valueOf(r.item().id()),
                        "reason", r.item().reason(),
                        "issue", r.source().issueKey() == null ? "" : r.source().issueKey(),
                        "space", r.source().spaceName(),
                        "name", shorten(r.source().name()));
                rows.add(MultiGauge.Row.of(tags, 1));
            }
        }
        repairedItems.register(rows, true);
    }

    private void listForAlert(Repair item, SourceName source) {
        synchronized (recentRepairs) {
            recentRepairs.add(new RecentRepair(item, source, Instant.now()));
        }
    }

    /** The deleted item's own row is gone, so its space is looked up by id; vectorization-service named the rest. */
    private SourceName nameOfRemoved(VectorizationIngestionClient.RemovedSource gone) {
        String spaceName = "(unknown space)";
        if (gone.space_id() != null) {
            spaceName = spaceRepository.findById(gone.space_id()).map(Space::getName).orElse("(deleted space)");
        }
        return new SourceName(gone.issue_key(), spaceName, gone.name() == null ? "" : gone.name());
    }

    private static String shorten(String text) {
        if (text == null) {
            return "";
        }
        return text.length() <= 80 ? text : text.substring(0, 77) + "...";
    }

    private static String sizes(Map<String, List<Long>> byType) {
        List<String> parts = new ArrayList<>();
        for (Map.Entry<String, List<Long>> entry : byType.entrySet()) {
            parts.add(entry.getKey() + "s=" + entry.getValue().size());
        }
        return String.join(" ", parts);
    }

    private Counter repairedCounter(String type, String reason) {
        return Counter.builder("ingestion.reconcile.repaired")
                .description("Items repaired because their ingestion event was lost")
                .tag("type", type)
                .tag("reason", reason)
                .register(meterRegistry);
    }

    private List<Long> findUnindexed(String type, List<Long> ids) {
        List<Long> found = new ArrayList<>();
        for (int start = 0; start < ids.size(); start += BATCH_SIZE) {
            List<Long> batch = ids.subList(start, Math.min(start + BATCH_SIZE, ids.size()));
            found.addAll(vectorization.findUnindexed(type, batch));
        }
        return found;
    }

    private List<Long> findOutdatedComments(List<CommentRepository.IdAndUpdatedAt> comments) {
        List<Long> found = new ArrayList<>();
        for (int start = 0; start < comments.size(); start += BATCH_SIZE) {
            found.addAll(vectorization.findOutdatedComments(
                    comments.subList(start, Math.min(start + BATCH_SIZE, comments.size()))));
        }
        return found;
    }

    /** Ids ingestion holds that this database no longer has, page by page. */
    private List<Long> findDeletedHere(String type) {
        List<Long> found = new ArrayList<>();
        long afterId = 0;
        while (true) {
            List<Long> page = vectorization.indexedIds(type, afterId);
            if (page.isEmpty()) {
                break;
            }
            Set<Long> stillHere = new HashSet<>(existingIds(type, page));
            for (Long id : page) {
                if (!stillHere.contains(id)) {
                    found.add(id);
                }
            }
            afterId = page.get(page.size() - 1);
        }
        return found;
    }

    private List<Long> existingIds(String type, List<Long> ids) {
        return switch (type) {
            case "issue" -> issueRepository.findExistingIds(ids);
            case "comment" -> commentRepository.findExistingIds(ids);
            case "attachment" -> attachmentRepository.findExistingIds(ids);
            default -> throw new IllegalArgumentException("Unknown source type: " + type);
        };
    }

    private Optional<SourceName> resend(String type, Long id) {
        return switch (type) {
            case "issue" -> issueService.resendContentEvent(id);
            case "comment" -> commentService.resendContentEvent(id);
            case "attachment" -> attachmentService.resendUploadedEvent(id);
            default -> throw new IllegalArgumentException("Unknown source type: " + type);
        };
    }
}
