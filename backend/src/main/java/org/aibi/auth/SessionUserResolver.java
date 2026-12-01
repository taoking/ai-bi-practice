package org.aibi.auth;

import java.util.Optional;

import org.aibi.common.security.CurrentUser;

/**
 * Decides whether a session is still valid and with which role (ADR-004 rule 7, 架构 §2.5.2 steps 3-5).
 * Called by {@link UserReloadFilter} once per request.
 *
 * <p>Implemented by {@link DirectorySessionUserResolver}: one primary-key read through
 * {@code UserDirectory.findAuthInfo}, empty when the user is gone, disabled, or its {@code session_epoch}
 * differs from {@link SessionPrincipal#sessionEpoch()}; otherwise the user with the role from the database.
 */
public interface SessionUserResolver {

    /** The user for this session, or empty when the session must be revoked. */
    Optional<CurrentUser> resolve(SessionPrincipal principal);
}
