package org.aibi.common.security;

import java.util.Objects;

import org.aibi.common.error.ApiException;
import org.aibi.common.error.ErrorCode;
import org.springframework.stereotype.Component;

/**
 * Owner check of 架构 §2.5.3: ADMIN may modify anything, EDITOR only what it owns, VIEWER nothing.
 *
 * <p>Call it in the service layer after loading the resource (404) and before the version check (409),
 * only for operations marked {@code x-owner-check: true} in openapi.yaml (PRD §2.5 order).
 */
@Component
public class OwnershipGuard {

    /** @throws ApiException 403 {@code FORBIDDEN} when {@code user} may not modify {@code resource} */
    public void requireCanModify(OwnedResource resource, CurrentUser user) {
        if (!canModify(resource, user)) {
            throw new ApiException(ErrorCode.FORBIDDEN);
        }
    }

    public boolean canModify(OwnedResource resource, CurrentUser user) {
        Objects.requireNonNull(resource, "resource");
        Objects.requireNonNull(user, "user");
        return switch (user.role()) {
            case ADMIN -> true;
            case EDITOR -> resource.ownerId() == user.id();
            case VIEWER -> false;
        };
    }
}
