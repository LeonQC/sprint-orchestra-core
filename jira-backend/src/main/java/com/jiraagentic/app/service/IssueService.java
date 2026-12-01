package com.jiraagentic.app.service;

import com.jiraagentic.app.dto.CommentDto;
import com.jiraagentic.app.dto.CreateIssueRequest;
import com.jiraagentic.app.dto.IssueDto;
import com.jiraagentic.app.dto.UpdateIssueRequest;
import com.jiraagentic.app.ingestion.SourceName;
import com.jiraagentic.app.entity.Issue;
import com.jiraagentic.app.entity.Label;
import com.jiraagentic.app.entity.Space;
import com.jiraagentic.app.entity.Sprint;
import com.jiraagentic.app.event.IssueContentChangedEvent;
import com.jiraagentic.app.event.IssueSearchIndexRequestedEvent;
import com.jiraagentic.app.event.IssueDeletedEvent;
import com.jiraagentic.app.repository.*;
import lombok.RequiredArgsConstructor;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.stream.Collectors;

@Service
@RequiredArgsConstructor
public class IssueService {

    private final IssueRepository issueRepository;
    private final SpaceRepository spaceRepository;
    private final SprintRepository sprintRepository;
    private final UserRepository userRepository;
    private final CommentRepository commentRepository;
    private final IssueHistoryService issueHistoryService;
    private final IssueLinkService issueLinkService;
    private final IssueLinkRepository issueLinkRepository;
    private final IssueAttachmentService issueAttachmentService;
    private final IssueCodeLinkService issueCodeLinkService;
    private final IssueCodeLinkRepository issueCodeLinkRepository;
    private final IssueHistoryRepository issueHistoryRepository;
    private final ActiveSpaceGuard activeSpaceGuard;
    private final LabelService labelService;
    private final SprintHistoryService sprintHistoryService;
    private final ApplicationEventPublisher applicationEventPublisher;
    private final SpaceMemberRepository spaceMemberRepository;

