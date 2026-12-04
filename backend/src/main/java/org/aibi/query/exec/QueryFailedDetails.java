package org.aibi.query.exec;

/**
 * {@code details} of 502 {@code QUERY_FAILED} (openapi.yaml {@code QueryFailedDetails}): the database's own code,
 * PG SQLSTATE or MySQL error number. Not for VIEWER. {@code line} / {@code position} come with the SQL dataset dry
 * run (Sprint 4).
 */
public record QueryFailedDetails(String dbCode) {
}
