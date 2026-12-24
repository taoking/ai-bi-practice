package org.aibi.datasource.access;

import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Collection;
import java.util.HashSet;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;

import org.aibi.datasource.api.DatasourceAccessMode;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/**
 * The only statements on {@code datasource_grant} (数据模型 §3.14), with what they need of {@code datasource}. Every
 * value is a bound parameter (PRD §2.10).
 */
@Repository
class DatasourceGrantQueries {

    private final JdbcClient jdbc;

    DatasourceGrantQueries(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    /** One {@code datasource_grant} row. */
    record GrantRow(long userId, long grantedById, String grantedByName, Instant grantedAt) {
    }

    /** @param grants by user ID, ascending */
    record StoredAccess(String datasourceName, DatasourceAccessMode accessMode, long version,
            Map<Long, GrantRow> grants) {
    }

    /** Whether an EDITOR may use the datasource; false when it does not exist. */
    boolean isOpenOrGranted(long datasourceId, long userId) {
        return jdbc.sql("""
                SELECT d.access_mode = 'ALL_EDITORS'
                       OR EXISTS (SELECT 1 FROM datasource_grant g WHERE g.datasource_id = d.id AND g.user_id = :userId)
                  FROM datasource d WHERE d.id = :datasourceId""")
                .param("userId", userId)
                .param("datasourceId", datasourceId)
                .query(Boolean.class)
                .optional()
                .orElse(false);
    }

    /** The datasources an EDITOR may use. */
    Set<Long> findOpenOrGranted(long userId) {
        return new HashSet<>(jdbc.sql("""
                SELECT d.id FROM datasource d
                 WHERE d.access_mode = 'ALL_EDITORS'
                    OR EXISTS (SELECT 1 FROM datasource_grant g WHERE g.datasource_id = d.id AND g.user_id = :userId)""")
                .param("userId", userId)
                .query(Long.class)
                .list());
    }

    long countOpenToAllEditors() {
        return jdbc.sql("SELECT count(*) FROM datasource WHERE access_mode = 'ALL_EDITORS'").query(Long.class).single();
    }

    /** One statement, so that the grants belong to the version. Empty when the datasource does not exist. */
    Optional<StoredAccess> find(long datasourceId) {
        return jdbc.sql("""
                SELECT d.name, d.access_mode, d.version, g.user_id, g.granted_by_id, g.granted_by_name, g.granted_at
                  FROM datasource d
                  LEFT JOIN datasource_grant g ON g.datasource_id = d.id
                 WHERE d.id = ?""")
                .param(datasourceId)
                .query(rs -> {
                    if (!rs.next()) {
                        return Optional.<StoredAccess>empty();
                    }
                    StoredAccess access = new StoredAccess(rs.getString("name"),
                            DatasourceAccessMode.valueOf(rs.getString("access_mode")), rs.getLong("version"),
                            new TreeMap<>());
                    do {
                        long userId = rs.getLong("user_id");
                        // LEFT JOIN: a datasource without grants is one row without a user
                        if (!rs.wasNull()) {
                            access.grants().put(userId, new GrantRow(userId, rs.getLong("granted_by_id"),
                                    rs.getString("granted_by_name"),
                                    rs.getObject("granted_at", OffsetDateTime.class).toInstant()));
                        }
                    } while (rs.next());
                    return Optional.of(access);
                });
    }

    /** The current version, empty when the datasource is gone (for {@code OptimisticLocks}). */
    Optional<Long> findVersion(long datasourceId) {
        return jdbc.sql("SELECT version FROM datasource WHERE id = ?").param(datasourceId).query(Long.class).optional();
    }

    /** Returns the affected rows: 0 when the version moved on or the datasource is gone. */
    int updateMode(long datasourceId, long version, DatasourceAccessMode accessMode, Instant now) {
        return jdbc.sql("""
                UPDATE datasource SET access_mode = :accessMode, version = version + 1, updated_at = :now
                 WHERE id = :id AND version = :version""")
                .param("accessMode", accessMode.name())
                .param("now", timestamp(now))
                .param("id", datasourceId)
                .param("version", version)
                .update();
    }

    void delete(long datasourceId, Collection<Long> userIds) {
        if (userIds.isEmpty()) {
            return;
        }
        jdbc.sql("DELETE FROM datasource_grant WHERE datasource_id = :datasourceId AND user_id = ANY (:userIds)")
                .param("datasourceId", datasourceId)
                .param("userIds", userIds.toArray(Long[]::new))
                .update();
    }

    /** New grants to {@code userIds}, all given by the same user at the same time. */
    void insert(long datasourceId, Collection<Long> userIds, long grantedById, String grantedByName, Instant now) {
        if (userIds.isEmpty()) {
            return;
        }
        jdbc.sql("""
                INSERT INTO datasource_grant (datasource_id, user_id, granted_by_id, granted_by_name, granted_at)
                SELECT :datasourceId, user_id, :grantedById, :grantedByName, :now
                  FROM unnest(CAST(:userIds AS bigint[])) AS user_id""")
                .param("datasourceId", datasourceId)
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
