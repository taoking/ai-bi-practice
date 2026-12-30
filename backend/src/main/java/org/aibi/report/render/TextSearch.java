package org.aibi.report.render;

/**
 * Whether texts contain a word, always the same answer as {@link String#contains}. That one takes up to the length of
 * the text times that of the word, for long texts that nearly match everywhere; nothing limits the length of a text from
 * a database. This one (Knuth–Morris–Pratt) compares at most twice as often as the text is long.
 */
final class TextSearch {

    private final String word;
    /** At {@code i}: of the first {@code i + 1} characters, the length of the longest shorter beginning that also ends them. */
    private final int[] shorter;

    TextSearch(String word) {
        this.word = word;
        shorter = new int[word.length()];
        for (int at = 1, matched = 0; at < shorter.length; at++) {
            while (matched > 0 && word.charAt(at) != word.charAt(matched)) {
                matched = shorter[matched - 1];
            }
            if (word.charAt(at) == word.charAt(matched)) {
                matched++;
            }
            shorter[at] = matched;
        }
    }

    boolean isIn(CharSequence text) {
        int at = 0;
        int matched = 0;
        while (matched < word.length()) {
            if (text.length() - at < word.length() - matched) {
                return false;
            }
            if (text.charAt(at) == word.charAt(matched)) {
                at++;
                matched++;
            } else if (matched > 0) {
                matched = shorter[matched - 1];
            } else {
                at++;
            }
        }
        return true;
    }
}
