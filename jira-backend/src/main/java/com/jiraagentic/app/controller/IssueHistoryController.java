package com.jiraagentic.app.controller;

import com.jiraagentic.app.dto.IssueHistoryDto;
import com.jiraagentic.app.security.AuthSupport;
import com.jiraagentic.app.service.IssueHistoryService;
import com.jiraagentic.app.service.SpaceAccess;
import lombok.RequiredArgsConstructor;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.*;

import java.util.List;

@RestController
@RequestMapping("/api/issues/{issueId}/history")
@RequiredArgsConstructor
public class IssueHistoryController {

    private final IssueHistoryService issueHistoryService;
    private final SpaceAccess spaceAccess;

    @GetMapping
    public List<IssueHistoryDto> getByIssue(@PathVariable Long issueId, Authentication authentication) {
        spaceAccess.requireIssueMember(issueId, AuthSupport.extractUid(authentication));
        return issueHistoryService.findByIssue(issueId);
    }
}
