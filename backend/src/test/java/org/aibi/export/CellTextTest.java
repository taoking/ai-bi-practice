package org.aibi.export;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

class CellTextTest {

    private static void append(CellText text, String stored) {
        text.append(stored.toCharArray(), 0, stored.length());
    }

    /** Of one code point, whose longest way to be stored are 14 characters: two escaped surrogates. */
    @Test
    void theLimitIsForAllElementsOfACell() {
        CellText text = new CellText(1);
        append(text, "_xD83D_");
        text.endElement();
        append(text, "_xDE00_");
        text.endElement();
        assertThat(text.isTooLong()).isFalse();

        append(text, "x");
        assertThat(text.isTooLong()).isTrue();
        text.endElement();
        assertThat(text.take()).isEqualTo("\uD83D\uDE00x");
    }

    @Test
    void collectsNothingBeyondTheLimit() {
        CellText text = new CellText(1);
        for (int i = 0; i < 100; i++) {
            append(text, "abc");
            text.endElement();
        }
        // one more than allowed, so that it is still too long
        assertThat(text.isTooLong()).isTrue();
        assertThat(text.take()).isEqualTo("abcabcabcabcabc");
    }

    @Test
    void startsOverForEachCell() {
        CellText text = new CellText(1);
        append(text, "x".repeat(100));
        text.endElement();
        text.clear();
        assertThat(text.isEmpty()).isTrue();
        assertThat(text.isTooLong()).isFalse();

        append(text, "y".repeat(14));
        text.endElement();
        assertThat(text.isTooLong()).isFalse();
        assertThat(text.take()).isEqualTo("y".repeat(14));
        assertThat(text.isEmpty()).isTrue();
    }
}
