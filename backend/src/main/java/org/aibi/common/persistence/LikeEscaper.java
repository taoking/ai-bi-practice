package org.aibi.common.persistence;

/**
 * Makes search text match literally in {@code LIKE / ILIKE ... ESCAPE '\'} (PRD §2.6): {@code \}, {@code %}
 * and {@code _} become {@code \\}, {@code \%} and {@code \_}.
 */
public final class LikeEscaper {

    private LikeEscaper() {
    }

    public static String escape(String text) {
        StringBuilder escaped = new StringBuilder(text.length() + 8);
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (c == '\\' || c == '%' || c == '_') {
                escaped.append('\\');
            }
            escaped.append(c);
        }
        return escaped.toString();
    }

    /** Pattern for "contains {@code text}": {@code %<escaped>%}. */
    public static String contains(String text) {
        return "%" + escape(text) + "%";
    }
}
