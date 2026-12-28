package org.aibi.report;

import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Collection;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;

import org.aibi.common.security.OwnedResource;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/**
 * Reads and writes a report's visibility together with its list, {@code report_visibility_user} (数据模型 §3.16). For
 * whether one user is on it see {@link ReportQueries} and {@link ReportAccess#ON_LIST}. Every value is a bound parameter
 * (PRD §2.10).
 */
@Repository
class ReportVisibilityRepository {

    private final JdbcClient jdbc;

    ReportVisibilityRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    /** One {@code report_visibility_user} row. */
    record ListedUser(long userId, long grantedById, String grantedByName, Instant grantedAt) {
    }

    /** @param users by user ID, ascending */
    record StoredVisibility(String reportName, ReportVisibility visibility, long ownerId, long version,
            Map<Long, ListedUser> users) implements OwnedResource {
    }

    /** One statement, so that the list belongs to the version. Empty when the report does not exist. */
    Optional<StoredVisibility> find(long reportId) {
        return jdbc.sql("""
                SELECT r.name, r.visibility, r.owner_id, r.version,
                       v.user_id, v.granted_by_id, v.granted_by_name, v.granted_at
                  FROM report r
                  LEFT JOIN report_visibility_user v ON v.report_id = r.id
                 WHERE r.id = ?""")
                .param(reportId)
                .query(rs -> {
                    if (!rs.next()) {
                        return Optional.<StoredVisibility>empty();
                    }
                    StoredVisibility stored = new StoredVisibility(rs.getString("name"),
                            ReportVisibility.valueOf(rs.getString("visibility")), rs.getLong("owner_id"),
                            rs.getLong("version"), new TreeMap<>());
                    do {
                        long userId = rs.getLong("user_id");
                        // LEFT JOIN: a report with an empty list is one row without a user
                        if (!rs.wasNull()) {
                            stored.users().put(userId, new ListedUser(userId, rs.getLong("granted_by_id"),
                                    rs.getString("granted_by_name"),
                                    rs.getObject("granted_at", OffsetDateTime.class).toInstant()));
                        }
                    } while (rs.next());
                    return Optional.of(stored);
                });
    }

    /** Returns the affected rows: 0 when the version moved on or the report is gone. */
    int updateVisibility(long reportId, long version, ReportVisibility visibility, Instant now) {
        return jdbc.sql("""
                UPDATE report SET visibility = :visibility, version = version + 1, updated_at = :now
                 WHERE id = :id AND version = :version""")
                .param("visibility", visibility.name())
                .param("now", timestamp(now))
                .param("id", reportId)
                .param("version", version)
                .update();
    }

    void delete(long reportId, Collection<Long> userIds) {
        if (userIds.isEmpty()) {
            return;
        }
        jdbc.sql("DELETE FROM report_visibility_user WHERE report_id = :reportId AND user_id = ANY (:userIds)")
                .param("reportId", reportId)
                .param("userIds", userIds.toArray(Long[]::new))
                .update();
    }

    /** Adds {@code userIds}, all of them by the same user at the same time. */
    void insert(long reportId, Collection<Long> userIds, long grantedById, String grantedByName, Instant now) {
        if (userIds.isEmpty()) {
            return;
        }
        jdbc.sql("""
                INSERT INTO report_visibility_user (report_id, user_id, granted_by_id, granted_by_name, granted_at)
                SELECT :reportId, user_id, :grantedById, :grantedByName, :now
                  FROM unnest(CAST(:userIds AS bigint[])) AS user_id""")
                .param("reportId", reportId)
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
