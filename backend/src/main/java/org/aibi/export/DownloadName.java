package org.aibi.export;

import java.nio.charset.StandardCharsets;

/** Turns the name of what is exported into the header that names the downloaded {@code .xlsx} (CR-008 §6.3). */
public final class DownloadName {

    private static final String EXTENSION = ".xlsx";
    /** When nothing usable is left of the name. */
    private static final String DEFAULT_NAME = "report";
    /** Besides letters and digits, what RFC 5987 lets through without encoding ({@code attr-char}). */
    private static final String ATTR_CHARS = "!#$&+-.^_`|~";

    private DownloadName() {
    }

    /**
     * {@code Content-Disposition} of the file: an ASCII {@code filename} for old clients and the real one as
     * {@code filename*} (RFC 5987). The name comes from a user, so nothing of it may end the value or the header.
     *
     * @param name without extension
     */
    public static String contentDisposition(String name) {
        String clean = cleanName(name);
        return "attachment; filename=\"" + asciiName(clean) + EXTENSION + "\"; filename*=UTF-8''"
                + encode(clean + EXTENSION);
    }

    private static String cleanName(String name) {
        StringBuilder clean = new StringBuilder(name.length());
        name.codePoints().forEach(c -> clean.appendCodePoint(isUnsafe(c) ? ' ' : c));
        String stripped = clean.toString().strip();
        return stripped.isEmpty() ? DEFAULT_NAME : stripped;
    }

    /** Control characters and separators of a header or a path. */
    private static boolean isUnsafe(int c) {
        return isControl(c) || c == '/' || c == '\\' || c == '"' || c == ';';
    }

    /** Also line and paragraph separators, and those that reverse the reading direction. */
    private static boolean isControl(int c) {
        return Character.isISOControl(c) || c == 0x2028 || c == 0x2029 || c == 0x200E || c == 0x200F
                || (c >= 0x202A && c <= 0x202E) || (c >= 0x2066 && c <= 0x2069);
    }

    /** {@code %} goes too: some browsers decode it in {@code filename}. */
    private static String asciiName(String name) {
        StringBuilder ascii = new StringBuilder(name.length());
        name.codePoints().forEach(c -> ascii.append(c >= ' ' && c <= '~' && c != '%' ? (char) c : '_'));
        return ascii.chars().anyMatch(DownloadName::isAsciiAlphanumeric) ? ascii.toString() : DEFAULT_NAME;
    }

    private static String encode(String value) {
        StringBuilder encoded = new StringBuilder(value.length() * 3);
        for (byte b : value.getBytes(StandardCharsets.UTF_8)) {
            if (isAsciiAlphanumeric(b) || (b > 0 && ATTR_CHARS.indexOf(b) >= 0)) {
                encoded.append((char) b);
            } else {
                encoded.append('%').append(String.format("%02X", b));
            }
        }
        return encoded.toString();
    }

    private static boolean isAsciiAlphanumeric(int c) {
        return (c >= '0' && c <= '9') || (c >= 'A' && c <= 'Z') || (c >= 'a' && c <= 'z');
    }
}
