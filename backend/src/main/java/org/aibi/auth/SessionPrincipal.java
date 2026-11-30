package org.aibi.auth;

import java.io.Serializable;
import java.time.Instant;

/**
 * What the session stores about the signed-in user (ADR-004 rule 7, 架构 §2.5.2): no role, only the ID,
 * when the user signed in and the {@code app_user.session_epoch} read at login. {@link UserReloadFilter}
 * turns it into a {@code CurrentUser} with the role from the database on every request.
 *
 * @param authenticatedAt for logs and troubleshooting only, never part of the decision
 */
public record SessionPrincipal(long userId, Instant authenticatedAt, long sessionEpoch) implements Serializable {
}
