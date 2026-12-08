package com.Nhom2.booking.config;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class AllowedOriginsTest {

    @Test
    void withoutExtraOriginsOnlyTheDefaultsAreAllowed() {
        assertThat(AllowedOrigins.patterns("")).isEqualTo(AllowedOrigins.DEFAULT_PATTERNS);
        assertThat(AllowedOrigins.patterns(" , ")).isEqualTo(AllowedOrigins.DEFAULT_PATTERNS);
    }

    @Test
    void extraOriginsAreAddedAfterTheDefaults() {
        List<String> expected = new ArrayList<>(AllowedOrigins.DEFAULT_PATTERNS);
        expected.add("https://booking.example.com");
        expected.add("https://*.example.org");

        // Spaces and a trailing slash are common copy-paste leftovers; a browser's Origin header never ends with "/"
        assertThat(AllowedOrigins.patterns(" https://booking.example.com/ , https://*.example.org"))
                .containsExactlyElementsOf(expected);
    }

    @Test
    void aBareWildcardIsRefusedBecauseItWouldAllowEveryWebsite() {
        assertThatThrownBy(() -> AllowedOrigins.patterns("https://booking.example.com, *"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("cors.extra-origins");
    }
}
