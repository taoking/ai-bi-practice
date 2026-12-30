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
    /** Of the element being read, as stored. */
    private final StringBuilder stored = new StringBuilder();
    private final StringBuilder text = new StringBuilder();
    /** Characters stored for all of the text. */
    private int length;

    CellText(int maxCodePoints) {
        this.maxStored = (int) Math.min(Integer.MAX_VALUE - 8L, (long) maxCodePoints * MAX_STORED_LENGTH);
    }

    /** Stops collecting one character after the text is certainly too long. */
    void append(char[] chars, int start, int count) {
        int kept = Math.min(count, maxStored + 1 - length);
        stored.append(chars, start, kept);
        length += kept;
    }

    /** Has to be called at the end of each element with text: escapes do not go beyond it. */
    void endElement() {
        text.append(decode(stored.toString()));
        stored.setLength(0);
    }

    boolean isTooLong() {
        return length > maxStored;
    }

    boolean isEmpty() {
        return length == 0;
    }

    /** The text of the elements that have ended, and starts over. */
    String take() {
        String taken = text.toString();
        clear();
        return taken;
    }

    void clear() {
        stored.setLength(0);
        text.setLength(0);
        length = 0;
    }

    private static String decode(String stored) {
        if (!stored.contains("_x")) {
            return stored;
        }
        return ESCAPE.matcher(stored).replaceAll(match -> Matcher.quoteReplacement(
                String.valueOf((char) Integer.parseInt(match.group(1), 16))));
    }
}
