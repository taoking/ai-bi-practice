package org.aibi.auth;

import org.aibi.common.security.Role;
import org.aibi.user.api.UserProfile;

/** openapi {@code CurrentUser}: the response of login and {@code GET /api/auth/me}. */
record CurrentUserResponse(long id, String username, String displayName, Role role) {

    static CurrentUserResponse of(UserProfile user) {
        return new CurrentUserResponse(user.id(), user.username(), user.displayName(), user.role());
    }
}
