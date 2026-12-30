package org.aibi.export;

import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Collects text of the file up to a limit, and turns the way it is stored into the text itself. */
final class CellText {

    /** How {@code .xlsx} writes characters that XML cannot hold, e.g. {@code _x000D_}. */
    private static final Pattern ESCAPE = Pattern.compile("_x([0-9A-Fa-f]{4})_");
    /** Most that one code point can take when stored: two surrogates, both escaped. */
    private static final int MAX_STORED_LENGTH = 2 * "_x0000_".length();

    private final int maxStored;
    private final StringBuilder stored = new StringBuilder();

    CellText(int maxCodePoints) {
        this.maxStored = (int) Math.min(Integer.MAX_VALUE - 8L, (long) maxCodePoints * MAX_STORED_LENGTH);
    }

    /** Stops collecting one character after the text is certainly too long. */
    void append(char[] chars, int start, int length) {
        stored.append(chars, start, Math.min(length, maxStored + 1 - stored.length()));
    }

    boolean isTooLong() {
        return stored.length() > maxStored;
    }

    boolean isEmpty() {
        return stored.isEmpty();
    }

    /** What was collected, and starts over. */
    String take() {
        String text = stored.toString();
        stored.setLength(0);
        return text;
    }

    static String decode(String stored) {
        if (!stored.contains("_x")) {
            return stored;
        }
        return ESCAPE.matcher(stored).replaceAll(match -> Matcher.quoteReplacement(
                String.valueOf((char) Integer.parseInt(match.group(1), 16))));
    }
}
