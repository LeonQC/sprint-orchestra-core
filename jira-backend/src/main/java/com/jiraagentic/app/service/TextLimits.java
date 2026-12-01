package com.jiraagentic.app.service;

/**
 * Size limits for text people type, checked before anything is saved.
 *
 * <p>32,767 characters per description or comment, the same limit Jira uses. Far above anything
 * written here (the largest so far: 2,324), and it keeps every ingestion event well under Kafka's
 * 1 MB message limit, so a huge paste is refused with a clear 400 instead of failing later on its
 * way to Ask AI.
 */
public final class TextLimits {

    public static final int MAX_TEXT_CHARS = 32_767;
    // The issues.title column is VARCHAR(255).
    public static final int MAX_TITLE_CHARS = 255;

    private TextLimits() {
    }

    /** Throws IllegalArgumentException (a 400 with this message) when {@code text} is too long. */
    public static void check(String field, String text, int maxChars) {
        if (text != null && text.length() > maxChars) {
            throw new IllegalArgumentException(String.format(
                    "%s is too long: %,d characters. The limit is %,d.", field, text.length(), maxChars));
        }
    }
}
