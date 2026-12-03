package com.jiraagentic.app.controller;

import com.jiraagentic.app.dto.CreateIssueLinkRequest;
import com.jiraagentic.app.dto.IssueLinkDto;
import com.jiraagentic.app.security.AuthSupport;
import com.jiraagentic.app.service.IssueLinkService;
import com.jiraagentic.app.service.SpaceAccess;
import lombok.RequiredArgsConstructor;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.*;

import java.util.List;

@RestController
@RequestMapping("/api/issues/{issueId}/links")
@RequiredArgsConstructor
public class IssueLinkController {

    private final IssueLinkService issueLinkService;
    private final SpaceAccess spaceAccess;

    @GetMapping
    public List<IssueLinkDto> getByIssue(@PathVariable Long issueId, Authentication authentication) {
        spaceAccess.requireIssueMember(issueId, AuthSupport.extractUid(authentication));
        return issueLinkService.findByIssue(issueId);
    }

    @PostMapping
    public IssueLinkDto create(
            @PathVariable Long issueId,
            @RequestBody CreateIssueLinkRequest req,
            Authentication authentication) {
        Long userId = AuthSupport.extractUid(authentication);
        spaceAccess.requireIssueMember(issueId, userId);
        return issueLinkService.create(issueId, req, userId);
    }

    @DeleteMapping("/{linkId}")
    public ResponseEntity<Void> delete(
            @PathVariable Long issueId,
            @PathVariable Long linkId,
            Authentication authentication) {
        Long userId = AuthSupport.extractUid(authentication);
        spaceAccess.requireIssueMember(issueId, userId);
        issueLinkService.delete(issueId, linkId, userId);
        return ResponseEntity.noContent().build();
    }
}
