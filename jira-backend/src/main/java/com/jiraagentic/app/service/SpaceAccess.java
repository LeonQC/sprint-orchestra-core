package com.jiraagentic.app.service;

import com.jiraagentic.app.entity.Issue;
import com.jiraagentic.app.entity.IssueCodeLink;
import com.jiraagentic.app.entity.Space;
import com.jiraagentic.app.repository.GroupMemberRepository;
import com.jiraagentic.app.repository.IssueCodeLinkRepository;
import com.jiraagentic.app.repository.IssueRepository;
import com.jiraagentic.app.repository.SpaceGroupRepository;
import com.jiraagentic.app.repository.SpaceMemberRepository;
import com.jiraagentic.app.repository.SpaceRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;

/**
 * Who may use a space. A user can access a space if they own it, are a direct member, or are in a
 * group added to it (the same rule as {@link SpaceService#findByUser}). Space settings (rename,
 * delete, members, groups) are owner-only.
 */
@Service
@RequiredArgsConstructor
public class SpaceAccess {

    private final SpaceRepository spaceRepository;
    private final SpaceMemberRepository spaceMemberRepository;
    private final SpaceGroupRepository spaceGroupRepository;
    private final GroupMemberRepository groupMemberRepository;
    private final IssueRepository issueRepository;
    private final IssueCodeLinkRepository codeLinkRepository;

    public boolean canAccess(Long spaceId, Long userId) {
        Space space = spaceRepository.findByIdAndDeletedAtIsNull(spaceId).orElse(null);
        if (space == null || userId == null) {
            return false;
        }
        if (isOwner(space, userId)) {
            return true;
        }
        if (spaceMemberRepository.existsBySpaceIdAndUserId(spaceId, userId)) {
            return true;
        }
        for (Long groupId : groupMemberRepository.findGroupIdsByUserId(userId)) {
            if (spaceGroupRepository.existsBySpaceIdAndGroupId(spaceId, groupId)) {
                return true;
            }
        }
        return false;
    }

    public boolean isOwner(Long spaceId, Long userId) {
        Space space = spaceRepository.findByIdAndDeletedAtIsNull(spaceId).orElse(null);
        return space != null && isOwner(space, userId);
    }

    /** 404 if the space does not exist, 403 if the user cannot access it. */
    public void requireMember(Long spaceId, Long userId) {
        requireSpaceExists(spaceId);
        if (!canAccess(spaceId, userId)) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "You do not have access to this space");
        }
    }

    public void requireOwner(Long spaceId, Long userId) {
        requireSpaceExists(spaceId);
        if (!isOwner(spaceId, userId)) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "Only the space owner can do this");
        }
    }

    /** For endpoints keyed by issue id: checks access to the issue's space and returns that space id. */
    public Long requireIssueMember(Long issueId, Long userId) {
        Issue issue = issueRepository.findById(issueId)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Issue not found: " + issueId));
        Long spaceId = issue.getSpace().getId();
        requireMember(spaceId, userId);
        return spaceId;
    }

    public void requireCodeLinkMember(Long linkId, Long userId) {
        IssueCodeLink link = codeLinkRepository.findById(linkId)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Code link not found: " + linkId));
        requireMember(link.getIssue().getSpace().getId(), userId);
    }

    /** Every active space the user can access. */
    public List<Long> accessibleSpaceIds(Long userId) {
        Set<Long> ids = new LinkedHashSet<>();
        for (Space space : spaceRepository.findByOwnerIdAndDeletedAtIsNull(userId)) {
            ids.add(space.getId());
        }
        ids.addAll(spaceMemberRepository.findActiveSpaceIdsByUserId(userId));
        List<Long> groupIds = groupMemberRepository.findGroupIdsByUserId(userId);
        if (!groupIds.isEmpty()) {
            // Group links don't filter deleted spaces, so drop those here.
            for (Long spaceId : spaceGroupRepository.findSpaceIdsByGroupIds(groupIds)) {
                if (spaceRepository.existsByIdAndDeletedAtIsNull(spaceId)) {
                    ids.add(spaceId);
                }
            }
        }
        return List.copyOf(ids);
    }

    private void requireSpaceExists(Long spaceId) {
        if (!spaceRepository.existsByIdAndDeletedAtIsNull(spaceId)) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "Space not found: " + spaceId);
        }
    }

    private static boolean isOwner(Space space, Long userId) {
        return space.getOwner() != null && Objects.equals(space.getOwner().getId(), userId);
    }
}
