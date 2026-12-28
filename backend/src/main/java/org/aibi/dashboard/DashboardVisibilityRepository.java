package org.aibi.dashboard;

import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Collection;
import java.util.Optional;
import java.util.SortedMap;
import java.util.TreeMap;

import org.aibi.common.security.OwnedResource;
import org.aibi.common.security.ResourceVisibility;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/**
 * Reading and writing {@code dashboard.visibility} and {@code dashboard_visibility_user} (数据模型 §3.16). Whether one
 * user is on a list, and how many are, is asked in {@link DashboardQueries}. Every value is a bound parameter.
 */
@Repository
class DashboardVisibilityRepository {

    private final JdbcClient jdbc;

    DashboardVisibilityRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    /** One {@code dashboard_visibility_user} row. */
    record Member(long userId, long grantedById, String grantedByName, Instant grantedAt) {
    }

    /** @param members by user ID, also while the list does not count */
    record StoredVisibility(String name, ResourceVisibility visibility, long ownerId, long version,
            SortedMap<Long, Member> members) implements OwnedResource {
    }

    /** One statement, so that the list belongs to the version. Empty when the dashboard does not exist. */
    Optional<StoredVisibility> find(long dashboardId) {
        return jdbc.sql("""
                SELECT d.name, d.visibility, d.owner_id, d.version, v.user_id, v.granted_by_id, v.granted_by_name,
                       v.granted_at
                  FROM dashboard d
                  LEFT JOIN dashboard_visibility_user v ON v.dashboard_id = d.id
                 WHERE d.id = ?""")
                .param(dashboardId)
                .query(rs -> {
                    if (!rs.next()) {
                        return Optional.<StoredVisibility>empty();
                    }
                    StoredVisibility stored = new StoredVisibility(rs.getString("name"),
                            ResourceVisibility.valueOf(rs.getString("visibility")), rs.getLong("owner_id"),
                            rs.getLong("version"), new TreeMap<>());
                    do {
                        long userId = rs.getLong("user_id");
                        // LEFT JOIN: an empty list is one row without a user
                        if (!rs.wasNull()) {
                            stored.members().put(userId, new Member(userId, rs.getLong("granted_by_id"),
                                    rs.getString("granted_by_name"),
                                    rs.getObject("granted_at", OffsetDateTime.class).toInstant()));
                        }
                    } while (rs.next());
                    return Optional.of(stored);
                });
    }

    /** Returns the affected rows: 0 when the version moved on or the dashboard is gone. */
    int updateVisibility(long dashboardId, long version, ResourceVisibility visibility, Instant now) {
        return jdbc.sql("""
                UPDATE dashboard SET visibility = :visibility, version = version + 1, updated_at = :now
                 WHERE id = :id AND version = :version""")
                .param("visibility", visibility.name())
                .param("now", timestamp(now))
                .param("id", dashboardId)
                .param("version", version)
                .update();
    }

    void deleteMembers(long dashboardId, Collection<Long> userIds) {
        if (userIds.isEmpty()) {
            return;
        }
        jdbc.sql("DELETE FROM dashboard_visibility_user WHERE dashboard_id = :dashboardId AND user_id = ANY (:userIds)")
                .param("dashboardId", dashboardId)
                .param("userIds", userIds.toArray(Long[]::new))
                .update();
    }

    /** Puts {@code userIds} on the list, all by the same user at the same time. */
    void insertMembers(long dashboardId, Collection<Long> userIds, long grantedById, String grantedByName, Instant now) {
        if (userIds.isEmpty()) {
            return;
        }
        jdbc.sql("""
                INSERT INTO dashboard_visibility_user (dashboard_id, user_id, granted_by_id, granted_by_name, granted_at)
                SELECT :dashboardId, user_id, :grantedById, :grantedByName, :now
                  FROM unnest(CAST(:userIds AS bigint[])) AS user_id""")
                .param("dashboardId", dashboardId)
                .param("grantedById", grantedById)
                .param("grantedByName", grantedByName)
                .param("now", timestamp(now))
                .param("userIds", userIds.toArray(Long[]::new))
                .update();
    }

    private static OffsetDateTime timestamp(Instant instant) {
        return instant.atOffset(ZoneOffset.UTC);
    }
}
