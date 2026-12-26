package org.aibi.report;

/**
 * openapi {@code ReportVisibility}. Never compare it outside {@link ReportAccess}, which alone decides who may see a
 * report: further values will come (架构 §2.15.2).
 */
public enum ReportVisibility {
    /** Only the owner and ADMINs. */
    UNPUBLISHED,
    /** Everybody who is signed in. */
    ALL_USERS
}
