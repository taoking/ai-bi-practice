package org.aibi.datasource.access;

import java.time.Instant;
import java.util.List;

import org.aibi.common.security.Role;
import org.aibi.datasource.api.DatasourceAccessMode;

/**
 * openapi {@code DatasourceAccessSettings}.
 *
 * @param grants  by username ignoring case; also present for {@code ALL_EDITORS}, without effect then
 * @param version the version of the datasource itself
 */
record DatasourceAccessSettings(DatasourceAccessMode accessMode, List<Grant> grants, long version) {

    /**
     * openapi {@code DatasourceGrant}.
     *
     * @param role          the user's role now; the grant has no effect unless it is EDITOR
     * @param grantedById   may name a deleted user
     * @param grantedByName the username at that time
     */
    record Grant(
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
