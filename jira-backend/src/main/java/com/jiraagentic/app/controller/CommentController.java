package com.jiraagentic.app.controller;

import com.jiraagentic.app.dto.CommentDto;
import com.jiraagentic.app.dto.CreateCommentRequest;
import com.jiraagentic.app.security.AuthSupport;
import com.jiraagentic.app.service.CommentService;
import com.jiraagentic.app.service.SpaceAccess;
import lombok.RequiredArgsConstructor;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.*;

import java.util.List;
import java.util.Map;

@RestController
@RequestMapping("/api/issues/{issueId}/comments")
@RequiredArgsConstructor
public class CommentController {

    private final CommentService commentService;
    private final SpaceAccess spaceAccess;

    @GetMapping
    public List<CommentDto> getByIssue(@PathVariable Long issueId, Authentication authentication) {
        spaceAccess.requireIssueMember(issueId, AuthSupport.extractUid(authentication));
        return commentService.findByIssue(issueId);
    }

    @PostMapping
    public CommentDto create(@PathVariable Long issueId, @RequestBody CreateCommentRequest req,
                             Authentication authentication) {
        Long userId = AuthSupport.extractUid(authentication);
        spaceAccess.requireIssueMember(issueId, userId);
        return commentService.create(issueId, req, userId);
    }

    @PutMapping("/{commentId}")
    public CommentDto update(@PathVariable Long issueId, @PathVariable Long commentId,
                             @RequestBody Map<String, String> body, Authentication authentication) {
        Long userId = AuthSupport.extractUid(authentication);
        spaceAccess.requireIssueMember(issueId, userId);
        return commentService.update(issueId, commentId, body.get("content"), userId);
    }

    @DeleteMapping("/{commentId}")
    public ResponseEntity<Void> delete(@PathVariable Long issueId, @PathVariable Long commentId,
                                       Authentication authentication) {
        Long userId = AuthSupport.extractUid(authentication);
        spaceAccess.requireIssueMember(issueId, userId);
        commentService.delete(issueId, commentId, userId);
        return ResponseEntity.noContent().build();
    }
}
