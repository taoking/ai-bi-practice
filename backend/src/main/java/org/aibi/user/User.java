package org.aibi.user;

import java.time.Instant;
import java.util.regex.Pattern;

import org.aibi.common.security.Role;
import org.springframework.data.annotation.Id;
import org.springframework.data.annotation.Version;
import org.springframework.data.relational.core.mapping.Table;

/**
 * The user aggregate, table {@code app_user} (数据模型 §3.1). Spring Data JDBC maps the components to the
 * snake_case columns.
 *
 * @param passwordHash      {@code DelegatingPasswordEncoder} output with the {@code {bcrypt}} prefix (US-08);
 *                          never leaves the user module
 * @param passwordChangedAt record only, not used to decide whether a session is valid
 * @param sessionEpoch      session revocation counter: +1 on disable and password reset (ADR-004 rule 7)
 * @param version           {@code null} for a new user; Spring Data JDBC inserts 0 (ADR-005 rule 5)
 */
@Table("app_user")
record User(
        @Id Long id,
        String username,
        String displayName,
        Role role,
        boolean enabled,
        String passwordHash,
        Instant passwordChangedAt,
        long sessionEpoch,
        @Version Long version,
        Instant createdAt,
        Instant updatedAt) {

    /** PRD US-05, same as {@code ck_app_user_username} and openapi {@code Username}. */
    static final Pattern USERNAME = Pattern.compile("^[A-Za-z0-9_.-]{3,32}$");

    /** A new enabled user; {@code createdAt}, {@code updatedAt} and {@code passwordChangedAt} are {@code now}. */
    static User create(String username, String displayName, Role role, String passwordHash, Instant now) {
        return new User(null, username, displayName, role, true, passwordHash, now, 0, null, now, now);
    }

    /** PUT /api/users/{id}: new display name and role; the version stays, the save raises it (ADR-005 rule 5). */
    User withProfile(String newDisplayName, Role newRole, Instant now) {
        return new User(id, username, newDisplayName, newRole, enabled, passwordHash, passwordChangedAt, sessionEpoch,
                version, createdAt, now);
    }

    @Override
    public String toString() {
        // Keeps the hash out of logs and exception messages.
        return "User[id=" + id + ", username=" + username + ", role=" + role + ", enabled=" + enabled
                + ", sessionEpoch=" + sessionEpoch + ", version=" + version + "]";
    }
}
