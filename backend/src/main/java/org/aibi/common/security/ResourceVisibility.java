package org.aibi.common.security;

/**
 * openapi {@code ResourceVisibility}: who may see a chart or a dashboard besides its EDITOR owner and ADMINs (PRD
 * US-98). Reports have one more value, see {@code report.ReportVisibility}.
 */
public enum ResourceVisibility {
    /** Everybody who is signed in. */
    ALL_USERS,
    /** The users on the resource's visibility list, which may be empty. */
    SPECIFIC_USERS
}
