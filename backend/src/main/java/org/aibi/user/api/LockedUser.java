package org.aibi.user.api;

import java.util.Objects;

import org.aibi.common.security.Role;

/**
 * A user locked by {@link UserDirectory#lockForGrant} (架构 §2.14.5), as stored: disabled users and every role are
 * returned, the caller decides what they mean. As of the start of the locking statement: what others changed while it
 * waited, such as the role, does not show. The username is what the audit log records.
 */
public record LockedUser(long id, String username, String displayName, Role role, boolean enabled) {

    public LockedUser {
        Objects.requireNonNull(username, "username");
        Objects.requireNonNull(displayName, "displayName");
        Objects.requireNonNull(role, "role");
    }
}
