package org.aibi.auth;

import java.util.Optional;

import org.aibi.common.security.CurrentUser;
import org.springframework.stereotype.Component;

/**
 * Placeholder until #29 adds the user table and login: there are no valid sessions yet, so every session
 * is revoked. #29 replaces this class with the real {@link SessionUserResolver}.
 */
@Component
class RejectingSessionUserResolver implements SessionUserResolver {

    @Override
    public Optional<CurrentUser> resolve(SessionPrincipal principal) {
        return Optional.empty();
    }
}
