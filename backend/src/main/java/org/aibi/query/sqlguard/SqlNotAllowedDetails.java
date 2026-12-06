package org.aibi.query.sqlguard;

import java.util.Objects;

import com.fasterxml.jackson.annotation.JsonInclude;

/**
 * Details payload for 422 {@code SQL_NOT_ALLOWED} (openapi.yaml {@code SqlNotAllowedDetails}).
 *
 * @param reason   rejection category (never {@code null})
 * @param function normalized lowercase function name, present only when {@code reason == FUNCTION_NOT_ALLOWED}
 * @param line     1-based line number when a source location is available
 * @param column   1-based column number when a source location is available
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record SqlNotAllowedDetails(
        SqlNotAllowedReason reason,
        String function,
        Integer line,
        Integer column) {

    public SqlNotAllowedDetails {
        Objects.requireNonNull(reason, "reason");
        if (line != null && line < 1) {
            throw new IllegalArgumentException("line must be >= 1");
        }
        if (column != null && column < 1) {
            throw new IllegalArgumentException("column must be >= 1");
        }
    }

    public static SqlNotAllowedDetails of(SqlNotAllowedReason reason) {
        return new SqlNotAllowedDetails(reason, null, null, null);
    }

    public static SqlNotAllowedDetails at(SqlNotAllowedReason reason, int line, int column) {
        return new SqlNotAllowedDetails(reason, null, line, column);
    }

    public static SqlNotAllowedDetails unsupportedSyntax(int line, int column) {
        return new SqlNotAllowedDetails(SqlNotAllowedReason.UNSUPPORTED_SYNTAX, null, line, column);
    }

    public static SqlNotAllowedDetails functionNotAllowed(String normalizedFunction) {
        Objects.requireNonNull(normalizedFunction, "normalizedFunction");
        return new SqlNotAllowedDetails(SqlNotAllowedReason.FUNCTION_NOT_ALLOWED, normalizedFunction, null, null);
    }
}
