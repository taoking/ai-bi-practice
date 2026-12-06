package org.aibi.query.sqlguard;

/**
 * Reasons a SQL statement is rejected with 422 {@code SQL_NOT_ALLOWED} (ADR-006 §4).
 *
 * <p>Values and order mirror {@code SqlNotAllowedReason} in {@code docs/03-设计/openapi.yaml}.
 */
public enum SqlNotAllowedReason {
    TOO_LONG,
    MULTIPLE_STATEMENTS,
    NOT_SELECT,
    FORBIDDEN_CLAUSE,
    UNSUPPORTED_SYNTAX,
    FORBIDDEN_NODE,
    FUNCTION_NOT_ALLOWED,
    TABLE_SCHEMA_REQUIRED,
    SYSTEM_SCHEMA_FORBIDDEN
}
