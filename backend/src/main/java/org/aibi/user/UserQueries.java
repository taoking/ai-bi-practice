package org.aibi.user;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;

import org.aibi.common.persistence.Paging;
import org.aibi.common.security.Role;
import org.aibi.common.web.PageQuery;
import org.aibi.common.web.PageResult;
import org.aibi.user.api.LockedUser;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/**
 * {@code app_user} statements that do not fit the aggregate repository (架构 §2.2, ADR-005): the list, the
 * action updates of PRD §2.7 (no version check, {@code version + 1}) and the {@code LAST_ADMIN} check of
 * 数据模型 §3.1. Every value is a bound parameter (PRD §2.10).
 */
@Repository
class UserQueries {

    /** 数据模型 §3.1: one fixed key for every operation that can remove an enabled ADMIN. */
    static final long ADMIN_CHANGE_LOCK = 7340001L;

    private static final String COLUMNS = "id, username, display_name, role, enabled, version, created_at, updated_at";

    private final JdbcClient jdbc;

    UserQueries(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    /** PRD §2.6; {@code q} matches username or display name (架构 §2.5.5). */
    PageResult<UserResponse> list(PageQuery query) {
        return Paging.from("app_user", COLUMNS)
                .search(query.q(), "username", "display_name")
                .build(query)
                .fetch(jdbc, UserQueries::row);
    }

    /**
     * Enabled users who are not ADMINs (按人可见范围设计 §4.1). The conditions are fixed: an EDITOR must not be able to
     * list the administrators or the disabled accounts.
     */
    PageResult<SelectableUser> listSelectable(PageQuery query) {
        return Paging.from("app_user", "id, username, display_name, role")
                .where("role <> ? AND enabled", Role.ADMIN.name())
                .search(query.q(), "username", "display_name")
                .build(query)
                .fetch(jdbc, (rs, rowNum) -> new SelectableUser(rs.getLong("id"), rs.getString("username"),
                        rs.getString("display_name"), Role.valueOf(rs.getString("role"))));
    }

    boolean usernameExists(String username) {
        return jdbc.sql("SELECT EXISTS (SELECT 1 FROM app_user WHERE lower(username) = lower(?))")
                .param(username).query(Boolean.class).single();
    }

    /**
     * Display names by ID for {@code UserDirectory.findDisplayNames}: only the two columns, never
     * {@code password_hash} (PR #80 review). IDs without a user are missing from the map.
     */
    Map<Long, String> displayNames(Collection<Long> ids) {
        Map<Long, String> names = new HashMap<>();
        jdbc.sql("SELECT id, display_name FROM app_user WHERE id IN (:ids)")
                .param("ids", ids.stream().distinct().toList())
                .query(rs -> {
                    names.put(rs.getLong("id"), rs.getString("display_name"));
                });
        return names;
    }

    /**
     * 数据模型 §3.14 (saving grants): locks in ID order with a single statement, so callers cannot deadlock each other or
     * a delete. {@code FOR KEY SHARE} is the lock of a foreign key check: it holds up a delete, not a role change.
     */
    Map<Long, LockedUser> lockForGrant(Collection<Long> ids) {
        Map<Long, LockedUser> locked = new LinkedHashMap<>();
        jdbc.sql("""
                SELECT id, username, display_name, role, enabled FROM app_user
                 WHERE id = ANY (:ids) ORDER BY id FOR KEY SHARE""")
                .param("ids", ids.toArray(Long[]::new))
                .query(rs -> {
                    long id = rs.getLong("id");
                    locked.put(id, new LockedUser(id, rs.getString("username"), rs.getString("display_name"),
                            Role.valueOf(rs.getString("role")), rs.getBoolean("enabled")));
                });
        return locked;
    }

    /** The current version, empty when the user is gone (for {@code OptimisticLocks}). */
    Optional<Long> findVersion(long id) {
        return jdbc.sql("SELECT version FROM app_user WHERE id = ?").param(id).query(Long.class).optional();
    }

    /**
     * Serializes the operations that may leave no enabled ADMIN (role change, disable, delete) until the end of
     * the transaction, so two administrators cannot demote each other at the same time (数据模型 §3.1).
     */
    void lockAdminChanges() {
        jdbc.sql("SELECT pg_advisory_xact_lock(?)").param(ADMIN_CHANGE_LOCK).query((rs, n) -> 1).single();
    }

    /** Enabled ADMINs other than {@code id}; call after {@link #lockAdminChanges()}. */
    long countEnabledAdminsExcept(long id) {
        return jdbc.sql("SELECT count(*) FROM app_user WHERE role = ? AND enabled AND id <> ?")
                .params(Role.ADMIN.name(), id).query(Long.class).single();
    }

    /**
     * Disable (数据模型 §3.1): {@code session_epoch + 1} revokes every earlier session, also after a later
     * enable. Already disabled users are counted up the same way. Returns the affected rows.
     */
    int disable(long id, Instant now) {
        return jdbc.sql("""
                UPDATE app_user SET enabled = false, session_epoch = session_epoch + 1, version = version + 1,
                       updated_at = ?
                 WHERE id = ?""").params(timestamp(now), id).update();
    }

    /** Enable leaves {@code session_epoch} alone: sessions revoked by the disable stay revoked. */
    int enable(long id, Instant now) {
        return jdbc.sql("UPDATE app_user SET enabled = true, version = version + 1, updated_at = ? WHERE id = ?")
                .params(timestamp(now), id).update();
    }

    /** Password reset revokes every session of the user (PRD US-05, 数据模型 §3.1). */
    int resetPassword(long id, String passwordHash, Instant now) {
        return jdbc.sql("""
                UPDATE app_user SET password_hash = ?, password_changed_at = ?, session_epoch = session_epoch + 1,
                       version = version + 1, updated_at = ?
                 WHERE id = ?""").params(passwordHash, timestamp(now), timestamp(now), id).update();
    }

    private static OffsetDateTime timestamp(Instant instant) {
        return instant.atOffset(java.time.ZoneOffset.UTC);
    }

    private static UserResponse row(ResultSet rs, int rowNum) throws SQLException {
        return new UserResponse(rs.getLong("id"), rs.getString("username"), rs.getString("display_name"),
                Role.valueOf(rs.getString("role")), rs.getBoolean("enabled"), rs.getLong("version"),
                rs.getObject("created_at", OffsetDateTime.class).toInstant(),
                rs.getObject("updated_at", OffsetDateTime.class).toInstant());
    }
}
