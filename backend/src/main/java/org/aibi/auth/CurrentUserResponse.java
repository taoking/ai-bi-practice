package org.aibi.auth;

import org.aibi.common.security.Role;
import org.aibi.common.time.ServerTimeZone;
import org.aibi.user.api.UserProfile;

/**
 * openapi {@code CurrentUser}: the response of login and {@code GET /api/auth/me}.
 *
 * @param serverTimeZone IANA name; the frontend works out "today" for relative report dates with it (架构 §2.8.6)
 */
record CurrentUserResponse(long id, String username, String displayName, Role role, String serverTimeZone) {

    static CurrentUserResponse of(UserProfile user, ServerTimeZone serverTimeZone) {
        return new CurrentUserResponse(user.id(), user.username(), user.displayName(), user.role(),
                serverTimeZone.zone().getId());
    }
}