    /**
     * Space-scoped reads require membership (this used to check only that the space exists, so any
     * session could read any space). A {@code null} user id is a trusted internal caller (internal
     * service token, no end user) and is allowed, same as ai-service's {@code SpaceMembershipChecker}.
     */
    private void requireSpaceMembership(Long spaceId, Long callerUserId) {
        if (callerUserId == null) {
            return;
        }
        if (!spaceMemberRepository.existsBySpaceIdAndUserId(spaceId, callerUserId)) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Not a member of this space");
        }
    }

    /**
     * @param callerUserId the authenticated end user, or {@code null} for a trusted internal caller
     *                     (ai-service via the internal service token, with no end-user identity).
     *                     Non-null callers must be a member of the space — see
     *                     {@link #requireSpaceMembership}.
     */
    public List<IssueDto> findBySpace(Long spaceId, Long callerUserId) {
        activeSpaceGuard.requireActive(spaceId);
        requireSpaceMembership(spaceId, callerUserId);
        List<Issue> issues = issueRepository.findBySpaceIdOrderByIssueOrderAsc(spaceId);
        if (issues.isEmpty()) {
            return List.of();
        }
        List<Long> parentIds = issues.stream().map(Issue::getId).collect(Collectors.toList());
        Map<Long, List<String>> childKeysByParent = childKeysByParentId(parentIds);
        return issues.stream()
                .map(i -> toListDto(i, childKeysByParent.getOrDefault(i.getId(), List.of())))
                .collect(Collectors.toList());
    }

    public IssueDto findByKey(Long spaceId, String issueKey) {
        Issue issue = issueRepository.findByIssueKey(issueKey)
                .orElseThrow(() -> new RuntimeException("Issue not found: " + issueKey));
        assertIssueInSpace(issue, spaceId);
        return toDto(issue);
    }

    @Transactional
    public IssueDto create(Long spaceId, CreateIssueRequest req, Long creatorUserId) {
        Space space = activeSpaceGuard.requireActive(spaceId);

        int num = space.nextIssueNumber();
        String issueKey = space.getKey() + "-" + num;
        spaceRepository.save(space);

        Issue issue = new Issue();
        issue.setIssueKey(issueKey);
        issue.setSpace(space);
        TextLimits.check("Title", req.getTitle(), TextLimits.MAX_TITLE_CHARS);
        TextLimits.check("Description", req.getDescription(), TextLimits.MAX_TEXT_CHARS);
        issue.setTitle(req.getTitle());
        issue.setDescription(req.getDescription());
        issue.setIssueType(req.getIssueType() != null ? req.getIssueType() : "task");
        if (req.getParentId() != null) {
            Issue parent = resolveParent(spaceId, req.getParentId());
            issue.setParent(parent);
            if (req.getStatus() != null) {
                issue.setStatus(req.getStatus());
            } else if (parent != null) {
                issue.setStatus(parent.getStatus());
            } else {
                issue.setStatus("planned");
            }
        } else {
            issue.setStatus(req.getStatus() != null ? req.getStatus() : "planned");
        }
        issue.setPriority(req.getPriority());
        issue.setStoryPoints(req.getStoryPoints());
        issue.setStartDate(req.getStartDate());
        issue.setDueDate(req.getDueDate());
        issue.setLabels(labelService.resolveLabels(spaceId, req.getLabels()));

        Long reporterId = req.getReporterId() != null ? req.getReporterId() : creatorUserId;
        if (reporterId != null) {
            issue.setReporter(userRepository.findById(reporterId).orElse(null));
        }

        if (req.getAssigneeId() != null) {
            issue.setAssignee(userRepository.findById(req.getAssigneeId()).orElse(null));
        }
        if (req.getSprintId() != null && !isEpicType(issue.getIssueType())) {
            issue.setSprint(resolveSprint(spaceId, req.getSprintId()));
        }

        applyEpicInvariants(issue);
        assertValidSubtaskParent(issue);
        if (issue.getSprint() != null) SprintHistoryService.assertEstimatedForSprint(issue);

        Issue saved = issueRepository.save(issue);
        sprintHistoryService.trackAdded(saved.getSprint(), saved);
        issueHistoryService.recordEvent(saved, creatorUserId, "issue_created", "Issue created");
        publishIssueContentChanged(saved);
        applicationEventPublisher.publishEvent(new IssueSearchIndexRequestedEvent(saved.getId()));
        return toDto(saved);
    }

    @Transactional
    public IssueDto update(Long spaceId, String issueKey, UpdateIssueRequest req, Long actorUserId) {
        Issue issue = issueRepository.findByIssueKey(issueKey)
                .orElseThrow(() -> new RuntimeException("Issue not found: " + issueKey));
        assertIssueInSpace(issue, spaceId);

        String oldTitle = issue.getTitle();
        String oldDescription = issue.getDescription();
        String oldIssueType = issue.getIssueType();
        String oldStatus = issue.getStatus();
        String oldPriority = issue.getPriority();
        String oldAssignee = issue.getAssignee() != null ? issue.getAssignee().getName() : null;
        String oldReporter = issue.getReporter() != null ? issue.getReporter().getName() : null;
        Sprint oldSprintEntity = issue.getSprint();
        String oldSprint = issue.getSprint() != null ? issue.getSprint().getName() : null;
        String oldParent = issue.getParent() != null ? issue.getParent().getIssueKey() : null;
        Integer oldStoryPoints = issue.getStoryPoints();
        String oldStartDate = issue.getStartDate() != null ? issue.getStartDate().toString() : null;
        String oldDueDate = issue.getDueDate() != null ? issue.getDueDate().toString() : null;
        String oldLabels = labelNames(issue);
        Integer oldIssueOrder = issue.getIssueOrder();

        TextLimits.check("Title", req.getTitle(), TextLimits.MAX_TITLE_CHARS);
        TextLimits.check("Description", req.getDescription(), TextLimits.MAX_TEXT_CHARS);
        if (req.getTitle() != null) issue.setTitle(req.getTitle());
        if (req.getDescription() != null) issue.setDescription(req.getDescription());
        if (req.getIssueType() != null) {
            boolean wasSubtask = isSubtaskType(oldIssueType);
            boolean willBeSubtask = isSubtaskType(req.getIssueType());
            if (!wasSubtask && willBeSubtask) {
                throw new IllegalArgumentException(
                        "An existing issue cannot be converted to a subtask; create it from a parent issue.");
            }
            if (wasSubtask && !willBeSubtask && issue.getParent() != null) {
                throw new IllegalArgumentException(
                        "Subtask issue type cannot be changed once the issue is a subtask.");
            }
            issue.setIssueType(req.getIssueType());
        }
        if (req.getStatus() != null) issue.setStatus(req.getStatus());
        if (req.getPriority() != null) issue.setPriority(req.getPriority());
        if (req.getStoryPoints() != null) issue.setStoryPoints(req.getStoryPoints());
        if (req.getStartDate() != null) issue.setStartDate(req.getStartDate());
        if (req.getDueDate() != null) issue.setDueDate(req.getDueDate());
        if (req.getIssueOrder() != null) issue.setIssueOrder(req.getIssueOrder());
        if (req.getLabels() != null) {
            issue.getLabels().clear();
            issue.getLabels().addAll(labelService.resolveLabels(issue.getSpace().getId(), req.getLabels()));
        }

        if (Boolean.TRUE.equals(req.getClearAssignee())) {
            issue.setAssignee(null);
        } else if (req.getAssigneeId() != null) {
            issue.setAssignee(userRepository.findById(req.getAssigneeId()).orElse(null));
        }
        if (Boolean.TRUE.equals(req.getClearReporter())) {
            issue.setReporter(null);
        } else if (req.getReporterId() != null) {
            issue.setReporter(userRepository.findById(req.getReporterId()).orElse(null));
        }
        if (Boolean.TRUE.equals(req.getClearSprint())) {
            issue.setSprint(null);
        } else if (req.getSprintId() != null) {
            issue.setSprint(resolveSprint(issue.getSpace().getId(), req.getSprintId()));
        }
        if (Boolean.TRUE.equals(req.getClearParent())) {
            issue.setParent(null);
        } else if (req.getParentId() != null) {
            issue.setParent(resolveParent(issue.getSpace().getId(), req.getParentId()));
        }

        applyEpicInvariants(issue);
        assertValidSubtaskParent(issue);
        boolean newlyAssignedToSprint = !sameSprint(oldSprintEntity, issue.getSprint()) && issue.getSprint() != null;
        boolean becameEstimatableInSprint = req.getIssueType() != null && issue.getSprint() != null;
        if (newlyAssignedToSprint || becameEstimatableInSprint) {
            SprintHistoryService.assertEstimatedForSprint(issue);
        }

        issueHistoryService.recordFieldChange(issue, actorUserId, "title", oldTitle, issue.getTitle());
        issueHistoryService.recordFieldChange(issue, actorUserId, "description", oldDescription, issue.getDescription());
        issueHistoryService.recordFieldChange(issue, actorUserId, "issueType", oldIssueType, issue.getIssueType());
        issueHistoryService.recordFieldChange(issue, actorUserId, "status", oldStatus, issue.getStatus());
        issueHistoryService.recordFieldChange(issue, actorUserId, "priority", oldPriority, issue.getPriority());
        issueHistoryService.recordFieldChange(issue, actorUserId, "assignee", oldAssignee, issue.getAssignee() != null ? issue.getAssignee().getName() : null);
        issueHistoryService.recordFieldChange(issue, actorUserId, "reporter", oldReporter, issue.getReporter() != null ? issue.getReporter().getName() : null);
        issueHistoryService.recordFieldChange(issue, actorUserId, "sprint", oldSprint, issue.getSprint() != null ? issue.getSprint().getName() : null);
        issueHistoryService.recordFieldChange(issue, actorUserId, "parent", oldParent, issue.getParent() != null ? issue.getParent().getIssueKey() : null);
        issueHistoryService.recordFieldChange(issue, actorUserId, "storyPoints", oldStoryPoints, issue.getStoryPoints());
        issueHistoryService.recordFieldChange(issue, actorUserId, "startDate", oldStartDate, issue.getStartDate() != null ? issue.getStartDate().toString() : null);
        issueHistoryService.recordFieldChange(issue, actorUserId, "dueDate", oldDueDate, issue.getDueDate() != null ? issue.getDueDate().toString() : null);
        issueHistoryService.recordFieldChange(issue, actorUserId, "labels", oldLabels, labelNames(issue));
        issueHistoryService.recordFieldChange(issue, actorUserId, "issueOrder", oldIssueOrder, issue.getIssueOrder());

        // saveAndFlush, not save: with save() the UPDATE (and @PreUpdate's updatedAt) can be deferred
        // to commit, so the response showed the PREVIOUS write's updatedAt. sprint_recovery reads this
        // field as its index watermark, so it has to be current.
        Issue saved = issueRepository.saveAndFlush(issue);
        if (!sameSprint(oldSprintEntity, saved.getSprint())) {
            sprintHistoryService.trackRemoved(oldSprintEntity, saved);
            sprintHistoryService.trackAdded(saved.getSprint(), saved);
        }
        if (req.getDescription() != null && !Objects.equals(oldDescription, saved.getDescription())) {
            issueAttachmentService.reconcileEmbeddedAttachments(saved.getId(), actorUserId);
        }
        String newParentKey = saved.getParent() != null ? saved.getParent().getIssueKey() : null;
        // Metadata is queried in this database. Only changes to searchable text need Kafka ingestion.
        if (!Objects.equals(oldTitle, saved.getTitle()) || !Objects.equals(oldDescription, saved.getDescription())
                || !Objects.equals(oldParent, newParentKey)) {
            publishIssueContentChanged(saved);
        }
        // Deliberately OUTSIDE the condition above. That one gates an expensive re-embed on a
        // specific list of fields — a list that does not include labels, so a label-only edit fires
        // nothing at all. Re-indexing costs one HTTP request, and skipping it would leave the issue
        // unfindable by its new label with no error anywhere. See IssueSearchIndexRequestedEvent.
        applicationEventPublisher.publishEvent(new IssueSearchIndexRequestedEvent(saved.getId()));
        boolean sprintChanged = req.getSprintId() != null || Boolean.TRUE.equals(req.getClearSprint());
        if (sprintChanged) {
            cascadeSprintToChildren(saved.getId(), saved.getSprint());
        }
        return toDto(issueRepository.findById(saved.getId()).orElse(saved));
    }

    /**
     * Sends this issue's ingestion event again, for {@code IngestionReconciler} when the first one
     * never reached the AI index. Published inside this transaction, so it goes out after commit
     * exactly like a normal edit.
     */
    @Transactional
    public Optional<SourceName> resendContentEvent(Long issueId) {
        Optional<Issue> issue = issueRepository.findById(issueId);
        issue.ifPresent(this::publishIssueContentChanged);
        return issue.map(SourceName::of);
    }

    private void publishIssueContentChanged(Issue issue) {
        applicationEventPublisher.publishEvent(new IssueContentChangedEvent(
                issue.getId(), issue.getIssueKey(), issue.getSpace().getId(),
                issue.getTitle(), issue.getDescription(),
                issue.getParent() != null ? issue.getParent().getIssueKey() : null,
                issue.getParent() != null ? issue.getParent().getTitle() : null,
                Instant.now()));
    }

    private void cascadeSprintToChildren(Long parentId, Sprint sprintOrNull) {
        for (Issue child : issueRepository.findByParentId(parentId)) {
            if (!isSubtaskType(child.getIssueType())) {
                continue;
            }
            Sprint oldSprint = child.getSprint();
            child.setSprint(sprintOrNull);
            Issue savedChild = issueRepository.save(child);
            if (!sameSprint(oldSprint, sprintOrNull)) {
                sprintHistoryService.trackRemoved(oldSprint, savedChild);
                sprintHistoryService.trackAdded(sprintOrNull, savedChild);
            }
            cascadeSprintToChildren(savedChild.getId(), sprintOrNull);
        }
    }

    private static boolean isEpicType(String issueType) {
        return issueType != null && "epic".equalsIgnoreCase(issueType);
    }

    private static boolean isSubtaskType(String issueType) {
        return issueType != null && "subtask".equalsIgnoreCase(issueType);
    }

    private Sprint resolveSprint(Long spaceId, Long sprintId) {
        Sprint sprint = sprintRepository.findById(sprintId)
                .orElseThrow(() -> new IllegalArgumentException("Sprint not found: " + sprintId));
        if (!sprint.getSpace().getId().equals(spaceId)) {
            throw new IllegalArgumentException("Sprint does not belong to space: " + spaceId);
        }
        if ("completed".equals(sprint.getStatus())) {
            throw new IllegalArgumentException("Issues cannot be added to a completed sprint");
        }
        return sprint;
    }

    private Issue resolveParent(Long spaceId, Long parentId) {
        Issue parent = issueRepository.findById(parentId)
                .orElseThrow(() -> new IllegalArgumentException("Parent issue not found: " + parentId));
        if (!parent.getSpace().getId().equals(spaceId)) {
            throw new IllegalArgumentException("Parent issue does not belong to space: " + spaceId);
        }
        return parent;
    }

    private static boolean sameSprint(Sprint left, Sprint right) {
        if (left == null || right == null) return left == right;
        return Objects.equals(left.getId(), right.getId());
    }

    private static String labelNames(Issue issue) {
        if (issue.getLabels() == null || issue.getLabels().isEmpty()) return "";
        return issue.getLabels().stream().map(Label::getName).collect(Collectors.joining(", "));
    }

    /**
     * Jira-style: epics are backlog-level containers — no parent, never on a sprint.
     */
    private void applyEpicInvariants(Issue issue) {
        if (!isEpicType(issue.getIssueType())) {
            return;
        }
        issue.setParent(null);
        issue.setSprint(null);
        issue.setStoryPoints(null);
    }

    private void assertValidSubtaskParent(Issue issue) {
        if (!isSubtaskType(issue.getIssueType())) {
            return;
        }
        // Parent work owns the estimate; pointing both parent and subtask would
        // double-count sprint commitment and velocity.
        issue.setStoryPoints(null);
        if (issue.getParent() == null) {
            throw new IllegalArgumentException(
                    "A subtask must have a parent issue; use Create child issue on the parent.");
        }
        if (isEpicType(issue.getParent().getIssueType())) {
            throw new IllegalArgumentException(
                    "Subtasks cannot be attached to an epic; attach them to a story or task under the epic.");
        }
    }

    @Transactional
    public void delete(Long spaceId, String issueKey, Long actorUserId) {
        Issue issue = issueRepository.findByIssueKey(issueKey)
                .orElseThrow(() -> new RuntimeException("Issue not found: " + issueKey));
        assertIssueInSpace(issue, spaceId);
        List<Long> postOrder = new ArrayList<>();
        collectSubtreePostOrder(issue.getId(), postOrder);
        for (Long issueId : postOrder) {
            purgeIssueDependencies(issueId);
            Issue toDelete = issueRepository.findById(issueId)
                    .orElseThrow(() -> new RuntimeException("Issue not found: id=" + issueId));
            // Emit before delete so the key/space are still loadable; the AFTER_COMMIT listener
            // fires only once the whole transaction commits. One event purges the issue's issue,
            // comment, and attachment vectors in the separate vector store.
            applicationEventPublisher.publishEvent(new IssueDeletedEvent(
                    toDelete.getId(), toDelete.getIssueKey(), toDelete.getSpace().getId(), Instant.now()));
            issueRepository.delete(toDelete);
        }
    }

    /** Depth-first post-order: children (any issue type) before parent. */
    private void collectSubtreePostOrder(Long parentId, List<Long> out) {
        for (Issue child : issueRepository.findByParentId(parentId)) {
            collectSubtreePostOrder(child.getId(), out);
        }
        out.add(parentId);
    }

    private void purgeIssueDependencies(Long issueId) {
        issueLinkRepository.deleteAllInvolvingIssue(issueId);
        commentRepository.deleteByIssue_Id(issueId);
        issueHistoryRepository.deleteByIssue_Id(issueId);
        issueCodeLinkRepository.deleteByIssue_Id(issueId);
        issueAttachmentService.purgeAttachmentsForIssue(issueId);
    }

    private Map<Long, List<String>> childKeysByParentId(List<Long> parentIds) {
        if (parentIds == null || parentIds.isEmpty()) {
            return Map.of();
        }
        return issueRepository.findByParent_IdIn(parentIds).stream()
                .collect(Collectors.groupingBy(
                        i -> i.getParent().getId(),
                        LinkedHashMap::new,
                        Collectors.mapping(Issue::getIssueKey, Collectors.toList())));
    }

    private void assertIssueInSpace(Issue issue, Long spaceId) {
        activeSpaceGuard.requireActive(issue.getSpace());
        if (!issue.getSpace().getId().equals(spaceId)) {
            throw new IllegalArgumentException("Issue does not belong to space: " + spaceId);
        }
    }

    /** Board/list: core issue row + subtask keys only; comments/links/attachments loaded via {@link #findByKey}. */
    private IssueDto toListDto(Issue issue, List<String> childKeys) {
        IssueDto dto = IssueDto.from(issue);
        dto.setChildKeys(childKeys);
        dto.setComments(List.of());
        dto.setLinkedIssues(List.of());
        dto.setAttachments(List.of());
        dto.setCodeLinks(List.of());
        return dto;
    }

    private IssueDto toDto(Issue issue) {
        IssueDto dto = IssueDto.from(issue);

        List<String> childKeys = issueRepository.findByParentId(issue.getId()).stream()
                .map(Issue::getIssueKey)
                .collect(Collectors.toList());
        dto.setChildKeys(childKeys);

        List<CommentDto> comments = commentRepository.findByIssueIdOrderByCreatedAtAsc(issue.getId()).stream()
                .map(CommentDto::from)
                .collect(Collectors.toList());
        dto.setComments(comments);
        dto.setLinkedIssues(issueLinkService.findByIssue(issue.getId()));
        dto.setAttachments(issueAttachmentService.findByIssue(issue.getId()));
        dto.setCodeLinks(issueCodeLinkService.findByIssue(issue.getId()));

        return dto;
    }
}
