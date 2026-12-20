package org.aibi.query.exec;

import java.util.Objects;

/**
 * Maps error offsets reported by PostgreSQL ({@code ServerErrorMessage.getPosition()}) or MySQL
 * ({@code at line N}) on a wrapped subquery back to 1-based line and character position in the user's raw SQL
 * (PRD US-34, openapi {@code QueryFailedDetails}).
 */
public record SqlLocationContext(String rawSql, String trimmedSql, int subqueryStartInWrapped) {

    public SqlLocationContext {
        Objects.requireNonNull(rawSql, "rawSql");
        Objects.requireNonNull(trimmedSql, "trimmedSql");
        if (subqueryStartInWrapped < 0) {
            throw new IllegalArgumentException("subqueryStartInWrapped must not be negative");
        }
    }

    /** Builds a location context when {@code trimmedSql} appears inside {@code wrappedSql}. */
    public static SqlLocationContext forWrapped(String rawSql, String trimmedSql, String wrappedSql) {
        int idx = wrappedSql.indexOf(trimmedSql);
        if (idx < 0) {
            return null;
        }
        return new SqlLocationContext(rawSql, trimmedSql, idx);
    }

    /** 0-based start offset of {@code trimmedSql} inside {@code rawSql}. */
    int leadingOffset() {
        int idx = rawSql.indexOf(trimmedSql);
        return Math.max(0, idx);
    }

    /** Number of newlines before {@code trimmedSql} inside {@code rawSql}. */
    int leadingNewlines() {
        int offset = leadingOffset();
        int count = 0;
        for (int i = 0; i < offset; i++) {
            if (rawSql.charAt(i) == '\n') {
                count++;
            }
        }
        return count;
    }

    /**
     * Converts a 1-based PG character position in the wrapped SQL into {@code [line, position]} in {@code rawSql},
     * or {@code null} if the position does not fall inside the user's subquery.
     */
    int[] mapPgPosition(int wrappedPosition) {
        if (wrappedPosition <= 0) {
            return null;
        }
        // wrappedPosition is 1-based; subqueryStartInWrapped is 0-based.
        int offsetInTrimmed = (wrappedPosition - 1) - subqueryStartInWrapped;
        if (offsetInTrimmed < 0 || offsetInTrimmed > trimmedSql.length()) {
            return null;
        }
        int rawOffset = leadingOffset() + offsetInTrimmed;
        int line = 1;
        int limit = Math.min(rawOffset, rawSql.length());
        for (int i = 0; i < limit; i++) {
            if (rawSql.charAt(i) == '\n') {
                line++;
            }
        }
        return new int[]{line, rawOffset + 1};
    }

    /**
     * Converts a 1-based line number from MySQL on the wrapped SQL into a 1-based line number in {@code rawSql}.
     * The outer wrapper prefix ({@code SELECT * FROM (}) contains no newlines, so line 1 of the wrapped SQL aligns
     * with line 1 of {@code trimmedSql}.
     */
    Integer mapMysqlLine(int wrappedLine) {
        if (wrappedLine < 1) {
            return null;
        }
        return leadingNewlines() + wrappedLine;
    }

    /** Leaves raw and trimmed SQL text out: neither may reach logs or exception messages (CR-004 §4.3). */
    @Override
    public String toString() {
        return "SqlLocationContext[rawSqlLength=" + rawSql.length()
                + ", trimmedSqlLength=" + trimmedSql.length()
                + ", subqueryStartInWrapped=" + subqueryStartInWrapped + "]";
    }
}
