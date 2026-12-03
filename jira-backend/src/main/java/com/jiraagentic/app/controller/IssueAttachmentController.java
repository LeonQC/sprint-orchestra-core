package com.jiraagentic.app.controller;

import com.jiraagentic.app.dto.IssueAttachmentDto;
import com.jiraagentic.app.security.AuthSupport;
import com.jiraagentic.app.service.IssueAttachmentService;
import com.jiraagentic.app.service.SpaceAccess;
import lombok.RequiredArgsConstructor;
import org.springframework.core.io.Resource;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;

import java.util.List;

@RestController
@RequestMapping("/api/issues/{issueId}/attachments")
@RequiredArgsConstructor
public class IssueAttachmentController {

    private final IssueAttachmentService issueAttachmentService;
    private final SpaceAccess spaceAccess;

    @GetMapping
    public List<IssueAttachmentDto> getByIssue(@PathVariable Long issueId, Authentication authentication) {
        spaceAccess.requireIssueMember(issueId, AuthSupport.extractUid(authentication));
        return issueAttachmentService.findByIssue(issueId);
    }

    @PostMapping(consumes = "multipart/form-data")
    public IssueAttachmentDto upload(
            @PathVariable Long issueId,
            @RequestPart("file") MultipartFile file,
            @RequestParam(value = "embedded", defaultValue = "false") boolean embedded,
            Authentication authentication) {
        Long userId = AuthSupport.extractUid(authentication);
        spaceAccess.requireIssueMember(issueId, userId);
        return issueAttachmentService.upload(issueId, file, userId, !embedded);
    }

    @GetMapping("/{attachmentId}/download")
    public ResponseEntity<Resource> download(@PathVariable Long issueId, @PathVariable Long attachmentId,
                                             Authentication authentication) {
        spaceAccess.requireIssueMember(issueId, AuthSupport.extractUid(authentication));
        return issueAttachmentService.download(issueId, attachmentId);
    }

    @DeleteMapping("/{attachmentId}")
    public ResponseEntity<Void> delete(
            @PathVariable Long issueId,
            @PathVariable Long attachmentId,
            Authentication authentication) {
        Long userId = AuthSupport.extractUid(authentication);
        spaceAccess.requireIssueMember(issueId, userId);
        issueAttachmentService.delete(issueId, attachmentId, userId);
        return ResponseEntity.noContent().build();
    }
}
