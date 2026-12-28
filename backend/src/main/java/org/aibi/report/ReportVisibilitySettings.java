package org.aibi.report;

import java.time.Instant;
import java.util.List;

import org.aibi.common.security.Role;

/**
 * openapi {@code ReportVisibilitySettings}.
 *
 * @param users   by username ignoring case; also present while the list does not count
 * @param version the version of the report itself
 */
record ReportVisibilitySettings(ReportVisibility visibility, List<User> users, long version) {

    /**
     * openapi {@code VisibilityUser}.
     *
     * @param role          the user's role now; an ADMIN sees the report without being on the list
     * @param grantedById   may name a deleted user
     * @param grantedByName the username at that time
     */
    record User(
            long userId,
            String username,
            String displayName,
            Role role,
            boolean enabled,
            long grantedById,
            String grantedByName,
            Instant grantedAt) {
    }
}
