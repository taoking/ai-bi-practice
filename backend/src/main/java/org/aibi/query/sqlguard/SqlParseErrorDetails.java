package org.aibi.query.sqlguard;

import com.fasterxml.jackson.annotation.JsonInclude;

/**
 * Details payload for 422 {@code SQL_PARSE_ERROR} (openapi.yaml {@code SqlParseErrorDetails}).
 *
 * @param line   1-based line number, or {@code null} if unavailable
 * @param column 1-based column number, or {@code null} if unavailable
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record SqlParseErrorDetails(Integer line, Integer column) {

    public SqlParseErrorDetails {
        if (line != null && line < 1) {
            throw new IllegalArgumentException("line must be >= 1");
        }
        if (column != null && column < 1) {
            throw new IllegalArgumentException("column must be >= 1");
        }
    }
}
