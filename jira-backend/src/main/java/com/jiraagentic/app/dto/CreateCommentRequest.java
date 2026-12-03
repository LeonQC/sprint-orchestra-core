package com.jiraagentic.app.dto;

import lombok.Data;

@Data
public class CreateCommentRequest {
    // No authorId: the author is always the signed-in caller. Older clients still send one; Jackson ignores it.
    private String content;
    /** Optional: the comment being answered. A reply to a reply is filed under that reply's top-level comment. */
    private Long parentId;
}
