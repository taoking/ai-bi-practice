package org.aibi.auth;

import java.util.Optional;

import org.aibi.common.security.CurrentUser;
import org.aibi.user.api.UserDirectory;
import org.springframework.stereotype.Component;

/**
 * The session check of ADR-004 rule 7 (架构 §2.5.2 step 3-4, #22): one primary-key read per request. The
 * session is revoked when the user is gone, disabled, or its {@code session_epoch} differs from the one
 * stored at login. Disable and password reset both raise the epoch, so a session from before a disable
 * stays revoked even after the user is enabled again.
 */
@Component
class DirectorySessionUserResolver implements SessionUserResolver {

    private final UserDirectory users;

    DirectorySessionUserResolver(UserDirectory users) {
        this.users = users;
    }

    @Override
    public Optional<CurrentUser> resolve(SessionPrincipal principal) {
        return users.findAuthInfo(principal.userId())
                .filter(user -> user.enabled() && user.sessionEpoch() == principal.sessionEpoch())
                .map(user -> new CurrentUser(user.id(), user.role()));
    }
}
