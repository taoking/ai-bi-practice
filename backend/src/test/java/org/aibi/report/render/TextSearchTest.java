package org.aibi.report.render;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.ArrayList;
import java.util.List;
import java.util.Random;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

/** {@link TextSearch} against {@link String#contains}, and how often it compares. */
class TextSearchTest {

    private static void assertSameAsContains(String text, String word) {
        assertThat(new TextSearch(word).isIn(text)).as("'%s' in '%s'", word, text).isEqualTo(text.contains(word));
    }

    /** All texts of a and b with up to {@code length} characters. */
    private static List<String> texts(int length) {
        List<String> result = new ArrayList<>(List.of(""));
        for (int i = 0; result.get(i).length() < length; i++) {
            result.add(result.get(i) + "a");
            result.add(result.get(i) + "b");
        }
        return result;
    }

    /** Also the empty word, words longer than the text and the text itself. */
    @Test
    void everyShortWordInEveryShortText() {
        List<String> texts = texts(9);
        List<String> words = texts(6);
        assertThat(texts).hasSize(1023);
        assertThat(words).hasSize(127);

        for (String word : words) {
            for (String text : texts) {
                assertSameAsContains(text, word);
            }
        }
    }

    /** Few different characters, some of them halves of pairs; half of the words are cut from the text, some then changed. */
    @Test
    void randomTexts() {
        Random random = new Random(670);
        int found = 0;
        for (int i = 0; i < 50_000; i++) {
            String alphabet = List.of("ab", "abc", "aA", "缺货 ", "a\uD83D\uDE00\uDE01").get(i % 5);
            String text = random(random, alphabet, random.nextInt(200));
            String word = random(random, alphabet, random.nextInt(12));
            if (i % 2 == 0) {
                int from = random.nextInt(text.length() + 1);
                word = text.substring(from, from + random.nextInt(text.length() - from + 1))
                        + (random.nextInt(3) == 0 ? random(random, alphabet, 1) : "");
            }
            assertSameAsContains(text, word);
            found += text.contains(word) ? 1 : 0;
        }
        assertThat(found).isBetween(10_000, 40_000);
    }

    private static String random(Random random, String alphabet, int length) {
        StringBuilder result = new StringBuilder(length);
        for (int i = 0; i < length; i++) {
            result.append(alphabet.charAt(random.nextInt(alphabet.length())));
        }
        return result.toString();
    }

    @ParameterizedTest
    @CsvSource(textBlock = """
            # beginnings that repeat
            aabaabaabb,       aabaaa,    false
            aabaabaaab,       aabaaab,   true
            abababac,         ababac,    true
            aaaaaaab,         aaab,      true
            abcabcabd,        abcabd,    true
            # the whole text, and one more
            缺货,             缺货,      true
            缺货,             缺货了,    false
            # upper and lower case, full width
            East,             east,      false
            Ｅast,            E,         false
            # a pair, its halves, and another pair with the same first half
            a\uD83D\uDE00b,   \uD83D\uDE00, true
            a\uD83D\uDE00b,   \uD83D\uDE01, false
            """)
    void chosenTexts(String text, String word, boolean expected) {
        assertThat(new TextSearch(word).isIn(text)).isEqualTo(expected);
        assertSameAsContains(text, word);
    }

    /** By UTF-16 units, as {@code contains}: not a sensible word, but the same answer. */
    @Test
    void halfOfAPair() {
        assertThat(new TextSearch("\uDE00").isIn("a\uD83D\uDE00b")).isTrue();
        assertThat(new TextSearch("\uD83D").isIn("a\uD83D\uDE00b")).isTrue();
        assertThat(new TextSearch("\uDE00\uD83D").isIn("\uD83D\uDE00\uD83D\uDE00")).isTrue();
        assertThat(new TextSearch("\uDE01").isIn("a\uD83D\uDE00b")).isFalse();
    }

    /** One read of the text for each comparison. {@code contains} would need up to 1000 times as many. */
    @Test
    void comparesAtMostTwiceForEachCharacterOfTheText() {
        String a = "a".repeat(100_000);
        String ab = "ab".repeat(50_000);
        for (String[] textAndWord : new String[][] {
                {a, "a".repeat(999) + "b"},
                {a, "b" + "a".repeat(999)},
                {a, "a".repeat(500) + "b" + "a".repeat(499)},
                {ab, "ab".repeat(499) + "aa"},
                {("a".repeat(999) + "c").repeat(100), "a".repeat(999) + "b"},
                {a + "b", "a".repeat(999) + "b"}}) {
            Counted text = new Counted(textAndWord[0]);

            assertThat(new TextSearch(textAndWord[1]).isIn(text)).isEqualTo(textAndWord[0].contains(textAndWord[1]));

            assertThat(text.reads).isBetween(1L, 2L * text.length());
        }
    }

    private static final class Counted implements CharSequence {

        private final String text;
        private long reads;

        Counted(String text) {
            this.text = text;
        }

        @Override
        public int length() {
            return text.length();
        }

        @Override
        public char charAt(int index) {
            reads++;
            return text.charAt(index);
        }

        @Override
        public CharSequence subSequence(int start, int end) {
            throw new UnsupportedOperationException();
        }
    }
}
