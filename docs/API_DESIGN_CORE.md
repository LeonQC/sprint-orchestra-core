# Jira-like Core API Design (Current Backend)

## Table of Contents

- [Jira-like Core API Design (Current Backend)](#jira-like-core-api-design-current-backend)
  - [Overview](#overview)
  - [Conventions](#conventions)
  - [Space Access Rules](#space-access-rules)
  - [1. Auth Endpoints](#1-auth-endpoints)
  - [2. User Endpoints](#2-user-endpoints)
  - [3. Space Endpoints](#3-space-endpoints)
  - [4. Group Endpoints](#4-group-endpoints)
  - [5. Sprint Endpoints](#5-sprint-endpoints)
  - [6. Issue Endpoints](#6-issue-endpoints)
  - [7. Comment Endpoints](#7-comment-endpoints)
  - [8. Attachment Endpoints](#8-attachment-endpoints)
  - [9. Issue History Endpoints](#9-issue-history-endpoints)
  - [10. Issue Link Endpoints](#10-issue-link-endpoints)
  - [11. Code Link Endpoints](#11-code-link-endpoints)
  - [12. Space GitHub Repo Endpoints](#12-space-github-repo-endpoints)
  - [13. Label Endpoints](#13-label-endpoints)
  - [14. Search Endpoints](#14-search-endpoints)
  - [15. AI Feedback Endpoints](#15-ai-feedback-endpoints)
  - [Error Response Pattern](#error-response-pattern)
  - [Internal authoritative AI retrieval](#internal-authoritative-ai-retrieval)

---

## Overview

This document describes the APIs currently exposed by the **`jira-backend`** controllers and runtime OpenAPI contract.

- Base URL: `/api`
- Auth: clients send `Authorization: Bearer {access_token}`; jira-backend verifies the RS256 JWT itself and takes the user from its claims. Service-to-service calls send `X-Internal-Token` instead (optionally with `X-User-Id` / `X-Username` to act as a user)
- Content-Type: `application/json` unless otherwise specified
- Authorization: the acting user always comes from the token, never from a request parameter or body. Space-scoped endpoints also check that the user can access the space; see [Space Access Rules](#space-access-rules)

---

## Conventions

- `issueKey` is business key (example: `PLT-42`)
- `issueId` is numeric database id
- Most create/update endpoints currently return `200 OK` in current backend implementation
- Delete endpoints return `204 No Content`

### Persistence (data layer) in endpoint sections

Under **`Persistence (data layer)`**, each route documents:

- **`Tables:`** — primary table(s) this HTTP call is *about* (the resource you list or mutate).
- **`Flow:`** — **`Controller.method` → `Service.method` → `Repository.method`** aligned with the current Spring Boot code. Side paths (JWT issuance, S3, GitHub HTTP) are not expanded in **`Flow:`**; read the service for those. Probes with no DB (e.g. auth config) use **`Tables:` `N/A`** and state **no `JpaRepository`** in **`Flow:`**.

---

## Space Access Rules

Every controller checks access at the top of the endpoint through `SpaceAccess`, before the service runs.

**Who can access a space:** its owner (`spaces.owner_id`), a direct member (`space_members`), or a member of a group linked to the space (`space_groups` + `group_members`). Deleted spaces count as missing.

| Rule | Endpoints | Check |
|------|-----------|-------|
| Signed in | `GET /api/spaces`, `POST /api/spaces`, `/api/groups/**`, `/api/users` (read), `GET /api/search` | none beyond sign-in; lists and search are limited to the caller's own spaces |
| Space member | everything under `/api/spaces/{spaceId}/...` not listed below (issues, sprints, labels, code links, GitHub repos, member and group lists), and `GET /api/spaces/{id}` | `requireMember(spaceId)` |
| Member of the issue's space | everything under `/api/issues/{issueId}/...` (comments, attachments, history, links, code links) | `requireIssueMember(issueId)` looks up the issue's space |
| Member of the code link's space | `POST /api/code-links/{linkId}/refresh` | `requireCodeLinkMember(linkId)` |
| Space owner | `PUT` / `DELETE /api/spaces/{id}`, add/remove space members, add/remove space groups | `requireOwner(spaceId)` |
| Comment author | `PUT` / `DELETE /api/issues/{issueId}/comments/{commentId}` | the comment must belong to `issueId` and be written by the caller |
| Group admin | `PUT` / `DELETE /api/groups/{id}`, add/remove group members | `GroupService.requireGroupAdmin` |

Extra checks:

- `POST /api/issues/{issueId}/links` also needs access to the target issue's space, because links can cross spaces.
- The caller becomes the owner of a new space or group and the author of a new comment. Older clients still send `?userId=`, `?ownerId=` or `authorId`; these are ignored.

**Errors:** `401` without a valid token, `403` when the space exists but the caller cannot access it (or is not the owner / author), `404` when the space, issue or code link does not exist.

**ai-service** calls these endpoints with the internal token plus `X-User-Id` / `X-Username`, so the same rules apply to the user it acts for. Calls with the internal token and no user can only reach `/internal/**`.

---

## Purpose Definition Standard (Apply To Every API)

To make each endpoint purpose clear in real-world usage, evaluate it with four questions:

1. **When this API is called (trigger scenario):**  
   Which UI action, background workflow, or integration event invokes it.
2. **Why this API is called (business intent):**  
   The user/system goal it serves (create data, fetch data for rendering, enforce relation consistency, etc.).
3. **What this API does after being called (system effect):**  
   What is read/validated/changed, and what response the caller can use next.
4. **Which persistence it touches:**  
   Use **`Tables:`** and **`Flow:`** under **`Persistence (data layer)`** on each detailed route (see [Persistence (data layer) in endpoint sections](#persistence-data-layer-in-endpoint-sections)).

Use this as the checklist when reviewing each endpoint below.

---

## API Invocation Scenarios (All Endpoints Checklist)

This section adds the "when/why/what" for every API family so readers can understand call intent, not only request/response shape.

### 1) Auth

- `GET /api/auth/config` - **When:** login page or app bootstrap loads;

**Why:** decide whether the GitHub OAuth login option should be shown; **What:** returns the current public GitHub OAuth enablement flag.
- `GET /api/auth/demo-accounts` - **When:** the login page loads, before sign-in;

**Why:** show one-click buttons for the demo accounts; **What:** public list of accounts that have a password, with only `id`, `username`, `name`, `avatarColor` (no email). Empty when `app.auth.demo-accounts-enabled=false`.
- `POST /api/auth/token` - **When:** username/password login form is submitted;

**Why:** obtain a bearer token for protected calls; **What:** authenticates the user and returns JWT + expiry + user summary.
- `GET /.well-known/jwks.json` - **When:** ai-service or vectorization-service starts verifying tokens;

**Why:** the other services verify jira-backend's JWTs themselves; **What:** public RS256 key set (no auth required).

### 2) Users

- `GET /api/users` - **When:** assignee/reporter/member pickers open; signed-in users only;

**Why:** populate selectable users; **What:** returns user list for UI options.
- `GET /api/users/{id}` - **When:** profile/owner display needs one user; signed-in users only;

**Why:** resolve a specific user reference; **What:** returns one user DTO.
- `POST /api/users` - **When:** an ops script creates an account; internal service token only (users come from GitHub sign-in);

**Why:** register a new actor in the system; **What:** persists user and returns created user summary.
- `DELETE /api/users/{id}` - **When:** an ops script removes an account; internal service token only;

**Why:** deprovision user access; **What:** deletes user record (204).

### 3) Spaces

- `GET /api/spaces` - **When:** sidebar/project switcher loads;

**Why:** user can switch space from the list; **What:** returns the caller's spaces (owner, direct member or group member) as `SpaceDto[]`.
- `GET /api/spaces/{id}` - **When:** entering one space context;

**Why:** fetch space metadata; **What:** returns the selected space.
- `POST /api/spaces` - **When:** "Create Space" form submit;

**Why:** start a new project scope; **What:** creates the space with the caller as owner and returns it.
- `PUT /api/spaces/{id}` - **When:** space settings edited;

**Why:** rename/rebrand the space; **What:** updates name/color metadata and returns latest state.
- `DELETE /api/spaces/{id}` - **When:** the owner removes the space;

**Why:** retire project scope; **What:** sets the space soft-delete timestamp and returns 204.
- `GET /api/spaces/{id}/members` - **When:** permissions panel opens;

**Why:** view direct membership; **What:** returns member list.
- `POST /api/spaces/{id}/members` - **When:** add member action;

**Why:** grant user access; **What:** creates membership relation.
- `DELETE /api/spaces/{id}/members/{userId}` - **When:** remove member action;

**Why:** revoke user access; **What:** deletes membership relation.
- `GET /api/spaces/{id}/groups` - **When:** space-group mapping page loads;

**Why:** inspect group-based access; **What:** returns linked groups.
- `POST /api/spaces/{id}/groups` - **When:** link group to space;

**Why:** grant access to many users via group; **What:** creates space-group relation.
- `DELETE /api/spaces/{id}/groups/{groupId}` - **When:** unlink group;

**Why:** revoke inherited access path; **What:** removes space-group relation.

### 4) Groups

- `GET /api/groups` - **When:** group management page loads;

**Why:** browse available groups; **What:** returns all groups.
- `GET /api/groups/{id}` - **When:** group detail page opens;

**Why:** inspect one group; **What:** returns group metadata and member context.
- `POST /api/groups` - **When:** create team/group action;

**Why:** define reusable permission set; **What:** creates the group with the caller as owner.
- `PUT /api/groups/{id}` - **When:** group info edited;

**Why:** maintain naming/description; **What:** updates and returns group.
- `DELETE /api/groups/{id}` - **When:** group is retired;

**Why:** remove obsolete access structure; **What:** deletes group.
- `GET /api/groups/{id}/members` - **When:** membership editor opens;

**Why:** audit current members; **What:** returns users in group.
- `POST /api/groups/{id}/members` - **When:** add user to group;

**Why:** grant permissions via group inheritance; **What:** creates membership.
- `DELETE /api/groups/{id}/members/{userId}` - **When:** remove user from group;

**Why:** revoke inherited permissions; **What:** removes membership.

### 5) Sprints

- `GET /api/spaces/{spaceId}/sprints` - **When:** board/backlog sprint selector loads;

**Why:** show planning cycles; **What:** returns sprint list in space.
- `GET /api/spaces/{spaceId}/sprints/{id}` - **When:** sprint detail opens;

**Why:** view one sprint's schedule/state; **What:** returns one sprint.
- `POST /api/spaces/{spaceId}/sprints` - **When:** sprint planning creates cycle;

**Why:** define execution window; **What:** creates sprint.
- `PUT /api/spaces/{spaceId}/sprints/{id}` - **When:** sprint timeline/status changes;

**Why:** keep plan current; **What:** updates sprint and returns its latest state.
- `POST /api/spaces/{spaceId}/sprints/{id}/complete` - **When:** the user completes an active sprint;

**Why:** close the iteration and intentionally relocate incomplete issues; **What:** completes the sprint and moves incomplete issues to backlog, an existing future sprint, or a new future sprint.
- `POST /api/spaces/{spaceId}/sprints/{id}/reorder` - **When:** a future sprint is moved in the backlog;

**Why:** persist manual sprint ordering; **What:** updates `sprint_order` values and returns the full ordered sprint list.
- `DELETE /api/spaces/{spaceId}/sprints/{id}` - **When:** invalid/obsolete sprint removed;

**Why:** clean planning artifacts; **What:** moves its issues to the next future sprint or backlog, then deletes the sprint.

### 6) Issues

- `GET /api/spaces/{spaceId}/issues` - **When:** board/backlog/ticket list loads;

**Why:** render work items; **What:** returns issues in space.
- `GET /api/spaces/{spaceId}/issues/{issueKey}` - **When:** opening ticket detail by key;

**Why:** view one issue complete context; **What:** returns issue DTO.
- `POST /api/spaces/{spaceId}/issues` - **When:** create ticket form submit;

**Why:** track new unit of work; **What:** creates issue and assigns generated key.
- `PUT /api/spaces/{spaceId}/issues/{issueKey}` - **When:** status/assignee/labels/etc. edited;

**Why:** progress and reprioritize work; **What:** updates fields and returns latest issue.
- `DELETE /api/spaces/{spaceId}/issues/{issueKey}` - **When:** ticket should be removed;

**Why:** eliminate invalid/obsolete work item; **What:** deletes issue (and related dependency cleanup per service logic).

### 7) Comments

- `GET /api/issues/{issueId}/comments` - **When:** ticket activity panel opens;

**Why:** show discussion thread; **What:** returns comment timeline.
- `POST /api/issues/{issueId}/comments` - **When:** user submits comment;

**Why:** capture collaboration context; **What:** creates and returns the comment, with the caller as author. With `parentId` it is a reply (threads are two levels deep).
- `PUT /api/issues/{issueId}/comments/{commentId}` - **When:** the author edits their comment;

**Why:** correct/update comment content; **What:** updates and returns comment (author only).
- `DELETE /api/issues/{issueId}/comments/{commentId}` - **When:** the author removes their comment;

**Why:** remove obsolete text; **What:** deletes the comment and its replies (author only).

### 8) Attachments

- `GET /api/issues/{issueId}/attachments` - **When:** attachments panel opens;

**Why:** list evidence/docs linked to issue; **What:** returns attachment metadata list.
- `POST /api/issues/{issueId}/attachments` - **When:** file upload action;

**Why:** attach logs/screenshots/spec files to issue; **What:** stores file + metadata row and returns attachment DTO.
- `GET /api/issues/{issueId}/attachments/{attachmentId}/download` - **When:** user clicks download;

**Why:** retrieve original file content; **What:** streams binary payload.
- `DELETE /api/issues/{issueId}/attachments/{attachmentId}` - **When:** remove bad/old file;

**Why:** clean issue artifacts; **What:** deletes metadata and backing file per implementation.

### 9) Issue History

- `GET /api/issues/{issueId}/history` - **When:** change timeline opens;

**Why:** audit who changed what and when; **What:** returns ordered history events.

### 10) Issue Links

- `GET /api/issues/{issueId}/links` - **When:** dependency panel loads;

**Why:** visualize blockers/relations; **What:** returns issue relation list.
- `POST /api/issues/{issueId}/links` - **When:** link issues action;

**Why:** encode dependency/relationship semantics; **What:** creates link and returns resulting relation DTO.
- `DELETE /api/issues/{issueId}/links/{linkId}` - **When:** unlink action;

**Why:** remove obsolete dependency; **What:** deletes relation link.

### 11) Code Links + GitHub Integration

- `GET /api/issues/{issueId}/code-links` - **When:** ticket development panel loads;

**Why:** show linked PR/commit/repo context; **What:** returns code links on issue.
- `POST /api/issues/{issueId}/code-links` - **When:** user pastes GitHub URL;

**Why:** connect work item with implementation artifact; **What:** creates code link and optional metadata enrichment.
- `DELETE /api/issues/{issueId}/code-links/{linkId}` - **When:** unlink wrong/old development reference;

**Why:** keep dev context accurate; **What:** removes code link.
- `GET /api/spaces/{spaceId}/code-links` - **When:** space-level development dashboard loads;

**Why:** review development activity across issues; **What:** returns space-wide code links.
- `POST /api/spaces/{spaceId}/code-links/refresh` - **When:** bulk refresh action;

**Why:** sync latest GitHub states/titles/activity; **What:** checks and updates all links in space.
- `POST /api/issues/{issueId}/code-links/refresh` - **When:** issue-level refresh action;

**Why:** sync links for one ticket; **What:** refreshes metadata for that issue's links.
- `POST /api/code-links/{linkId}/refresh` - **When:** targeted refresh action;

**Why:** re-sync one stale link; **What:** refreshes and returns updated link DTO.
### 12) Space GitHub Repositories

- `GET /api/spaces/{spaceId}/github-repos` - **When:** repo integration settings open;

**Why:** show configured repositories; **What:** returns connected repos.
- `POST /api/spaces/{spaceId}/github-repos` - **When:** add repository integration;

**Why:** enable scan/auto-link from that repo; **What:** creates repo mapping.
- `POST /api/spaces/{spaceId}/github-repos/bulk` - **When:** bootstrap integrations for account/org;

**Why:** reduce manual repo setup; **What:** discovers/repos and returns added/skipped stats.
- `DELETE /api/spaces/{spaceId}/github-repos/{repoId}` - **When:** disconnect repository;

**Why:** stop using repo for scans/linking; **What:** removes mapping (and dependent behavior per implementation).
- `POST /api/spaces/{spaceId}/github-repos/scan` - **When:** manual or scheduled scan;

**Why:** discover issue references and keep links up to date; **What:** scans repo activity and returns scan stats.

### 13) Labels

- `GET /api/spaces/{spaceId}/labels` - **When:** label picker or space settings loads;

**Why:** show the space-scoped label catalog; **What:** returns active labels for the space (excludes soft-deleted and the internal `flagged` label).
- `POST /api/spaces/{spaceId}/labels` - **When:** user creates a new label from settings or inline picker;

**Why:** add a reusable tag to the space catalog; **What:** creates or reactivates a label and returns `LabelDto`. Reserved names (`bug`, `story`, `epic`, `flagged`) are rejected.
- `DELETE /api/spaces/{spaceId}/labels/{labelId}` - **When:** user removes a label from the space catalog;

**Why:** retire a label without deleting historical issue rows; **What:** soft-deletes the label, removes it from all issues in the space, and records label history events.

### 14) Search

- `GET /api/search?q=&limit=` - **When:** global quick-search box is used in the SPA;

**Why:** find issues and comments across all spaces the caller can access; **What:** returns ranked hybrid search hits scoped to the spaces the caller can access (owner, direct member or group member). Empty or blank `q` returns an empty list.

---

## Response Body Templates (Shared)

Use this section whenever an endpoint shows a DTO name without repeating every field.
The endpoint-specific section still defines status code, purpose, request, and persistence flow.

### `UserDto`

```json
{
  "id": 1,
  "username": "alice",
  "name": "Alice",
  "email": "alice@example.com",
  "avatarColor": "#5B8DEF",
  "passwordLoginEnabled": true
}
```

### `SpaceDto`

```json
{
  "id": 10,
  "name": "Platform",
  "key": "PLT",
  "color": "#2F80ED",
  "ownerId": 1,
  "members": [],
  "groups": []
}
```

`members` and `groups` may be `null` on service paths that do not populate those nested collections.

### `GroupDto`

```json
{
  "id": 5,
  "name": "Backend Team",
  "description": "Core backend maintainers",
  "ownerId": 1,
  "ownerName": "Alice",
  "members": [
    {
      "id": 2,
      "username": "bob",
      "name": "Bob",
      "email": "bob@example.com",
      "avatarColor": "#8E44AD",
      "passwordLoginEnabled": true
    }
  ]
}
```

### `SprintDto`

```json
{
  "id": 101,
  "spaceId": 10,
  "name": "Sprint 25",
  "goal": "Finish ticket-detail updates",
  "startDate": "2026-04-15",
  "endDate": "2026-04-28",
  "status": "future",
  "sprintOrder": 2,
  "initialCommittedPoints": 34,
  "initialCompletedPoints": 0,
  "finalScopePoints": 42,
  "completedPoints": 38,
  "initialIssueCount": 12,
  "completedIssueCount": 10,
  "finalIssueCount": 14,
  "unestimatedIssueCount": 1,
  "commitmentCompletionPercent": 0,
  "finalScopeCompletionPercent": 90
}
```

Current service logic uses lowercase sprint statuses: `future`, `active`, and `completed`. Metric columns are populated when a sprint is completed and are derived from `sprint_issue_history`. Percent fields are computed in `SprintDto.from` and may be `null` when the underlying totals are missing or zero.

### `LabelDto`

```json
{
  "id": 501,
  "spaceId": 10,
  "name": "Frontend"
}
```

### `SearchResultDto`

```json
{
  "type": "ISSUE",
  "resultId": 1001,
  "matchType": "FULL_TEXT",
  "spaceId": 10,
  "issueId": 1001,
  "issueKey": "PLT-42",
  "title": "Fix drag order mismatch",
  "snippet": "... board view <b>repro</b> ...",
  "rank": 1042.5,
  "matchedFields": ["title", "description"],
  "exactMatch": true,
  "exactSnippet": "... board view <b>repro</b> ...",
  "updatedAt": "2026-04-29T20:05:00Z"
}
```

- `type`: `ISSUE` or `COMMENT`
- `resultId`: issue id for an `ISSUE` hit, comment id for a `COMMENT` hit; `type + resultId` is unique in a result list (`issueId` is not)
- `matchType`: `EXACT_KEY`, `FULL_TEXT`, `SUBSTRING`, or `FUZZY` (which tier found the hit)
- `matchedFields`: which fields matched, from `key`, `title`, `description`, `labels`, `attachment`, `comment`
- `exactMatch`: whether the query text appears literally (case-insensitive); the UI's "Exact only" filter uses it
- `exactSnippet`: snippet around the literal match; `null` when `exactMatch` is false
- For `COMMENT` hits, `title` holds the parent issue title and `issueId` / `issueKey` identify that parent issue

### `IssueDto`

```json
{
  "id": 1001,
  "issueKey": "PLT-42",
  "spaceId": 10,
  "sprintId": 101,
  "sprintName": "Sprint 25",
  "parentId": null,
  "parentKey": null,
  "title": "Fix drag order mismatch",
  "description": "<p>Repro in board view...</p>",
  "issueType": "bug",
  "status": "in_progress",
  "priority": "high",
  "assigneeId": 2,
  "assigneeName": "Bob",
  "reporterId": 1,
  "reporterName": "Alice",
  "storyPoints": 5,
  "startDate": "2026-04-15",
  "dueDate": "2026-04-28",
  "issueOrder": 120,
  "labels": ["board", "urgent"],
  "comments": [],
  "childKeys": [],
  "linkedIssues": [],
  "attachments": [],
  "codeLinks": [],
  "createdAt": "2026-04-15T10:00:00Z",
  "updatedAt": "2026-04-29T20:05:00Z"
}
```

Nested collections may be `null` on list paths and populated on the issue-detail path.

### `CommentDto`

```json
{
  "id": 2001,
  "issueId": 1001,
  "authorId": 2,
  "authorName": "Bob",
  "content": "<p>Root cause identified.</p>",
  "parentId": null,
  "replyToId": null,
  "createdAt": "2026-04-29T20:00:00Z"
}
```

- `parentId`: `null` for a top-level comment; for a reply, the top-level comment of its thread
- `replyToId`: the comment a reply answered (may itself be a reply); `null` after that comment is deleted

### `IssueAttachmentDto`

```json
{
  "id": 5001,
  "issueId": 1001,
  "uploaderId": 2,
  "uploaderName": "Bob",
  "originalFilename": "stacktrace.png",
  "contentType": "image/png",
  "sizeBytes": 245123,
  "createdAt": "2026-04-29T21:00:00Z",
  "listInAttachmentPanel": true
}
```

### `IssueHistoryDto`

```json
{
  "id": 6001,
  "issueId": 1001,
  "actorId": 2,
  "actorName": "Bob",
  "eventType": "field_changed",
  "fieldName": "status",
  "fromValue": "todo",
  "toValue": "in_progress",
  "description": null,
  "createdAt": "2026-04-29T20:10:00Z"
}
```

### `IssueLinkDto`

```json
{
  "id": 801,
  "relation": "blocks",
  "linkedIssueId": 1002,
  "linkedIssueKey": "PLT-43",
  "linkedIssueTitle": "Refactor drag handlers",
  "createdAt": "2026-04-29T20:30:00Z"
}
```

### `IssueCodeLinkDto`

```json
{
  "id": 9001,
  "issueId": 1001,
  "issueKey": "PLT-42",
  "url": "https://github.com/org/repo/pull/123",
  "kind": "pull_request",
  "provider": "github",
  "owner": "org",
  "repo": "repo",
  "refId": "123",
  "title": "Fix drag drop order",
  "state": "open",
  "authorLogin": "alice",
  "creatorName": "Bob",
  "createdAt": "2026-04-29T21:30:00Z",
  "lastActivityAt": "2026-04-29T23:00:00Z"
}
```

### `SpaceGithubRepoDto`

```json
{
  "id": 1,
  "spaceId": 10,
  "owner": "my-org",
  "repo": "my-repo",
  "createdAt": "2026-04-28T10:00:00Z",
  "lastScannedAt": null
}
```

### Integration Result DTOs

- `BulkImportGithubReposResult`: `discovered`, `added`, `skipped`
- `RefreshResult`: `checked`, `updated`
- `RepoScanStats`: `repoId`, `owner`, `repo`, `prsInspected`, `openPrs`, `closedPrs`, `commitsInspected`, `linksCreated`, `warning`
- `ScanResult`: `reposScanned`, `reposRemoved`, `prsInspected`, `openPrs`, `closedPrs`, `commitsInspected`, `linksCreated`, `perRepo`, `warnings`

---

## 1. Auth Endpoints

### 1.1 Get Authentication Configuration

**Purpose:** Return public authentication options used by the login UI.

**When called:** login page or application bootstrap loads.

**Why:** frontend needs to know whether the GitHub OAuth login option is enabled.

**After call:** backend returns the current `githubOAuthEnabled` configuration flag without reading application data.

**Persistence (data layer)**

**Tables:** N/A  
**Flow:** `AuthController.authConfig` → configuration property `app.oauth2.github.enabled` — no service or `JpaRepository`


**Endpoint:** `/api/auth/config`  
**Method:** `GET`

**Response:** (200 OK)

```json
{
  "githubOAuthEnabled": true
}
```

---

### 1.2 Issue JWT Token

**Purpose:** Authenticate with username/password and issue JWT used by the frontend.

**When called:** user submits login form in token mode.

**Why:** app needs bearer token for protected APIs.

**After call:** backend validates credentials and returns token + user profile used by frontend session state.

**Persistence (data layer)**

**Tables:** `users`
**Flow:** `AuthController.issueToken` → `UserService.authenticate` → `UserRepository.findByUsername`


**Endpoint:** `/api/auth/token`  
**Method:** `POST`

**Request Body:**

```json
{
  "username": "alice",
  "password": "secret123"
}
```

**Response:** (200 OK)

```json
{
  "accessToken": "eyJhbGciOi...",
  "tokenType": "Bearer",
  "expiresInMinutes": 120,
  "user": {
    "id": 1,
    "username": "alice",
    "name": "Alice",
    "email": "alice@example.com",
    "avatarColor": "#5B8DEF",
    "passwordLoginEnabled": true
  }
}
```

**Error Response:** (400 Bad Request)  
**When:** `username` or `password` is missing in request body.

```json
{
  "message": "Username and password are required"
}
```

**Error Response:** (401 Unauthorized)  
**When:** Username/password is provided but authentication fails.

```json
{
  "message": "Invalid username or password"
}
```

**Frontend Handling Recommendation:**

- `400`: show "Please enter both username and password."
- `401`: show "Invalid username or password."

---

### 1.3 Get JWT Verification Keys

**Purpose:** Publish the public key that signs jira-backend's access tokens.

**When called:** ai-service and vectorization-service fetch it to verify `Authorization: Bearer` tokens
without calling jira-backend on every request.

**Persistence (data layer)**

**Tables:** `N/A`
**Flow:** `JwksController.jwks` (no `JpaRepository`)

**Endpoint:** `/.well-known/jwks.json`  
**Method:** `GET`  
**Auth:** none

**Response:** (200 OK)

`kid` is the key's RFC 7638 thumbprint, so it stays the same across restarts with the same key.

```json
{
  "keys": [
    { "kty": "RSA", "e": "AQAB", "kid": "NzbLsXh8uDCcd-6MNwXF4W_7noWXFZAfHkxZsRGC9Xs", "n": "0vx7agoebGcQ..." }
  ]
}
```

---

## 2. User Endpoints

### 2.1 Get All Users

**Purpose:** Retrieve all users for pickers and assignment.

**When called:** issue forms, member dialogs, and filter panels load.

**Why:** UI needs selectable user options.

**After call:** backend returns user list for assignee/reporter/member selection.

**Persistence (data layer)**

**Tables:** `users`
**Flow:** `UserController.getAll` → `UserService.findAll` → `UserRepository.findAll`


**Endpoint:** `/api/users`  
**Method:** `GET`

**Response:** (200 OK)

```json
[
  {
    "id": 1,
    "username": "alice",
    "name": "Alice",
    "email": "alice@example.com",
    "avatarColor": "#5B8DEF",
    "passwordLoginEnabled": true
  }
]
```

---

### 2.2 Get User By ID

**Purpose:** Retrieve a single user by id.

**When called:** UI needs to resolve one specific user reference.

**Why:** display exact profile data for that id.

**After call:** backend returns one user DTO for rendering.

**Persistence (data layer)**

**Tables:** `users`
**Flow:** `UserController.getById` → `UserService.findById` → `UserRepository.findById`


**Endpoint:** `/api/users/{id}`  
**Method:** `GET`

**Path Parameters:**

- `id` (number)

**Response:** (200 OK)

```json
{
  "id": 1,
  "username": "alice",
  "name": "Alice",
  "email": "alice@example.com",
  "avatarColor": "#5B8DEF",
  "passwordLoginEnabled": true
}
```

---

### 2.3 Create User

**Purpose:** Create a new user.

**Auth:** internal service token (`X-Internal-Token`) only; a browser JWT gets `403`. Normal users are
created by GitHub sign-in, and the demo users by migration `V36`.

**When called:** an ops script creates an account.

**Why:** onboard a new system user.

**After call:** backend persists the user and returns created profile payload.

**Persistence (data layer)**

**Tables:** `users`
**Flow:** `UserController.create` → `UserService.create` → `UserRepository.save`


**Endpoint:** `/api/users`  
**Method:** `POST`

**Request Body:**

```json
{
  "username": "alice",
  "name": "Alice",
  "email": "alice@example.com",
  "avatarColor": "#8E44AD"
}
```

**Response:** (200 OK)

```json
{
  "id": 42,
  "username": "alice",
  "name": "Alice",
  "email": "alice@example.com",
  "avatarColor": "#8E44AD",
  "passwordLoginEnabled": false
}
```

---

### 2.4 Delete User

**Purpose:** Delete a user.

**Auth:** internal service token (`X-Internal-Token`) only; a browser JWT gets `403`.

**When called:** an ops script removes an account.

**Why:** revoke and remove an obsolete account.

**After call:** backend deletes user record and returns no-content success.

**Persistence (data layer)**

**Tables:** `users`
**Flow:** `UserController.delete` → `UserService.delete` → `UserRepository.deleteById`


**Endpoint:** `/api/users/{id}`  
**Method:** `DELETE`

**Path Parameters:**

- `id` (number)

**Response:** (204 No Content)

---

## 3. Space Endpoints

### 3.1 Get Spaces

**Purpose:** Retrieve spaces for the sidebar/picker as `SpaceDto[]`.

**When called:** sidebar/project selector loads.

**Why:** user can switch which space they work in.

**After call:** backend returns the caller's spaces: ones they own, are a direct member of, or reach through a group.

**Persistence (data layer)**

**Tables:** `spaces`, `space_members`, `group_members`, `space_groups`
**Flow:** `SpaceController.getAll` → `SpaceService.findByUser` → `SpaceRepository.findByOwnerIdAndDeletedAtIsNull` / `SpaceMemberRepository.findByUserId` / `SpaceGroupRepository.findSpaceIdsByGroupIds`


**Endpoint:** `/api/spaces`  
**Method:** `GET`  
**Access:** signed in. The user comes from the token; a `userId` query parameter from older clients is ignored.

**Response:** (200 OK) `SpaceDto[]`

See the shared `SpaceDto` template. List results populate direct members and may leave `groups` null.

---

### 3.2 Get Space By ID

**Purpose:** Retrieve one space.

**When called:** entering space detail/settings context.

**Why:** UI needs canonical space metadata.

**After call:** backend returns one `SpaceDto`.

**Persistence (data layer)**

**Tables:** `spaces`
**Flow:** `SpaceController.getById` → `SpaceService.findById` → `SpaceRepository.findByIdAndDeletedAtIsNull`


**Endpoint:** `/api/spaces/{id}`  
**Method:** `GET`  
**Access:** space member (`403` otherwise)

**Response:** (200 OK) `SpaceDto`

See the shared `SpaceDto` template.

---

### 3.3 Create Space

**Purpose:** Create a new space.

**When called:** user submits "Create Space" flow.

**Why:** initialize a new project/work area.

**After call:** backend creates the space with the caller as owner (also added to `space_members` as `ADMIN`) and returns it.

**Persistence (data layer)**

**Tables:** `spaces`
**Flow:** `SpaceController.create` → `SpaceService.create` → `SpaceRepository.save`


**Endpoint:** `/api/spaces`  
**Method:** `POST`  
**Access:** signed in. The owner is the caller; an `ownerId` query parameter from older clients is ignored.

**Request Body:**

```json
{
  "name": "Platform",
  "key": "PLT",
  "color": "#2F80ED"
}
```

**Response:** (200 OK) `SpaceDto`

See the shared `SpaceDto` template.

---

### 3.4 Update Space

**Purpose:** Update an existing space.

**When called:** space settings are edited.

**Why:** keep name/color metadata current.

**After call:** backend updates and returns the latest `SpaceDto`.

**Persistence (data layer)**

**Tables:** `spaces`
**Flow:** `SpaceController.update` → `SpaceService.update` → `SpaceRepository.save`


**Endpoint:** `/api/spaces/{id}`  
**Method:** `PUT`  
**Access:** space owner (`403` otherwise)

**Request Body:**

```json
{
  "name": "Platform Core",
  "color": "#1F6FD6"
}
```

**Response:** (200 OK) `SpaceDto`

See the shared `SpaceDto` template.

---

### 3.5 Delete Space

**Purpose:** Delete a space.

**When called:** the space owner confirms space removal.

**Why:** retire an unused project scope.

**After call:** backend sets `deleted_at`, keeps the row for history/recovery, and returns no-content success.

**Persistence (data layer)**

**Tables:** `spaces`
**Flow:** `SpaceController.delete` → `SpaceService.delete` → `SpaceRepository.save`


**Endpoint:** `/api/spaces/{id}`  
**Method:** `DELETE`  
**Access:** space owner (`403` otherwise)

**Response:** (204 No Content)

---

### 3.6 Get Space Members

**Purpose:** Retrieve direct members of a space.

**When called:** membership/permission panel opens.

**Why:** show who has direct access.

**After call:** backend returns `UserDto[]` for that space.

**Persistence (data layer)**

**Tables:** `space_members`
**Flow:** `SpaceController.getMembers` → `SpaceService.getMembers` → `SpaceMemberRepository.findBySpaceId`


**Endpoint:** `/api/spaces/{id}/members`  
**Method:** `GET`  
**Access:** space member (`403` otherwise)

**Response:** (200 OK) `UserDto[]`

```json
[
  {
    "id": 1,
    "username": "alice",
    "name": "Alice",
    "email": "alice@example.com",
    "avatarColor": "#5B8DEF",
    "passwordLoginEnabled": true
  },
  {
    "id": 2,
    "username": "alice",
    "name": "Alice",
    "email": "alice@example.com",
    "avatarColor": "#8E44AD",
    "passwordLoginEnabled": true
  }
]
```

---

### 3.7 Add Space Member

**Purpose:** Add user to space.

**When called:** the space owner adds a member from space settings.

**Why:** grant direct space access.

**After call:** backend creates membership relation and returns success.

**Persistence (data layer)**

**Tables:** `space_members`
**Flow:** `SpaceController.addMember` → `SpaceService.addMember` → `SpaceMemberRepository.save`


**Endpoint:** `/api/spaces/{id}/members`  
**Method:** `POST`  
**Access:** space owner (`403` otherwise)

**Request Body:**

```json
{
  "userId": 2,
  "role": "MEMBER"
}
```

`role` is optional and defaults to `MEMBER`.

**Response:** (200 OK, empty body)

---

### 3.8 Remove Space Member

**Purpose:** Remove user from space.

**When called:** admin removes a direct member.

**Why:** revoke direct access to space.

**After call:** backend deletes membership relation and returns no-content success.

**Persistence (data layer)**

**Tables:** `space_members`
**Flow:** `SpaceController.removeMember` → `SpaceService.removeMember` → `SpaceMemberRepository.deleteBySpaceIdAndUserId`


**Endpoint:** `/api/spaces/{id}/members/{userId}`  
**Method:** `DELETE`  
**Access:** space owner (`403` otherwise)

**Response:** (204 No Content)

---

### 3.9 Get Space Groups

**Purpose:** Retrieve groups linked to a space.

**When called:** space-group mapping view loads.

**Why:** inspect inherited group access.

**After call:** backend returns linked groups for that space.

**Persistence (data layer)**

**Tables:** `space_groups`
**Flow:** `SpaceController.getSpaceGroups` → `SpaceService.getSpaceGroups` → `SpaceGroupRepository.findBySpaceId`


**Endpoint:** `/api/spaces/{id}/groups`  
**Method:** `GET`  
**Access:** space member (`403` otherwise)

**Response:** (200 OK) `GroupDto[]`

See the shared `GroupDto` template.

---

### 3.10 Add Group To Space

**Purpose:** Link group to a space.

**When called:** admin links an existing group to space.

**Why:** grant access to many users via group membership.

**After call:** backend creates space-group relation and returns success.

**Persistence (data layer)**

**Tables:** `space_groups`
**Flow:** `SpaceController.addGroup` → `SpaceService.addGroup` → `SpaceGroupRepository.save`


**Endpoint:** `/api/spaces/{id}/groups`  
**Method:** `POST`  
**Access:** space owner (`403` otherwise)

**Request Body:**

```json
{
  "groupId": 5
}
```

**Response:** (200 OK, empty body)

---

### 3.11 Remove Group From Space

**Purpose:** Unlink group from a space.

**When called:** admin removes group-based access.

**Why:** stop inherited permissions from that group.

**After call:** backend deletes relation and returns no-content success.

**Persistence (data layer)**

**Tables:** `space_groups`
**Flow:** `SpaceController.removeGroup` → `SpaceService.removeGroup` → `SpaceGroupRepository.deleteBySpaceIdAndGroupId`


**Endpoint:** `/api/spaces/{id}/groups/{groupId}`  
**Method:** `DELETE`  
**Access:** space owner (`403` otherwise)

**Response:** (204 No Content)

---

## 4. Group Endpoints

### 4.1 Get All Groups

**Purpose:** Retrieve all groups.

**When called:** group management pages and selectors load.

**Why:** list reusable permission groups.

**After call:** backend returns `GroupDto[]`.

**Persistence (data layer)**

**Tables:** `user_groups`
**Flow:** `GroupController.getAll` → `GroupService.findAll` → `UserGroupRepository.findAllByOrderByIdAsc`


**Endpoint:** `/api/groups`  
**Method:** `GET`

**Response:** (200 OK) `GroupDto[]`

See the shared `GroupDto` template.

---

### 4.2 Get Group By ID

**Purpose:** Retrieve one group.

**When called:** opening group detail page.

**Why:** inspect a specific group's metadata and members.

**After call:** backend returns one `GroupDto`.

**Persistence (data layer)**

**Tables:** `user_groups`
**Flow:** `GroupController.getById` → `GroupService.findById` → `UserGroupRepository.findById`


**Endpoint:** `/api/groups/{id}`  
**Method:** `GET`

**Response:** (200 OK) `GroupDto`

See the shared `GroupDto` template.

---

### 4.3 Create Group

**Purpose:** Create a group.

**When called:** a user submits the create-group form.

**Why:** define reusable team/access container.

**After call:** backend creates the group with the caller as owner and returns the created `GroupDto`.

**Persistence (data layer)**

**Tables:** `user_groups`
**Flow:** `GroupController.create` → `GroupService.create` → `UserGroupRepository.save`


**Endpoint:** `/api/groups`  
**Method:** `POST`  
**Access:** signed in. The owner is the caller; an `ownerId` query parameter from older clients is ignored.

**Request Body:**

```json
{
  "name": "Backend Team",
  "description": "Core backend maintainers"
}
```

**Response:** (200 OK) `GroupDto`

See the shared `GroupDto` template.

---

### 4.4 Update Group

**Purpose:** Update a group.

**When called:** admin edits group info.

**Why:** keep group name/description accurate.

**After call:** backend updates and returns `GroupDto`.

**Persistence (data layer)**

**Tables:** `user_groups`
**Flow:** `GroupController.update` → `GroupService.update` → `UserGroupRepository.save`


**Endpoint:** `/api/groups/{id}`  
**Method:** `PUT`

**Request Body:**

```json
{
  "name": "Backend Team",
  "description": "Updated description"
}
```

**Response:** (200 OK) `GroupDto`

See the shared `GroupDto` template.

---

### 4.5 Delete Group

**Purpose:** Delete a group.

**When called:** obsolete group is removed.

**Why:** clean permission model.

**After call:** backend deletes group and returns no-content success.

**Persistence (data layer)**

**Tables:** `user_groups`
**Flow:** `GroupController.delete` → `GroupService.delete` → `UserGroupRepository.deleteById`


**Endpoint:** `/api/groups/{id}`  
**Method:** `DELETE`

**Response:** (204 No Content)

---

### 4.6 Get Group Members

**Purpose:** Retrieve group members.

**When called:** group membership panel opens.

**Why:** audit current members.

**After call:** backend returns `UserDto[]` of group members.

**Persistence (data layer)**

**Tables:** `group_members`
**Flow:** `GroupController.getMembers` → `GroupService.getMembers` → `GroupMemberRepository.findByGroupId`


**Endpoint:** `/api/groups/{id}/members`  
**Method:** `GET`

**Response:** (200 OK) `UserDto[]`

```json
[
  {
    "id": 2,
    "username": "alice",
    "name": "Alice",
    "email": "alice@example.com",
    "avatarColor": "#8E44AD",
    "passwordLoginEnabled": true
  }
]
```

---

### 4.7 Add Group Member

**Purpose:** Add user to group.

**When called:** admin adds member in group settings.

**Why:** grant permissions via group inheritance.

**After call:** backend creates group-member relation and returns success.

**Persistence (data layer)**

**Tables:** `group_members`
**Flow:** `GroupController.addMember` → `GroupService.addMember` → `GroupMemberRepository.save`


**Endpoint:** `/api/groups/{id}/members`  
**Method:** `POST`

**Request Body:**

```json
{
  "userId": 2
}
```

**Response:** (200 OK, empty body)

---

### 4.8 Remove Group Member

**Purpose:** Remove user from group.

**When called:** admin removes member from group.

**Why:** revoke inherited access from that group.

**After call:** backend deletes relation and returns no-content success.

**Persistence (data layer)**

**Tables:** `group_members`
**Flow:** `GroupController.removeMember` → `GroupService.removeMember` → `GroupMemberRepository.deleteByGroupIdAndUserId`


**Endpoint:** `/api/groups/{id}/members/{userId}`  
**Method:** `DELETE`

**Response:** (204 No Content)

---

## 5. Sprint Endpoints

### 5.1 Get Sprints By Space

**Purpose:** Retrieve all sprints in a space.

**When called:** board/backlog sprint selector loads.

**Why:** display completed, active, and future planning cycles in the correct order.

**After call:** backend validates the active space and returns completed sprints first, then active, then manually ordered future sprints.

**Persistence (data layer)**

**Tables:** `sprints`  
**Flow:** `SprintController.getBySpace` → `SprintService.findBySpace` → `SprintRepository.findBySpaceIdOrderByStartDateAsc`


**Endpoint:** `/api/spaces/{spaceId}/sprints`  
**Method:** `GET`

**Response:** (200 OK) `SprintDto[]`

```json
[
  {
    "id": 101,
    "spaceId": 10,
    "name": "Sprint 24",
    "goal": "Stabilize board workflow",
    "startDate": "2026-04-01",
    "endDate": "2026-04-14",
    "status": "active",
    "sprintOrder": 1
  }
]
```

---

### 5.2 Get Sprint By ID

**Purpose:** Retrieve a sprint by id.

**When called:** sprint detail or edit screen opens.

**Why:** load one sprint's schedule, state, and order.

**After call:** backend verifies that the sprint belongs to an active space and returns `SprintDto`.

**Persistence (data layer)**

**Tables:** `sprints`  
**Flow:** `SprintController.getById` → `SprintService.findById` → `SprintRepository.findById`


**Endpoint:** `/api/spaces/{spaceId}/sprints/{id}`  
**Method:** `GET`

**Response:** (200 OK) `SprintDto`

```json
{
  "id": 101,
  "spaceId": 10,
  "name": "Sprint 24",
  "goal": "Stabilize board workflow",
  "startDate": "2026-04-01",
  "endDate": "2026-04-14",
  "status": "active",
  "sprintOrder": 1
}
```

---

### 5.3 Create Sprint

**Purpose:** Create a sprint in a space.

**When called:** planning flow creates a new iteration.

**Why:** define an execution window and goal.

**After call:** backend validates dates, prevents active/future date overlap, enforces one active sprint, assigns the next `sprintOrder`, and returns `SprintDto`. Status defaults to `future` when omitted.

**Persistence (data layer)**

**Tables:** `sprints`  
**Flow:** `SprintController.create` → `SprintService.create` → `SprintRepository.save`


**Endpoint:** `/api/spaces/{spaceId}/sprints`  
**Method:** `POST`

**Request Body:**

```json
{
  "name": "Sprint 25",
  "goal": "Finish ticket-detail updates",
  "startDate": "2026-04-15",
  "endDate": "2026-04-28",
  "status": "future"
}
```

**Response:** (200 OK) `SprintDto`

```json
{
  "id": 102,
  "spaceId": 10,
  "name": "Sprint 25",
  "goal": "Finish ticket-detail updates",
  "startDate": "2026-04-15",
  "endDate": "2026-04-28",
  "status": "future",
  "sprintOrder": 2
}
```

---

### 5.4 Update Sprint

**Purpose:** Update sprint metadata or state.

**When called:** sprint timeline, status, goal, or name changes.

**Why:** keep the planning state current.

**After call:** backend applies non-null fields, validates dates/overlap and the single-active-sprint rule, then returns the updated `SprintDto`.

**Persistence (data layer)**

**Tables:** `sprints`  
**Flow:** `SprintController.update` → `SprintService.update` → `SprintRepository.save`


**Endpoint:** `/api/spaces/{spaceId}/sprints/{id}`  
**Method:** `PUT`

**Request Body:** same shape as create; null fields are not changed.

**Response:** (200 OK) `SprintDto`

---

### 5.5 Complete Sprint

**Purpose:** Complete an active sprint and handle its incomplete issues.

**When called:** user confirms the Complete Sprint action.

**Why:** close the iteration without leaving incomplete work attached to a completed sprint.

**After call:** completed issues remain on the sprint; incomplete issues move to backlog, an existing future sprint, or a newly created future sprint. The sprint status becomes `completed`.

**Persistence (data layer)**

**Tables:** `sprints`, `issues`  
**Flow:** `SprintController.complete` → `SprintService.complete` → `SprintRepository.findById/save` + `IssueRepository.findBySprint_Id/saveAll`


**Endpoint:** `/api/spaces/{spaceId}/sprints/{id}/complete`  
**Method:** `POST`

**Request Body:** optional when the sprint has no incomplete issues; otherwise:

```json
{
  "incompleteDestination": "future_sprint",
  "moveToSprintId": 103,
  "newSprintName": null
}
```

Allowed `incompleteDestination` values:

- `backlog`
- `future_sprint` — requires `moveToSprintId`
- `new_sprint` — `newSprintName` is optional

**Response:** (200 OK) `SprintDto`

---

### 5.6 Reorder Sprint

**Purpose:** Reorder one future sprint.

**When called:** user moves a future sprint up, down, to the top, or to the bottom of the backlog.

**Why:** persist the manually chosen future-sprint order.

**After call:** backend rewrites sequential `sprintOrder` values for future sprints and returns the complete ordered sprint list.

**Persistence (data layer)**

**Tables:** `sprints`  
**Flow:** `SprintController.reorder` → `SprintService.reorder` → `SprintRepository.findBySpaceIdAndStatusOrderBySprintOrderAscIdAsc/saveAll`


**Endpoint:** `/api/spaces/{spaceId}/sprints/{id}/reorder`  
**Method:** `POST`

**Request Body:**

```json
{
  "action": "move_to_top"
}
```

Allowed actions: `move_up`, `move_down`, `move_to_top`, `move_to_bottom`.

**Response:** (200 OK) `SprintDto[]`

---

### 5.7 Delete Sprint

**Purpose:** Delete a sprint.

**When called:** an invalid or obsolete sprint is removed.

**Why:** remove the planning artifact without orphaning its issues.

**After call:** issues move to the next future sprint in the same space, or to backlog when none exists; backend then deletes the sprint and returns no content.

**Persistence (data layer)**

**Tables:** `sprints`, `issues`  
**Flow:** `SprintController.delete` → `SprintService.delete` → `IssueRepository.findBySprint_Id/saveAll` + `SprintRepository.deleteById`


**Endpoint:** `/api/spaces/{spaceId}/sprints/{id}`  
**Method:** `DELETE`

**Response:** (204 No Content)

---

## 6. Issue Endpoints

### 6.1 Get Issues By Space

**Purpose:** Retrieve all issues in a space.

**When called:** board/backlog/ticket lists initialize.

**Why:** render work items for the space.

**After call:** backend returns issue collection for UI state.

**Persistence (data layer)**

**Tables:** `issues`
**Flow:** `IssueController.getBySpace` → `IssueService.findBySpace` → `IssueRepository.findBySpaceIdOrderByIssueOrderAsc`


**Endpoint:** `/api/spaces/{spaceId}/issues`  
**Method:** `GET`

**Response:** (200 OK) `IssueDto[]`

See the shared `IssueDto` template; list results may leave nested collections `null`.

---

### 6.2 Get Issue By Key

**Purpose:** Retrieve issue by business key.

**When called:** user opens ticket detail by issue key.

**Why:** fetch canonical data for one issue.

**After call:** backend returns one `IssueDto`.

**Persistence (data layer)**

**Tables:** `issues`
**Flow:** `IssueController.getByKey` → `IssueService.findByKey` → `IssueRepository.findByIssueKey`


**Endpoint:** `/api/spaces/{spaceId}/issues/{issueKey}`  
**Method:** `GET`

**Response:** (200 OK) `IssueDto`

See the shared `IssueDto` template. The detail path populates comments, child keys, links, attachments, and code links.

---

### 6.3 Create Issue

**Purpose:** Create issue in space.

**When called:** create-ticket form is submitted.

**Why:** track new work item.

**After call:** backend creates issue (with generated key/history) and returns created `IssueDto`.

**Persistence (data layer)**

**Tables:** `issues`
**Flow:** `IssueController.create` → `IssueService.create` → `IssueRepository.save`


**Endpoint:** `/api/spaces/{spaceId}/issues`  
**Method:** `POST`

**Request Body:**

```json
{
  "title": "Fix drag order mismatch",
  "description": "<p>Repro in board view...</p>",
  "issueType": "bug",
  "status": "todo",
  "priority": "high",
  "assigneeId": 2,
  "reporterId": 1,
  "sprintId": 101,
  "parentId": null,
  "storyPoints": 3,
  "startDate": "2026-04-29",
  "dueDate": "2026-05-02",
  "labels": ["board", "frontend"]
}
```

**Response:** (200 OK) `IssueDto`

See the shared `IssueDto` template.

---

### 6.4 Update Issue

**Purpose:** Update issue fields.

**When called:** status, assignee, labels, sprint, or ordering is edited.

**Why:** reflect current execution state.

**After call:** backend applies changes and returns updated `IssueDto`.

**Persistence (data layer)**

**Tables:** `issues`
**Flow:** `IssueController.update` → `IssueService.update` → `IssueRepository.save`


**Endpoint:** `/api/spaces/{spaceId}/issues/{issueKey}`  
**Method:** `PUT`

**Request Body:**

```json
{
  "status": "in_progress",
  "assigneeId": 2,
  "clearAssignee": false,
  "clearReporter": false,
  "sprintId": 101,
  "clearSprint": false,
  "parentId": null,
  "clearParent": true,
  "storyPoints": 5,
  "issueOrder": 120,
  "labels": ["board", "urgent"]
}
```

**Response:** (200 OK) `IssueDto`

See the shared `IssueDto` template.

---

### 6.5 Delete Issue

**Purpose:** Delete issue.

**When called:** user/admin confirms issue removal.

**Why:** remove invalid/obsolete work item.

**After call:** backend executes delete logic (including dependent cleanup) and returns no-content success.

**Persistence (data layer)**

**Tables:** `issues`
**Flow:** `IssueController.delete` → `IssueService.delete` → `IssueRepository.delete`


**Endpoint:** `/api/spaces/{spaceId}/issues/{issueKey}`  
**Method:** `DELETE`

**Response:** (204 No Content)

---

## 7. Comment Endpoints

### 7.1 Get Comments

**Purpose:** Retrieve comments for issue.

**When called:** issue activity/discussion tab opens.

**Why:** show collaboration thread.

**After call:** backend returns ordered `CommentDto[]`.

**Persistence (data layer)**

**Tables:** `comments`
**Flow:** `CommentController.getByIssue` → `CommentService.findByIssue` → `CommentRepository.findByIssueIdOrderByCreatedAtAsc`


**Endpoint:** `/api/issues/{issueId}/comments`  
**Method:** `GET`  
**Access:** member of the issue's space

**Response:** (200 OK) `CommentDto[]`

```json
[
  {
    "id": 2001,
    "issueId": 1001,
    "authorId": 2,
    "authorName": "Alice",
    "content": "<p>I can reproduce this issue.</p>",
    "createdAt": "2026-04-29T20:00:00Z"
  }
]
```

---

### 7.2 Create Comment

**Purpose:** Add a comment to issue.

**When called:** user submits new comment.

**Why:** persist discussion context.

**After call:** backend saves the comment with the caller as author, records a history event, and returns the created `CommentDto`.
Replying to a reply attaches the new comment to the same thread: `parentId` becomes the thread's
top-level comment and `replyToId` keeps the comment that was answered.

**Persistence (data layer)**

**Tables:** `comments`
**Flow:** `CommentController.create` → `CommentService.create` → `CommentRepository.save`


**Endpoint:** `/api/issues/{issueId}/comments`  
**Method:** `POST`  
**Access:** member of the issue's space

**Request Body:**

```json
{
  "content": "<p>I can reproduce this issue.</p>",
  "parentId": 1998
}
```

- `parentId` (optional): the comment being answered; omit for a top-level comment
- The author is always the caller. An `authorId` field from older clients is ignored.

**Response:** (200 OK) `CommentDto`

```json
{
  "id": 2001,
  "issueId": 1001,
  "authorId": 2,
  "authorName": "Alice",
  "content": "<p>I can reproduce this issue.</p>",
  "parentId": 1998,
  "replyToId": 1998,
  "createdAt": "2026-04-29T20:00:00Z"
}
```

---

### 7.3 Update Comment

**Purpose:** Update comment content.

**When called:** the author edits their comment.

**Why:** correct or refine discussion text.

**After call:** backend updates comment and returns updated `CommentDto`.

**Persistence (data layer)**

**Tables:** `comments`
**Flow:** `CommentController.update` → `CommentService.update` → `CommentRepository.save`


**Endpoint:** `/api/issues/{issueId}/comments/{commentId}`  
**Method:** `PUT`  
**Access:** the comment's author. The comment must belong to `issueId` (`404` otherwise); someone else's comment gives `403`.

**Request Body:**

```json
{
  "content": "<p>Root cause identified.</p>"
}
```

**Response:** (200 OK) `CommentDto`

```json
{
  "id": 2001,
  "issueId": 1001,
  "authorId": 2,
  "authorName": "Alice",
  "content": "<p>Root cause identified.</p>",
  "createdAt": "2026-04-29T20:00:00Z"
}
```

---

### 7.4 Delete Comment

**Purpose:** Delete comment.

**When called:** the author removes their comment.

**Why:** clean irrelevant or wrong discussion entry.

**After call:** backend deletes the comment (a top-level comment takes its replies with it) and returns no-content success.

**Persistence (data layer)**

**Tables:** `comments`
**Flow:** `CommentController.delete` → `CommentService.delete` → `CommentRepository.deleteById`


**Endpoint:** `/api/issues/{issueId}/comments/{commentId}`  
**Method:** `DELETE`  
**Access:** the comment's author. The comment must belong to `issueId` (`404` otherwise); someone else's comment gives `403`.

**Response:** (204 No Content)

---

## 8. Attachment Endpoints

### 8.1 Get Attachments

**Purpose:** Retrieve issue attachments.

**When called:** attachment panel opens.

**Why:** list all files linked to the issue.

**After call:** backend returns `IssueAttachmentDto[]`.

**Persistence (data layer)**

**Tables:** `issue_attachments`
**Flow:** `IssueAttachmentController.getByIssue` → `IssueAttachmentService.findByIssue` → `IssueAttachmentRepository.findByIssueIdOrderByCreatedAtDesc`


**Endpoint:** `/api/issues/{issueId}/attachments`  
**Method:** `GET`

**Response:** (200 OK) `IssueAttachmentDto[]`

See the shared `IssueAttachmentDto` template.

---

### 8.2 Upload Attachment

**Purpose:** Upload attachment to issue.

**When called:** user uploads file from issue detail.

**Why:** attach evidence/docs/assets to the ticket.

**After call:** backend stores file + metadata and returns created `IssueAttachmentDto`.

**Side effects (application — optional):** When **`APP_KAFKA_ATTACHMENT_INGESTION_ENABLED=true`**, the API service publishes an upload tracking message to the configured attachment-ingestion topic after the DB transaction commits. Attachment deletion publishes the corresponding delete tracking message after commit.

**Persistence (data layer)**

**Tables:** `issue_attachments`
**Flow:** `IssueAttachmentController.upload` → `IssueAttachmentService.upload` → `IssueAttachmentRepository.save`


**Endpoint:** `/api/issues/{issueId}/attachments`  
**Method:** `POST`  
**Content-Type:** `multipart/form-data`

**Form Fields:**

- `file` (required)
- `embedded` (optional, `true|false`, default `false`)

**Response:** (200 OK) `IssueAttachmentDto`

See the shared `IssueAttachmentDto` template.

---

### 8.3 Download Attachment

**Purpose:** Download attachment binary.

**When called:** user clicks download on an attachment.

**Why:** retrieve original file content.

**After call:** backend streams binary payload with attachment headers.

**Persistence (data layer)**

**Tables:** `issue_attachments`
**Flow:** `IssueAttachmentController.download` → `IssueAttachmentService.download` → `IssueAttachmentRepository.findById`


**Endpoint:** `/api/issues/{issueId}/attachments/{attachmentId}/download`  
**Method:** `GET`

**Response:** (200 OK, binary stream)

---

### 8.4 Delete Attachment

**Purpose:** Delete attachment.

**When called:** user removes outdated/incorrect file.

**Why:** keep issue artifacts clean.

**After call:** backend deletes metadata/file and returns no-content success.

**Important:** Deleting an attachment removes the **`issue_attachments`** row and the stored **binary** only. It **does not** automatically remove references embedded in **`issues.description`** or **`comments.content`** (e.g. HTML `data-attachment-id` / legacy `[attachment: …]` tokens). Clients may leave stale references until the user edits those fields.

**Persistence (data layer)**

**Tables:** `issue_attachments`
**Flow:** `IssueAttachmentController.delete` → `IssueAttachmentService.delete` → `IssueAttachmentRepository.delete`


**Endpoint:** `/api/issues/{issueId}/attachments/{attachmentId}`  
**Method:** `DELETE`

**Response:** (204 No Content)

---

## 9. Issue History Endpoints

### 9.1 Get Issue History

**Purpose:** Retrieve issue history timeline.

**When called:** activity/history panel opens.

**Why:** audit what changed, by whom, and when.

**After call:** backend returns history events for rendering timeline.

**Persistence (data layer)**

**Tables:** `issue_history`
**Flow:** `IssueHistoryController.getByIssue` → `IssueHistoryService.findByIssue` → `IssueHistoryRepository.findByIssueIdOrderByCreatedAtDesc`


**Endpoint:** `/api/issues/{issueId}/history`  
**Method:** `GET`

**Response:** (200 OK)

```json
[
  {
    "id": 3001,
    "issueId": 1001,
    "actorId": 2,
    "actorName": "Alice",
    "eventType": "status_changed",
    "fieldName": "status",
    "fromValue": "todo",
    "toValue": "in_progress",
    "description": null,
    "createdAt": "2026-04-29T20:00:00Z"
  }
]
```

---

## 10. Issue Link Endpoints

### 10.1 Get Issue Links

**Purpose:** Retrieve links for issue.

**When called:** dependency/link section loads.

**Why:** visualize blockers and related issues.

**After call:** backend returns `IssueLinkDto[]`.

**Persistence (data layer)**

**Tables:** `issue_links`
**Flow:** `IssueLinkController.getByIssue` → `IssueLinkService.findByIssue` → `IssueLinkRepository.findBySourceIssueIdOrTargetIssueId`


**Endpoint:** `/api/issues/{issueId}/links`  
**Method:** `GET`

**Response:** (200 OK)

```json
[
  {
    "id": 801,
    "relation": "blocks",
    "linkedIssueId": 1002,
    "linkedIssueKey": "PLT-43",
    "linkedIssueTitle": "Refactor drag handlers",
    "createdAt": "2026-04-29T20:30:00Z"
  }
]
```

---

### 10.2 Create Issue Link

**Purpose:** Create relation between two issues.

**When called:** user links one issue to another.

**Why:** encode dependency/relationship semantics.

**After call:** backend creates relation and returns created `IssueLinkDto`.

**Persistence (data layer)**

**Tables:** `issue_links`
**Flow:** `IssueLinkController.create` → `IssueLinkService.create` → `IssueLinkRepository.save`


**Endpoint:** `/api/issues/{issueId}/links`  
**Method:** `POST`  
**Access:** member of the issue's space, and of the target issue's space (links can cross spaces)

**Request Body:**

```json
{
  "relation": "blocks",
  "targetIssueKey": "PLT-43"
}
```

**Response:** (200 OK) `IssueLinkDto`

```json
{
  "id": 801,
  "relation": "blocks",
  "linkedIssueId": 1002,
  "linkedIssueKey": "PLT-43",
  "linkedIssueTitle": "Refactor drag handlers",
  "createdAt": "2026-04-29T20:30:00Z"
}
```

---

### 10.3 Delete Issue Link

**Purpose:** Delete issue relation link.

**When called:** relation is no longer valid.

**Why:** remove obsolete dependency mapping.

**After call:** backend deletes link and returns no-content success.

**Persistence (data layer)**

**Tables:** `issue_links`
**Flow:** `IssueLinkController.delete` → `IssueLinkService.delete` → `IssueLinkRepository.delete`


**Endpoint:** `/api/issues/{issueId}/links/{linkId}`  
**Method:** `DELETE`

**Response:** (204 No Content)

---

## 11. Code Link Endpoints

### 11.1 Get Issue Code Links

**Purpose:** Retrieve code links attached to issue.

**When called:** development panel opens on issue detail.

**Why:** show PR/commit/repo context for that ticket.

**After call:** backend returns `IssueCodeLinkDto[]`.

**Persistence (data layer)**

**Tables:** `issue_code_links`
**Flow:** `IssueCodeLinkController.getByIssue` → `IssueCodeLinkService.findByIssue` → `IssueCodeLinkRepository.findByIssueIdOrderByActivityDesc`


**Endpoint:** `/api/issues/{issueId}/code-links`  
**Method:** `GET`

**Response:** (200 OK) `IssueCodeLinkDto[]`

See the shared `IssueCodeLinkDto` template.

---

### 11.2 Create Issue Code Link

**Purpose:** Attach a GitHub code link (PR/commit/repo/etc.) to issue.

**When called:** user pastes a GitHub URL into issue development section.

**Why:** bind implementation artifact to issue.

**After call:** backend creates link (with metadata enrichment if available) and returns `IssueCodeLinkDto`.

**Persistence (data layer)**

**Tables:** `issue_code_links`
**Flow:** `IssueCodeLinkController.create` → `IssueCodeLinkService.create` → `IssueCodeLinkRepository.save`


**Endpoint:** `/api/issues/{issueId}/code-links`  
**Method:** `POST`

**Request Body:**

```json
{
  "url": "https://github.com/org/repo/pull/123",
  "githubToken": "github_pat_optional_for_private_repo"
}
```

**Response:** (200 OK) `IssueCodeLinkDto`

See the shared `IssueCodeLinkDto` template.

---

### 11.3 Delete Issue Code Link

**Purpose:** Remove code link from issue.

**When called:** incorrect or stale dev link is removed.

**Why:** keep issue-development mapping accurate.

**After call:** backend deletes code link and returns no-content success.

**Persistence (data layer)**

**Tables:** `issue_code_links`
**Flow:** `IssueCodeLinkController.delete` → `IssueCodeLinkService.delete` → `IssueCodeLinkRepository.delete`


**Endpoint:** `/api/issues/{issueId}/code-links/{linkId}`  
**Method:** `DELETE`

**Response:** (204 No Content)

---

### 11.4 Get Space Code Links

**Purpose:** Retrieve code links across a space.

**When called:** space-wide code/development dashboard loads.

**Why:** inspect implementation activity across issues.

**After call:** backend returns `IssueCodeLinkDto[]` for the space.

**Persistence (data layer)**

**Tables:** `issue_code_links`
**Flow:** `IssueCodeLinkController.getBySpace` → `IssueCodeLinkService.findBySpace` → `IssueCodeLinkRepository.findByIssueSpaceIdOrderByActivityDesc`


**Endpoint:** `/api/spaces/{spaceId}/code-links`  
**Method:** `GET`

**Response:** (200 OK) `IssueCodeLinkDto[]`

See the shared `IssueCodeLinkDto` template.

---

### 11.5 Refresh Space Code Links

**Purpose:** Refresh metadata for code links in a space.

**When called:** user triggers bulk refresh in space view.

**Why:** sync latest PR/commit status/title/activity from provider.

**After call:** backend re-fetches metadata and returns checked/updated counts.

**Persistence (data layer)**

**Tables:** `issue_code_links`
**Flow:** `IssueCodeLinkController.refreshSpace` → `IssueCodeLinkService.refreshSpace` → `IssueCodeLinkRepository.save`


**Endpoint:** `/api/spaces/{spaceId}/code-links/refresh`  
**Method:** `POST`

**Request Body:** (optional)

```json
{
  "githubToken": "github_pat_optional"
}
```

**Response:** (200 OK)

```json
{
  "checked": 12,
  "updated": 9
}
```

---

### 11.6 Refresh Issue Code Links

**Purpose:** Refresh metadata for one issue's code links.

**When called:** user refreshes code links from a single issue.

**Why:** sync issue-level development metadata.

**After call:** backend refreshes links on that issue and returns checked/updated counts.

**Persistence (data layer)**

**Tables:** `issue_code_links`
**Flow:** `IssueCodeLinkController.refreshIssue` → `IssueCodeLinkService.refreshIssue` → `IssueCodeLinkRepository.save`


**Endpoint:** `/api/issues/{issueId}/code-links/refresh`  
**Method:** `POST`

**Request Body:** optional token body

**Response:** (200 OK)

```json
{
  "checked": 4,
  "updated": 3
}
```

---

### 11.7 Refresh One Code Link

**Purpose:** Refresh metadata for one code link.

**When called:** user refreshes one specific link row.

**Why:** fix stale status/title on targeted link.

**After call:** backend re-fetches provider metadata and returns updated `IssueCodeLinkDto`.

**Persistence (data layer)**

**Tables:** `issue_code_links`
**Flow:** `IssueCodeLinkController.refreshOne` → `IssueCodeLinkService.refreshOne` → `IssueCodeLinkRepository.save`


**Endpoint:** `/api/code-links/{linkId}/refresh`  
**Method:** `POST`

**Request Body:** optional token body

**Response:** (200 OK) `IssueCodeLinkDto`

See the shared `IssueCodeLinkDto` template.

---

## 12. Space GitHub Repo Endpoints

### 12.1 List Space GitHub Repositories

**Purpose:** Retrieve configured GitHub repos for a space.

**When called:** integration settings screen loads.

**Why:** show currently connected repositories.

**After call:** backend returns repo mappings for that space.

**Persistence (data layer)**

**Tables:** `space_github_repos`
**Flow:** `SpaceGithubRepoController.list` → `GithubScanService.listRepos` → `SpaceGithubRepoRepository.findBySpaceIdOrderByCreatedAtAsc`


**Endpoint:** `/api/spaces/{spaceId}/github-repos`  
**Method:** `GET`

**Response:** (200 OK)

```json
[
  {
    "id": 1,
    "spaceId": 10,
    "owner": "my-org",
    "repo": "my-repo",
    "createdAt": "2026-04-28T10:00:00Z",
    "lastScannedAt": null
  }
]
```

---

### 12.2 Add Space GitHub Repository

**Purpose:** Add one GitHub repo to space.

**When called:** user connects a repo manually.

**Why:** enable scan/linking from that repository.

**After call:** backend creates repo mapping and returns `SpaceGithubRepoDto`.

**Persistence (data layer)**

**Tables:** `space_github_repos`
**Flow:** `SpaceGithubRepoController.add` → `GithubScanService.addRepo` → `SpaceGithubRepoRepository.save`


**Endpoint:** `/api/spaces/{spaceId}/github-repos`  
**Method:** `POST`

**Request Body:**

```json
{
  "target": "my-org/my-repo"
}
```

**Response:** (200 OK) `SpaceGithubRepoDto`

```json
{
  "id": 1,
  "spaceId": 10,
  "owner": "my-org",
  "repo": "my-repo",
  "createdAt": "2026-04-28T10:00:00Z",
  "lastScannedAt": null
}
```

---

### 12.3 Bulk Import Space GitHub Repositories

**Purpose:** Bulk-import repos from user/org account.

**When called:** user wants one-shot onboarding of many repos.

**Why:** reduce manual repo connection steps.

**After call:** backend discovers repos, adds new ones, and returns discovered/added/skipped counts.

**Persistence (data layer)**

**Tables:** `spaces`, `space_github_repos`
**Flow:** `SpaceGithubRepoController.bulkImport` → `GithubScanService.bulkAddReposFromAccount` → `SpaceRepository.save` + `SpaceGithubRepoRepository.save`


**Endpoint:** `/api/spaces/{spaceId}/github-repos/bulk`  
**Method:** `POST`

**Request Body:**

```json
{
  "account": "my-org",
  "githubToken": "github_pat_optional"
}
```

**Response:** (200 OK)

```json
{
  "discovered": 25,
  "added": 18,
  "skipped": 7
}
```

---

### 12.4 Remove Space GitHub Repository

**Purpose:** Remove one configured repo from space.

**When called:** user disconnects a repository integration.

**Why:** stop scans/associations from that repo.

**After call:** backend removes mapping and returns no-content success.

**Persistence (data layer)**

**Tables:** `space_github_repos`, `issue_code_links`
**Flow:** `SpaceGithubRepoController.remove` → `GithubScanService.removeRepo` → `IssueCodeLinkService.removeLinksForGithubRepoInSpace` + `SpaceGithubRepoRepository.delete`


**Endpoint:** `/api/spaces/{spaceId}/github-repos/{repoId}`  
**Method:** `DELETE`

**Response:** (204 No Content)

---

### 12.5 Scan Space GitHub Repositories

**Purpose:** Scan configured repos and create/update issue code links.

**When called:** user triggers manual sync (or scheduled job calls equivalent).

**Why:** discover issue references and refresh code-link graph.

**After call:** backend scans repo activity and returns scan stats payload.

**Persistence (data layer)**

**Tables:** `space_github_repos`, `issue_code_links`
**Flow:** `SpaceGithubRepoController.scan` → `GithubScanService.scanSpace` → `SpaceGithubRepoRepository.save/delete` + `IssueCodeLinkService.create/refreshOne`


**Endpoint:** `/api/spaces/{spaceId}/github-repos/scan`  
**Method:** `POST`

**Request Body:** (optional)

```json
{
  "githubToken": "github_pat_optional"
}
```

**Response:** (200 OK)

```json
{
  "reposScanned": 4,
  "reposRemoved": 0,
  "prsInspected": 120,
  "openPrs": 12,
  "closedPrs": 108,
  "commitsInspected": 650,
  "linksCreated": 14,
  "perRepo": [
    {
      "repoId": 1,
      "owner": "my-org",
      "repo": "my-repo",
      "prsInspected": 30,
      "openPrs": 4,
      "closedPrs": 26,
      "commitsInspected": 160,
      "linksCreated": 5,
      "warning": null
    }
  ],
  "warnings": []
}
```

---

## 13. Label Endpoints

### 13.1 List Space Labels

**Purpose:** Retrieve the active label catalog for one space.

**When called:** label picker, filter panel, or space label settings loads.

**Why:** UI needs selectable labels scoped to the current space.

**After call:** backend returns active labels ordered by name. Soft-deleted labels and the internal `flagged` label are omitted.

**Persistence (data layer)**

**Tables:** `labels`  
**Flow:** `LabelController.getBySpace` → `LabelService.findBySpace` → `LabelRepository.findBySpace_IdAndDeletedAtIsNullOrderByNameAsc`

**Endpoint:** `/api/spaces/{spaceId}/labels`  
**Method:** `GET`

**Response:** (200 OK) `LabelDto[]`

See the shared `LabelDto` template.

---

### 13.2 Create Space Label

**Purpose:** Create or reactivate a label in the space catalog.

**When called:** user submits a new label name from settings or an inline create action.

**Why:** add a reusable tag that can be assigned to issues in this space.

**After call:** backend normalizes the name, rejects reserved values (`bug`, `story`, `epic`, `flagged`), creates a new row or reactivates a soft-deleted row with the same normalized name, and returns `LabelDto`.

**Persistence (data layer)**

**Tables:** `labels`, `spaces`  
**Flow:** `LabelController.create` → `LabelService.create` → `SpaceRepository.findActiveByIdForUpdate` + `LabelRepository.save`

**Endpoint:** `/api/spaces/{spaceId}/labels`  
**Method:** `POST`

**Request Body:**

```json
{
  "name": "Frontend"
}
```

**Response:** (200 OK) `LabelDto`

**Error Response:** (400 Bad Request) when the name is blank, too long (> 50 characters), or reserved.

---

### 13.3 Delete Space Label

**Purpose:** Soft-delete a label and remove it from all issues in the space.

**When called:** user deletes a label from space settings.

**Why:** retire a label from the catalog while preserving issue history.

**After call:** backend removes the label from every linked issue, records `labels` field changes in `issue_history`, sets `labels.deleted_at`, and returns no-content success.

**Persistence (data layer)**

**Tables:** `labels`, `issue_labels`, `issues`, `issue_history`  
**Flow:** `LabelController.delete` → `LabelService.delete` → `IssueRepository.findDistinctByLabels_Id` + `IssueRepository.saveAll` + `LabelRepository.save`

**Endpoint:** `/api/spaces/{spaceId}/labels/{labelId}`  
**Method:** `DELETE`

**Response:** (204 No Content)

---

## 14. Search Endpoints

### 14.1 Hybrid Search

**Purpose:** Search issues and comments across all spaces the caller can access.

**When called:** global quick-search UI submits a query.

**Why:** let users jump to relevant tickets or comment threads without opening each space separately.

**After call:** backend returns up to `limit` ranked hits using a tiered hybrid strategy:

1. **Exact/prefix issue-key match** (`matchType = EXACT_KEY`) — always highest priority.
2. **Full-text search** (`matchType = FULL_TEXT`) — OpenSearch `simple_query_string` + BM25 over issue title/description/labels/attachment filenames and comment content, with English stemming and separator normalization for `-`, `_`, `/`, `.`, `~`, `+` (a `pattern_replace` char filter). Field boosts: title^10, description^4, labels^2, filenames^1.
3. **Literal substring** (`matchType = SUBSTRING`) — for queries of at least three characters, issues and comments whose text contains the query as typed (catches part numbers and partial words that stemming misses). Ranked below full-text hits.
4. **Fuzzy fallback** (`matchType = FUZZY`) — OpenSearch `fuzziness: AUTO` (Levenshtein) over issue title/description, consulted only when the tiers above underfill the requested page size and the query is at least three characters. Comments have no fuzzy tier: a typo-tolerant scan of every comment in a space produced far more noise than hits.

Results are deduplicated per issue/comment, sorted by a disjoint tier offset plus native rank, and capped at 50 rows.

**Persistence (data layer)**

**Tables:** `space_members` (read-only, in Postgres — the space scope is an authorization boundary and is resolved before the search runs). Issue and comment text is read from the OpenSearch indices `orchestra-issues` / `orchestra-comments`, which are derived from Postgres and rebuilt by `POST /internal/search/reindex`.  
**Flow:** `SearchController.search` → `SearchService.search` → `SpaceMemberRepository.findActiveSpaceIdsByUserId` + `SearchQueries.searchIssuesByKeyPrefix` / `searchIssues` / `searchComments` / `searchIssuesBySubstring` / `searchCommentsBySubstring` / `searchIssuesFuzzy` (OpenSearch)

**Endpoint:** `/api/search`  
**Method:** `GET`

**Query Parameters:**

- `q` (string, required) — search text; blank values return `[]`
- `limit` (integer, optional) — max results; default `20`, clamped to `1..50`

**Response:** (200 OK) `SearchResultDto[]`

See the shared `SearchResultDto` template.

**Example:**

```http
GET /api/search?q=checkout+idempotency&limit=10
```

```json
[
  {
    "type": "ISSUE",
    "matchType": "FULL_TEXT",
    "spaceId": 10,
    "issueId": 1001,
    "issueKey": "PLT-42",
    "title": "Make checkout idempotent",
    "snippet": "... duplicate submit must not create two orders ...",
    "rank": 1042.5,
    "updatedAt": "2026-04-29T20:05:00Z"
  },
  {
    "type": "COMMENT",
    "matchType": "FULL_TEXT",
    "spaceId": 10,
    "issueId": 1001,
    "issueKey": "PLT-42",
    "title": "Make checkout idempotent",
    "snippet": "... verified idempotency key in sandbox ...",
    "rank": 1038.1,
    "updatedAt": "2026-04-28T16:20:00Z"
  }
]
```

---

## 15. AI Feedback Endpoints

Feedback on Ask AI answers and the owners' review queue. The request bodies, review rules and
receipt check are described in [AI_FEEDBACK.md](AI_FEEDBACK.md).

**Tables:** `ai_feedback`
**Flow:** `AiFeedbackController` → `AiFeedbackService` (receipt checked by `FeedbackReceiptVerifier`; SQL through `NamedParameterJdbcTemplate`, ownership through `SpaceMemberRepository`)

| Method | Path | Purpose |
|---|---|---|
| POST | `/api/ai-feedback` | Submit a rating for an answer, with the signed receipt ai-service returned |
| GET | `/api/ai-feedback` | Review queue for spaces the caller owns; `status`, `query`, `page` |
| GET | `/api/ai-feedback/{id}` | One item: question, answer snapshot, user feedback and review |
| PUT | `/api/ai-feedback/{id}` | Save the review (`409` if someone else saved first) |

---

## Error Response Pattern

Errors handled by `GlobalExceptionHandler` use:

```json
{
  "status": 400,
  "message": "Invalid request",
  "timestamp": "2026-07-17T12:00:00"
}
```

The auth-token endpoint's explicit `400` and `401` responses contain only `message`. Spring Security failures (missing, expired or invalid token) may use their own `401` / `403` body.

Common status codes:

- `400 Bad Request`
- `401 Unauthorized` (no valid token)
- `403 Forbidden` (signed in, but not a member of the space, not its owner, or not the comment's author; see [Space Access Rules](#space-access-rules))
- `404 Not Found` (includes a space, issue or code link that does not exist)
- `409 Conflict`
- `500 Internal Server Error`


## Internal authoritative AI retrieval

These private endpoints require `X-Internal-Token` with the internal-service role; public edge routes
do not expose `/internal/**`. The authenticated AI boundary supplies the caller's authorized
`space_ids`; no model-supplied scope is trusted.

| Method | Path | Source |
|---|---|---|
| POST | `/internal/retrieval/issues/query` | `pocdb.public.issues` with sprint/parent/assignee joins; exact totals and breakdowns, limited ordered sample |
| POST | `/internal/retrieval/issues/history` | Original `pocdb.public.issue_history`; filters, time range and reopen transitions |
| POST | `/internal/retrieval/sprints/query` | Original `pocdb.public.sprints`; status/date ordering and metrics |

The existing vectorization-service endpoints preserve their request/response formats and forward
structured reads here. Counts/breakdowns/rows share a read-only repeatable-read transaction; archived
spaces are excluded. Semantic and citation-text retrieval reads `pocdb.rag.chunks` in the same
PostgreSQL instance. No business table replicas are maintained. See
[AI_ARCHITECTURE.md](AI_ARCHITECTURE.md).
