package org.aibi.common.security;

import java.util.Objects;

/**
 * The authenticated user of the current request, rebuilt from the database on every request
 * ({@code auth.UserReloadFilter}, ADR-004 rule 7). Controllers take it as
 * {@code @AuthenticationPrincipal CurrentUser user}; other code uses {@link CurrentUsers#require()}.
 */
public record CurrentUser(long id, Role role) {

    public CurrentUser {
        Objects.requireNonNull(role, "role");
    }
}
