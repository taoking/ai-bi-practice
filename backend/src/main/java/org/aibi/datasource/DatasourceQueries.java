package org.aibi.datasource;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import org.aibi.common.persistence.Paging;
import org.aibi.common.web.PageQuery;
import org.aibi.common.web.PageResult;
import org.aibi.datasource.api.ConnectionIdentity;
import org.aibi.datasource.api.DatabaseKind;
import org.aibi.datasource.api.DatasourceAccessMode;
import org.aibi.datasource.api.DatasourceSummary;
import org.aibi.datasource.api.UsableDatasources;
import org.aibi.datasource.connect.StoredTarget;
import org.aibi.datasource.privilege.PrivilegeLevel;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

import tools.jackson.databind.json.JsonMapper;

/**
 * {@code datasource} statements that do not fit the aggregate repository (ADR-005 rule 8): the list, the
 * name check, the locks of a delete, the stored target of the connection lookup and the owner references. Every
 * value is a bound parameter (PRD §2.10). None of the list columns is the password ciphertext.
 */
@Repository
class DatasourceQueries {

    private static final JsonMapper JSON = JsonMapper.builder().build();

    /** Every column but {@code password_ciphertext}. */
    private static final String COLUMNS = """
            id, name, type, host, port, database_name, username, timezone, description, server_version, \
            privilege_level, privilege_findings::text AS privilege_findings, privilege_checked_at, write_risk_ack_by, \
            write_risk_ack_by_name, write_risk_ack_at, access_mode, owner_id, version, created_at, updated_at""";

    private final JdbcClient jdbc;

    DatasourceQueries(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    /**
     * PRD §2.6; {@code q} matches the name. Rows carry no ciphertext.
     *
     * @param usable     the only ones to list and to count in {@code total} (US-95)
     * @param accessMode {@code null} for both
     */
    PageResult<Datasource> list(PageQuery query, UsableDatasources usable, DatasourceAccessMode accessMode) {
        Paging paging = Paging.from("datasource", COLUMNS).search(query.q(), "name");
        switch (usable) {
            case UsableDatasources.All all -> {
                // no condition
            }
            // The array is one parameter, not the list of them.
            case UsableDatasources.Only only -> paging.where("id = ANY (?)", (Object) only.ids().toArray(Long[]::new));
        }
        if (accessMode != null) {
            paging.where("access_mode = ?", accessMode.name());
        }
        return paging.build(query).fetch(jdbc, DatasourceQueries::row);
    }

    /** Names are unique ignoring case (PRD §2.8, {@code uq_datasource_name_lower}). */
    boolean nameExists(String name, Long exceptId) {
        if (exceptId == null) {
            return jdbc.sql("SELECT EXISTS (SELECT 1 FROM datasource WHERE lower(name) = lower(?))")
                    .param(name).query(Boolean.class).single();
        }
        return jdbc.sql("SELECT EXISTS (SELECT 1 FROM datasource WHERE lower(name) = lower(?) AND id <> ?)")
                .params(name, exceptId).query(Boolean.class).single();
    }

    /** The current version, empty when the datasource is gone (for {@code OptimisticLocks}). */
    Optional<Long> findVersion(long id) {
        return jdbc.sql("SELECT version FROM datasource WHERE id = ?").param(id).query(Long.class).optional();
    }

    /**
     * Locks the datasource until the transaction ends; nothing to lock when it is gone. The sync row comes first, as
     * in the write-back of a sync, which holds it while its foreign keys need the datasource: the other way round (the
     * order of a plain cascading delete) the two would deadlock.
     */
    void lockForDelete(long id) {
        jdbc.sql("SELECT datasource_id FROM datasource_sync WHERE datasource_id = ? FOR UPDATE").param(id)
                .query(Long.class).optional();
        jdbc.sql("SELECT id FROM datasource WHERE id = ? FOR UPDATE").param(id).query(Long.class).optional();
    }

    /** Where the datasource points, password still encrypted (架构 §2.7.6). */
    Optional<StoredTarget> findTarget(long id) {
        return jdbc.sql("""
                SELECT id, type, host, port, database_name, username, password_ciphertext, timezone
                  FROM datasource WHERE id = ?""")
                .param(id)
                .query((rs, n) -> new StoredTarget(rs.getLong("id"), DatabaseKind.valueOf(rs.getString("type")),
                        new ConnectionIdentity(rs.getString("host"), rs.getInt("port"), rs.getString("database_name"),
                                rs.getString("username")),
                        rs.getString("password_ciphertext"), ZoneId.of(rs.getString("timezone"))))
                .optional();
    }

    /** Name and type by ID; one statement for all IDs. */
    Map<Long, DatasourceSummary> findSummaries(Collection<Long> ids) {
        Map<Long, DatasourceSummary> summaries = new HashMap<>();
        if (ids.isEmpty()) {
            return summaries;
        }
        jdbc.sql("SELECT id, name, type FROM datasource WHERE id IN (:ids)")
                .param("ids", ids)
                .query((rs, n) -> new DatasourceSummary(rs.getLong("id"), rs.getString("name"),
                        DatabaseKind.valueOf(rs.getString("type"))))
                .list()
                .forEach(s -> summaries.put(s.id(), s));
        return summaries;
    }

    /** IDs and names of the first {@code limit} datasources owned by a user, by ID (数据模型 §6). */
    List<OwnedRow> findOwnedBy(long ownerId, int limit) {
        return jdbc.sql("SELECT id, name FROM datasource WHERE owner_id = ? ORDER BY id LIMIT ?")
                .params(ownerId, limit)
                .query((rs, n) -> new OwnedRow(rs.getLong("id"), rs.getString("name")))
                .list();
    }

    long countOwnedBy(long ownerId) {
        return jdbc.sql("SELECT count(*) FROM datasource WHERE owner_id = ?").param(ownerId).query(Long.class).single();
    }

    record OwnedRow(long id, String name) {
    }

    private static Datasource row(ResultSet rs, int rowNum) throws SQLException {
        long ackBy = rs.getLong("write_risk_ack_by");
        Long writeRiskAckBy = rs.wasNull() ? null : ackBy;
        return new Datasource(rs.getLong("id"), rs.getString("name"), DatabaseKind.valueOf(rs.getString("type")),
                rs.getString("host"), rs.getInt("port"), rs.getString("database_name"), rs.getString("username"),
                null, rs.getString("timezone"), rs.getString("description"), rs.getString("server_version"),
                PrivilegeLevel.valueOf(rs.getString("privilege_level")),
                JSON.readValue(rs.getString("privilege_findings"), PrivilegeFindings.class),
                instant(rs, "privilege_checked_at"), writeRiskAckBy, rs.getString("write_risk_ack_by_name"),
                instant(rs, "write_risk_ack_at"), DatasourceAccessMode.valueOf(rs.getString("access_mode")),
                rs.getLong("owner_id"), rs.getLong("version"), instant(rs, "created_at"), instant(rs, "updated_at"));
    }

    private static Instant instant(ResultSet rs, String column) throws SQLException {
        OffsetDateTime value = rs.getObject(column, OffsetDateTime.class);
        return value == null ? null : value.toInstant();
    }
}
