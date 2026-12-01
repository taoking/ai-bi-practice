package org.aibi.user.api;

import java.util.Objects;

import org.aibi.common.security.Role;

/** A user as the signed-in user sees it (openapi {@code CurrentUser}): no password, no internal counters. */
public record UserProfile(long id, String username, String displayName, Role role) {

    public UserProfile {
        Objects.requireNonNull(username, "username");
        Objects.requireNonNull(displayName, "displayName");
        Objects.requireNonNull(role, "role");
    }
}
