package com.jiraagentic.app.controller;

import com.jiraagentic.app.dto.CreateLabelRequest;
import com.jiraagentic.app.dto.LabelDto;
import com.jiraagentic.app.security.AuthSupport;
import com.jiraagentic.app.service.LabelService;
import com.jiraagentic.app.service.SpaceAccess;
import lombok.RequiredArgsConstructor;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.*;

import java.util.List;

@RestController
@RequestMapping("/api/spaces/{spaceId}/labels")
@RequiredArgsConstructor
public class LabelController {

    private final LabelService labelService;
    private final SpaceAccess spaceAccess;

    @GetMapping
    public List<LabelDto> getBySpace(@PathVariable Long spaceId, Authentication authentication) {
        spaceAccess.requireMember(spaceId, AuthSupport.extractUid(authentication));
        return labelService.findBySpace(spaceId);
    }

    @PostMapping
    public LabelDto create(@PathVariable Long spaceId, @RequestBody CreateLabelRequest request,
                           Authentication authentication) {
        spaceAccess.requireMember(spaceId, AuthSupport.extractUid(authentication));
        return labelService.create(spaceId, request.getName());
    }

    @DeleteMapping("/{labelId}")
    public ResponseEntity<Void> delete(
            @PathVariable Long spaceId,
            @PathVariable Long labelId,
            Authentication authentication) {
        Long userId = AuthSupport.extractUid(authentication);
        spaceAccess.requireMember(spaceId, userId);
        labelService.delete(spaceId, labelId, userId);
        return ResponseEntity.noContent().build();
    }
}
