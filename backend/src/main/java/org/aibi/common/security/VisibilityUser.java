package org.aibi.common.security;

import java.time.Instant;

/**
 * openapi {@code VisibilityUser}: one user on the visibility list of a chart, dashboard or report.
 *
 * @param role          the user's role now; an ADMIN sees everything anyway
 * @param grantedById   may name a deleted user
 * @param grantedByName the username at that time
 */
public record VisibilityUser(
        long userId,
        String username,
        String displayName,
        Role role,
        boolean enabled,
        long grantedById,
        String grantedByName,
        Instant grantedAt) {
}
