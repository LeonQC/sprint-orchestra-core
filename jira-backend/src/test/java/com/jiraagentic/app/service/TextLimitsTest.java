package com.jiraagentic.app.service;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class TextLimitsTest {

    @Test
    void acceptsTextUpToTheLimitAndNoText() {
        assertThatCode(() -> TextLimits.check("Comment", "x".repeat(32_767), TextLimits.MAX_TEXT_CHARS))
                .doesNotThrowAnyException();
        assertThatCode(() -> TextLimits.check("Comment", null, TextLimits.MAX_TEXT_CHARS))
                .doesNotThrowAnyException();
    }

    @Test
    void refusesLongerTextWithAMessageThatSaysTheLimit() {
        assertThatThrownBy(() -> TextLimits.check("Comment", "x".repeat(1_200_000), TextLimits.MAX_TEXT_CHARS))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("Comment is too long: 1,200,000 characters. The limit is 32,767.");
    }
}
