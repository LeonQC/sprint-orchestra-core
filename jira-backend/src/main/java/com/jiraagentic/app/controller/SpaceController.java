package com.jiraagentic.app.controller;

import com.jiraagentic.app.dto.*;
import com.jiraagentic.app.security.AuthSupport;
import com.jiraagentic.app.service.SpaceAccess;
import com.jiraagentic.app.service.SpaceService;
import lombok.RequiredArgsConstructor;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.*;

import java.util.List;
import java.util.Map;

@RestController
@RequestMapping("/api/spaces")
@RequiredArgsConstructor
public class SpaceController {

    private final SpaceService spaceService;
    private final SpaceAccess spaceAccess;

    /** Only the caller's own spaces. Older clients still send ?userId=; it is ignored. */
    @GetMapping
    public List<SpaceDto> getAll(Authentication authentication) {
        return spaceService.findByUser(AuthSupport.extractUid(authentication));
    }

    @GetMapping("/{id}")
    public SpaceDto getById(@PathVariable Long id, Authentication authentication) {
        spaceAccess.requireMember(id, AuthSupport.extractUid(authentication));
        return spaceService.findById(id);
    }

    /** The caller becomes the owner. Older clients still send ?ownerId=; it is ignored. */
    @PostMapping
    public SpaceDto create(@RequestBody CreateSpaceRequest req, Authentication authentication) {
        return spaceService.create(req, AuthSupport.extractUid(authentication));
    }

    @PutMapping("/{id}")
    public SpaceDto update(@PathVariable Long id, @RequestBody CreateSpaceRequest req,
                           Authentication authentication) {
        spaceAccess.requireOwner(id, AuthSupport.extractUid(authentication));
        return spaceService.update(id, req);
    }

    @DeleteMapping("/{id}")
    public ResponseEntity<Void> delete(@PathVariable Long id, Authentication authentication) {
        spaceAccess.requireOwner(id, AuthSupport.extractUid(authentication));
        spaceService.delete(id);
        return ResponseEntity.noContent().build();
    }

    // ── Individual members ──

    @GetMapping("/{id}/members")
    public List<UserDto> getMembers(@PathVariable Long id, Authentication authentication) {
        spaceAccess.requireMember(id, AuthSupport.extractUid(authentication));
        return spaceService.getMembers(id);
    }

    @PostMapping("/{id}/members")
    public ResponseEntity<Void> addMember(@PathVariable Long id, @RequestBody AddMemberRequest req,
                                          Authentication authentication) {
        spaceAccess.requireOwner(id, AuthSupport.extractUid(authentication));
        spaceService.addMember(id, req);
        return ResponseEntity.ok().build();
    }

    @DeleteMapping("/{id}/members/{userId}")
    public ResponseEntity<Void> removeMember(@PathVariable Long id, @PathVariable Long userId,
                                             Authentication authentication) {
        spaceAccess.requireOwner(id, AuthSupport.extractUid(authentication));
        spaceService.removeMember(id, userId);
        return ResponseEntity.noContent().build();
    }

    // ── Group members ──

    @GetMapping("/{id}/groups")
    public List<GroupDto> getSpaceGroups(@PathVariable Long id, Authentication authentication) {
        spaceAccess.requireMember(id, AuthSupport.extractUid(authentication));
        return spaceService.getSpaceGroups(id);
    }

    @PostMapping("/{id}/groups")
    public ResponseEntity<Void> addGroup(@PathVariable Long id, @RequestBody Map<String, Long> body,
                                         Authentication authentication) {
        spaceAccess.requireOwner(id, AuthSupport.extractUid(authentication));
        spaceService.addGroup(id, body.get("groupId"));
        return ResponseEntity.ok().build();
    }

    @DeleteMapping("/{id}/groups/{groupId}")
    public ResponseEntity<Void> removeGroup(@PathVariable Long id, @PathVariable Long groupId,
                                            Authentication authentication) {
        spaceAccess.requireOwner(id, AuthSupport.extractUid(authentication));
        spaceService.removeGroup(id, groupId);
        return ResponseEntity.noContent().build();
    }
}
