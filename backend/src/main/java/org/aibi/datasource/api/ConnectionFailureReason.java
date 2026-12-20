package org.aibi.datasource.api;

/** Why a connection attempt failed (US-11), same values as {@code ConnectionFailureReason} in openapi.yaml. */
public enum ConnectionFailureReason {
    /** Host unknown or unreachable, or the port refused the connection. */
    HOST_UNREACHABLE,
    AUTH_FAILED,
    DATABASE_NOT_FOUND,
    /** Took longer than the connection test timeout. */
    TIMEOUT,
    /** Points at the metadata database; only in connection test results (ADR-006 §2 rule 4). */
    TARGET_FORBIDDEN,
    /** MySQL without time zone tables and a non-UTC time zone (Sprint 2). */
    TIMEZONE_UNSUPPORTED,
    VENDOR_MISMATCH,
    OTHER
}
