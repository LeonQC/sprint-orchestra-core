package com.jiraagentic.app.ingestion;

import com.jiraagentic.app.entity.Comment;
import com.jiraagentic.app.entity.Issue;
import com.jiraagentic.app.entity.IssueAttachment;
import com.jiraagentic.app.search.SearchDocumentFactory;

import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.Locale;

/**
 * An item the reconciler repaired, named the way a person finds it (for the alert email), not by its
 * database id.
 * vectorization-service's issue_label / comment_label name items the same way.
 */
public record SourceName(String issueKey, String spaceName, String name) {

    private static final int SNIPPET_CHARS = 40;
    private static final DateTimeFormatter DAY = DateTimeFormatter.ofPattern("MMM d", Locale.ENGLISH)
            .withZone(ZoneOffset.UTC);

    public static SourceName of(Issue issue) {
        return new SourceName(issue.getIssueKey(), issue.getSpace().getName(),
                "issue \"" + snippet(issue.getTitle()) + "\"");
    }

    /** e.g. comment by Alice (Nov 1): "Checked again today, still waiting on th…" */
    public static SourceName of(Comment comment) {
        String author = "someone";
        if (comment.getAuthor() != null) {
            author = comment.getAuthor().getName() != null ? comment.getAuthor().getName() : comment.getAuthor().getUsername();
        }
        String day = comment.getCreatedAt() != null ? " (" + DAY.format(comment.getCreatedAt()) + ")" : "";
        Issue issue = comment.getIssue();
        return new SourceName(issue.getIssueKey(), issue.getSpace().getName(),
                "comment by " + author + day + ": \"" + snippet(comment.getContent()) + "\"");
    }

    public static SourceName of(IssueAttachment attachment) {
        Issue issue = attachment.getIssue();
        return new SourceName(issue.getIssueKey(), issue.getSpace().getName(), attachment.getOriginalFilename());
    }

    private static String snippet(String html) {
        String text = SearchDocumentFactory.stripHtml(html);
        return text.length() <= SNIPPET_CHARS ? text : text.substring(0, SNIPPET_CHARS).stripTrailing() + "…";
    }
}
