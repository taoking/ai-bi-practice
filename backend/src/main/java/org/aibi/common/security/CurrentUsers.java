package org.aibi.common.security;

import java.util.Optional;

import org.aibi.common.error.ApiException;
import org.aibi.common.error.ErrorCode;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;

/** Access to the {@link CurrentUser} from code that has no controller parameter for it (架构 §2.5.3). */
public final class CurrentUsers {

    private CurrentUsers() {
    }

    /** The current user, or empty for anonymous requests (public endpoints). */
    public static Optional<CurrentUser> find() {
        Authentication authentication = SecurityContextHolder.getContext().getAuthentication();
        if (authentication != null && authentication.getPrincipal() instanceof CurrentUser user) {
            return Optional.of(user);
        }
        return Optional.empty();
    }

    /**
     * The current user; 401 {@code UNAUTHENTICATED} when there is none. Behind the URL rules this only
     * happens when a public endpoint calls code that needs a user.
     */
    public static CurrentUser require() {
        return find().orElseThrow(() -> new ApiException(ErrorCode.UNAUTHENTICATED));
    }
}
