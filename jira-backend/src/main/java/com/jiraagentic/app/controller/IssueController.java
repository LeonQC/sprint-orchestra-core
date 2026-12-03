package com.jiraagentic.app.controller;

import com.jiraagentic.app.dto.CreateIssueRequest;
import com.jiraagentic.app.dto.IssueDto;
import com.jiraagentic.app.dto.UpdateIssueRequest;
import com.jiraagentic.app.security.AuthSupport;
import com.jiraagentic.app.service.IssueService;
import com.jiraagentic.app.service.SpaceAccess;
import lombok.RequiredArgsConstructor;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.*;

import java.util.List;

@RestController
@RequestMapping("/api/spaces/{spaceId}/issues")
@RequiredArgsConstructor
public class IssueController {

    private final IssueService issueService;
    private final SpaceAccess spaceAccess;

    @GetMapping
    public List<IssueDto> getBySpace(@PathVariable Long spaceId, Authentication authentication) {
        spaceAccess.requireMember(spaceId, AuthSupport.extractUid(authentication));
        return issueService.findBySpace(spaceId);
    }

    @GetMapping("/{issueKey}")
    public IssueDto getByKey(@PathVariable Long spaceId, @PathVariable String issueKey,
                             Authentication authentication) {
        spaceAccess.requireMember(spaceId, AuthSupport.extractUid(authentication));
        return issueService.findByKey(spaceId, issueKey);
    }

    @PostMapping
    public IssueDto create(
            @PathVariable Long spaceId,
            @RequestBody CreateIssueRequest req,
            Authentication authentication) {
        Long userId = AuthSupport.extractUid(authentication);
        spaceAccess.requireMember(spaceId, userId);
        return issueService.create(spaceId, req, userId);
    }

    @PutMapping("/{issueKey}")
    public IssueDto update(
            @PathVariable Long spaceId,
            @PathVariable String issueKey,
            @RequestBody UpdateIssueRequest req,
            Authentication authentication) {
        Long userId = AuthSupport.extractUid(authentication);
        spaceAccess.requireMember(spaceId, userId);
        return issueService.update(spaceId, issueKey, req, userId);
    }

    @DeleteMapping("/{issueKey}")
    public ResponseEntity<Void> delete(
            @PathVariable Long spaceId,
            @PathVariable String issueKey,
            Authentication authentication) {
        Long userId = AuthSupport.extractUid(authentication);
        spaceAccess.requireMember(spaceId, userId);
        issueService.delete(spaceId, issueKey, userId);
        return ResponseEntity.noContent().build();
    }
}
