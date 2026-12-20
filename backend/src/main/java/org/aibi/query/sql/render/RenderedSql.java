package org.aibi.query.sql.render;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Objects;

/**
 * Generated SQL and its bind values (ADR-003). Values only ever travel in {@code params}; the text holds a
 * {@code ?} for each of them, in order.
 *
 * @param params bind values in placeholder order: {@code String}, {@code Long}, {@code BigDecimal},
 *               {@code Boolean}, {@code LocalDate}, {@code LocalDateTime}. Never logged (PRD §2.9)
 */
public record RenderedSql(String sql, List<Object> params) {

    public RenderedSql {
        Objects.requireNonNull(sql, "sql");
        List<Object> copy = new ArrayList<>(params);
        copy.forEach(p -> Objects.requireNonNull(p, "bind values must not be null"));
        params = Collections.unmodifiableList(copy);
    }

    /** Leaves SQL text and bind values out: neither may reach logs or exception messages (PRD §2.9, CR-004). */
    @Override
    public String toString() {
        return "RenderedSql[length=" + sql.length() + ", params=" + params.size() + "]";
    }

    /**
     * Number of {@code ?} placeholders in {@code sql}: question marks outside string literals ({@code '...'}) and
     * quoted identifiers ({@code "..."}, MySQL {@code `...`}), where a doubled quote stands for the quote itself.
     * A column named {@code a?b} therefore does not count. Comments and backslash escapes are not recognized:
     * generated SQL has neither, and the SQL dataset lexer rejects both, as well as any {@code ?} (ADR-006 §4).
     */
    public static int placeholderCount(String sql) {
        return countUnquoted(sql, '?');
    }

    /**
     * Number of {@code target} characters outside string literals and quoted identifiers, with the quoting rules
     * of {@link #placeholderCount}. The renderer also uses it to check that there is no {@code ;} (ADR-003 rule 9).
     */
    public static int countUnquoted(String sql, char target) {
        int count = 0;
        char quote = 0;
        for (int i = 0; i < sql.length(); i++) {
            char c = sql.charAt(i);
            if (quote != 0) {
                if (c == quote) {
                    if (i + 1 < sql.length() && sql.charAt(i + 1) == quote) {
                        i++;
                    } else {
                        quote = 0;
                    }
                }
            } else if (c == '\'' || c == '"' || c == '`') {
                quote = c;
            } else if (c == target) {
                count++;
            }
        }
        if (quote != 0) {
            throw new IllegalArgumentException("unterminated quote in generated SQL");
        }
        return count;
    }
}
