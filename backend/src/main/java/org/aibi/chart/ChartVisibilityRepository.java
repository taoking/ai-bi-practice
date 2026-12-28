package org.aibi.chart;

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
 * Reading and writing {@code chart.visibility} and {@code chart_visibility_user} (数据模型 §3.16). Whether one user is
 * on a list, and how many are, is asked in {@link ChartQueries}. Every value is a bound parameter.
 */
@Repository
class ChartVisibilityRepository {

    private final JdbcClient jdbc;

    ChartVisibilityRepository(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    /** One {@code chart_visibility_user} row. */
    record Member(long userId, long grantedById, String grantedByName, Instant grantedAt) {
    }

    /**
     * @param datasetId the dataset the chart uses in this version
     * @param members   by user ID, also while the list does not count
     */
    record StoredVisibility(String name, long datasetId, ResourceVisibility visibility, long ownerId, long version,
            SortedMap<Long, Member> members) implements OwnedResource {
    }

    /** One statement, so that the dataset and the list belong to the version. Empty when the chart does not exist. */
    Optional<StoredVisibility> find(long chartId) {
        return jdbc.sql("""
                SELECT c.name, c.dataset_id, c.visibility, c.owner_id, c.version, v.user_id, v.granted_by_id,
                       v.granted_by_name, v.granted_at
                  FROM chart c
                  LEFT JOIN chart_visibility_user v ON v.chart_id = c.id
                 WHERE c.id = ?""")
                .param(chartId)
                .query(rs -> {
                    if (!rs.next()) {
                        return Optional.<StoredVisibility>empty();
                    }
                    StoredVisibility stored = new StoredVisibility(rs.getString("name"), rs.getLong("dataset_id"),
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

    /** Returns the affected rows: 0 when the version moved on or the chart is gone. */
    int updateVisibility(long chartId, long version, ResourceVisibility visibility, Instant now) {
        return jdbc.sql("""
                UPDATE chart SET visibility = :visibility, version = version + 1, updated_at = :now
                 WHERE id = :id AND version = :version""")
                .param("visibility", visibility.name())
                .param("now", timestamp(now))
                .param("id", chartId)
                .param("version", version)
                .update();
    }

    void deleteMembers(long chartId, Collection<Long> userIds) {
        if (userIds.isEmpty()) {
            return;
        }
        jdbc.sql("DELETE FROM chart_visibility_user WHERE chart_id = :chartId AND user_id = ANY (:userIds)")
                .param("chartId", chartId)
                .param("userIds", userIds.toArray(Long[]::new))
                .update();
    }

    /** Puts {@code userIds} on the list, all by the same user at the same time. */
    void insertMembers(long chartId, Collection<Long> userIds, long grantedById, String grantedByName, Instant now) {
        if (userIds.isEmpty()) {
            return;
        }
        jdbc.sql("""
                INSERT INTO chart_visibility_user (chart_id, user_id, granted_by_id, granted_by_name, granted_at)
                SELECT :chartId, user_id, :grantedById, :grantedByName, :now
                  FROM unnest(CAST(:userIds AS bigint[])) AS user_id""")
                .param("chartId", chartId)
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
