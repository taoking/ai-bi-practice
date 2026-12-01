package org.aibi.user;

import java.time.Instant;

import org.aibi.common.security.Role;

/** openapi {@code User}: never carries the password hash or the session counter. */
record UserResponse(long id, String username, String displayName, Role role, boolean enabled, long version,
        Instant createdAt, Instant updatedAt) {

    static UserResponse from(User user) {
        return new UserResponse(user.id(), user.username(), user.displayName(), user.role(), user.enabled(),
                user.version(), user.createdAt(), user.updatedAt());
    }
}
