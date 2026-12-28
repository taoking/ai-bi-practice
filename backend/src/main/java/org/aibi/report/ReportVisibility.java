package org.aibi.report;

/**
 * openapi {@code ReportVisibility}. {@link ReportAccess} alone decides who may see a report, never compare it elsewhere
 * for that (架构 §2.18.1).
 */
public enum ReportVisibility {
    /** Only the owner and ADMINs. */
    UNPUBLISHED,
    /** Everybody who is signed in. */
    ALL_USERS,
    /** Published for the users on the report's visibility list, which may be empty. */
    SPECIFIC_USERS
}
