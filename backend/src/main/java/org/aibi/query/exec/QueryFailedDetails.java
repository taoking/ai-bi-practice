package org.aibi.query.exec;

import com.fasterxml.jackson.annotation.JsonInclude;

/**
 * {@code details} of 502 {@code QUERY_FAILED} (openapi.yaml {@code QueryFailedDetails}): the database's own code
 * (PG SQLSTATE or MySQL error number), plus 1-based {@code line} and {@code position} when available during SQL
 * dataset dry-run / inference. Not returned to VIEWER; an EDITOR gets only {@code dbCode} for a SQL dataset (#355).
 */
public record QueryFailedDetails(
        @JsonInclude(JsonInclude.Include.NON_NULL) String dbCode,
        @JsonInclude(JsonInclude.Include.NON_NULL) Integer line,
        @JsonInclude(JsonInclude.Include.NON_NULL) Integer position) {

    public QueryFailedDetails(String dbCode) {
        this(dbCode, null, null);
    }
}
