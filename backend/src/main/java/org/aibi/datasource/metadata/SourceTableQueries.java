package org.aibi.datasource.metadata;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalLong;

import org.aibi.common.persistence.LikeEscaper;
import org.aibi.common.type.DataType;
import org.aibi.datasource.api.SourceMetadata;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/**
 * Statements on {@code datasource_sync}, {@code source_table} and {@code source_column} (数据模型 §3.3-§3.5). Every
 * value is a bound parameter (PRD §2.10). The claim and the two write-backs are the statements of 数据模型 §3.3;
 * {@link #replace} must run inside a transaction.
 */
@Repository
class SourceTableQueries {

    /** 架构 §2.7.4: rows per JDBC batch. */
    static final int BATCH_SIZE = 1000;

    private final JdbcClient jdbc;
    private final JdbcTemplate template;

    SourceTableQueries(JdbcClient jdbc, JdbcTemplate template) {
        this.jdbc = jdbc;
        this.template = template;
    }

    /** One {@code datasource_sync} row; the counts are those of the last successful round. */
    record SyncRow(long datasourceId, long runId, String status, Instant startedAt, Instant finishedAt,
            Instant lastSucceededAt, Integer tableCount, Integer columnCount, boolean truncated, String errorMessage) {
    }

    /**
     * Claims a sync round (数据模型 §3.3): succeeds when there is no row, the last round is over, or the running one
     * started more than {@code staleSeconds} ago. Atomic: two claims at once give one round.
     *
     * @return the new round's {@code run_id}; empty when another round is running
     * @throws org.springframework.dao.DataIntegrityViolationException when the datasource does not exist (foreign
     *         key)
     */
    OptionalLong claim(long datasourceId, Instant now, long staleSeconds) {
        Optional<Long> runId = jdbc.sql("""
                INSERT INTO datasource_sync AS s (datasource_id, run_id, status, started_at, finished_at, truncated,
                                                  error_message)
                VALUES (:id, 1, 'RUNNING', :now, NULL, false, NULL)
                ON CONFLICT (datasource_id) DO UPDATE
                   SET run_id = s.run_id + 1, status = 'RUNNING', started_at = :now, finished_at = NULL,
                       error_message = NULL
                 WHERE s.status <> 'RUNNING' OR s.started_at < :now - make_interval(secs => :staleSeconds)
                RETURNING s.run_id""")
                .param("id", datasourceId)
                .param("now", timestamp(now))
                .param("staleSeconds", (double) staleSeconds)
                .query(Long.class)
                .optional();
        return runId.map(OptionalLong::of).orElseGet(OptionalLong::empty);
    }

    /**
     * Success write-back (数据模型 §3.3): locks the round's row, replaces the tables and columns and marks the round
     * {@code SUCCEEDED}. Call inside a transaction.
     *
     * @return false when the round was taken over or is over; then nothing was written and the caller must roll back
     *         (nothing to undo, the lock is released with the transaction)
     */
    boolean replace(long datasourceId, long runId, MetadataSnapshot snapshot, Instant now) {
        boolean ours = jdbc.sql("""
                SELECT 1 FROM datasource_sync
                 WHERE datasource_id = ? AND run_id = ? AND status = 'RUNNING'
                   FOR UPDATE""")
                .params(datasourceId, runId)
                .query(Integer.class)
                .optional()
                .isPresent();
        if (!ours) {
            return false;
        }
        jdbc.sql("DELETE FROM source_table WHERE datasource_id = ?").param(datasourceId).update();
        insertTables(datasourceId, snapshot.tables());
        insertColumns(datasourceId, snapshot.tables());
        jdbc.sql("""
                UPDATE datasource_sync
                   SET status = 'SUCCEEDED', finished_at = :now, last_succeeded_at = :now, table_count = :tables,
                       column_count = :columns, truncated = :truncated, error_message = NULL
                 WHERE datasource_id = :id AND run_id = :runId""")
                .param("now", timestamp(now))
                .param("tables", snapshot.tables().size())
                .param("columns", snapshot.columnCount())
                .param("truncated", snapshot.truncated())
                .param("id", datasourceId)
                .param("runId", runId)
                .update();
        return true;
    }

    /**
     * Failure write-back (数据模型 §3.3): one statement, only for the round's own {@code RUNNING} row. The tables of the
     * last success and its counts stay.
     *
     * @return false when the round was taken over (nothing written)
     */
    boolean fail(long datasourceId, long runId, String message, Instant now) {
        return jdbc.sql("""
                UPDATE datasource_sync
                   SET status = 'FAILED', finished_at = :now, error_message = :message
                 WHERE datasource_id = :id AND run_id = :runId AND status = 'RUNNING'""")
                .param("now", timestamp(now))
                .param("message", message)
                .param("id", datasourceId)
                .param("runId", runId)
                .update() == 1;
    }

    Optional<SyncRow> findSync(long datasourceId) {
        return jdbc.sql("SELECT * FROM datasource_sync WHERE datasource_id = ?")
                .param(datasourceId)
                .query(SourceTableQueries::syncRow)
                .optional();
    }

    /** Rows of the given datasources; datasources never synced are missing from the map. */
    Map<Long, SyncRow> findSyncs(Collection<Long> datasourceIds) {
        Map<Long, SyncRow> rows = new HashMap<>();
        if (datasourceIds.isEmpty()) {
            return rows;
        }
        jdbc.sql("SELECT * FROM datasource_sync WHERE datasource_id IN (:ids)")
                .param("ids", datasourceIds)
                .query(SourceTableQueries::syncRow)
                .list()
                .forEach(row -> rows.put(row.datasourceId(), row));
        return rows;
    }

    /**
     * Tables of the last successful sync in code point order of schema and name (openapi {@code listSourceTables}).
     *
     * @param q      "contains" on the table name, ignoring case, {@code %} {@code _} {@code \} literal; null = all
     * @param schema exact schema name; null = all
     */
    List<SourceTables.Table> listTables(long datasourceId, String q, String schema) {
        StringBuilder sql = new StringBuilder(
                "SELECT schema_name, table_name, table_type FROM source_table WHERE datasource_id = :id");
        Map<String, Object> params = new HashMap<>();
        params.put("id", datasourceId);
        if (q != null) {
            // lower(table_name) is what ix_source_table_name_lower indexes (数据模型 §3.4).
            sql.append(" AND lower(table_name) LIKE lower(:q) ESCAPE '\\'");
            params.put("q", LikeEscaper.contains(q));
        }
        if (schema != null) {
            sql.append(" AND schema_name = :schema");
            params.put("schema", schema);
        }
        sql.append(" ORDER BY schema_name COLLATE \"C\", table_name COLLATE \"C\"");
        return jdbc.sql(sql.toString())
                .params(params)
                .query((rs, n) -> new SourceTables.Table(rs.getString("schema_name"), rs.getString("table_name"),
                        TableType.valueOf(rs.getString("table_type"))))
                .list();
    }

    record ColumnLookup(boolean tableFound, List<SourceTables.Column> columns) {
    }

    /** One snapshot even during metadata replacement. No rows means the datasource itself is absent. */
    Optional<ColumnLookup> lookupColumns(long datasourceId, String schema, String table) {
        return jdbc.sql("""
                SELECT t.id AS table_id, c.column_name, c.ordinal_position, c.db_type, c.data_type, c.nullable
                  FROM datasource d
                  LEFT JOIN source_table t ON t.datasource_id = d.id AND t.schema_name = ? AND t.table_name = ?
                  LEFT JOIN source_column c ON c.table_id = t.id
                 WHERE d.id = ?
                 ORDER BY c.ordinal_position""")
                .params(schema, table, datasourceId)
                .query(rs -> {
                    if (!rs.next()) {
                        return Optional.<ColumnLookup>empty();
                    }
                    boolean found = rs.getObject("table_id") != null;
                    List<SourceTables.Column> columns = new ArrayList<>();
                    do {
                        String name = rs.getString("column_name");
                        if (name != null) {
                            columns.add(new SourceTables.Column(name, rs.getInt("ordinal_position"),
                                    rs.getString("db_type"), DataType.valueOf(rs.getString("data_type")),
                                    rs.getBoolean("nullable")));
                        }
                    } while (rs.next());
                    return Optional.of(new ColumnLookup(found, columns));
                });
    }

    /**
     * A table as the query module sees it ({@code SourceMetadata}): the stored schema and table name and the columns
     * in ordinal order. Schema and name match exactly.
     *
     * <p>One statement (PR #161 review): a sync committing {@link #replace} between a table read and a column read
     * would give the old table ID, no columns, and an empty preview instead of the new table.
     */
    Optional<SourceMetadata.Table> findQueryTable(long datasourceId, String schema, String table) {
        record Row(String schema, String name, SourceMetadata.Column column) {
        }
        List<Row> rows = jdbc.sql("""
                SELECT t.schema_name, t.table_name, c.column_name, c.ordinal_position, c.db_type, c.data_type, c.tz_aware
                  FROM source_table t
                  LEFT JOIN source_column c ON c.table_id = t.id
                 WHERE t.datasource_id = ? AND t.schema_name = ? AND t.table_name = ?
                 ORDER BY c.ordinal_position""")
                .params(datasourceId, schema, table)
                .query((rs, n) -> {
                    String column = rs.getString("column_name");
                    // LEFT JOIN: a table without columns is one row with a NULL column
                    return new Row(rs.getString("schema_name"), rs.getString("table_name"), column == null ? null
                            : new SourceMetadata.Column(column, rs.getInt("ordinal_position"), rs.getString("db_type"),
                                    DataType.valueOf(rs.getString("data_type")), rs.getBoolean("tz_aware")));
                })
                .list();
        if (rows.isEmpty()) {
            return Optional.empty();
        }
        List<SourceMetadata.Column> columns = rows.stream().map(Row::column).filter(c -> c != null).toList();
        return Optional.of(new SourceMetadata.Table(rows.getFirst().schema(), rows.getFirst().name(), columns));
    }

    private void insertTables(long datasourceId, List<MetadataSnapshot.Table> tables) {
        template.batchUpdate("""
                INSERT INTO source_table (datasource_id, schema_name, table_name, table_type) VALUES (?, ?, ?, ?)""",
                tables, BATCH_SIZE, (ps, table) -> {
                    ps.setLong(1, datasourceId);
                    ps.setString(2, table.schema());
                    ps.setString(3, table.name());
                    ps.setString(4, table.type().name());
                });
    }

    private void insertColumns(long datasourceId, List<MetadataSnapshot.Table> tables) {
        Map<String, Map<String, Long>> ids = new HashMap<>();
        jdbc.sql("SELECT id, schema_name, table_name FROM source_table WHERE datasource_id = ?")
                .param(datasourceId)
                .query((ResultSet rs) -> {
                    ids.computeIfAbsent(rs.getString("schema_name"), s -> new HashMap<>())
                            .put(rs.getString("table_name"), rs.getLong("id"));
                });
        List<Object[]> rows = new ArrayList<>();
        for (MetadataSnapshot.Table table : tables) {
            long tableId = ids.get(table.schema()).get(table.name());
            for (MetadataSnapshot.Column column : table.columns()) {
                rows.add(new Object[] {tableId, column});
            }
        }
        template.batchUpdate("""
                INSERT INTO source_column (table_id, column_name, ordinal_position, db_type, data_type, tz_aware,
                                           nullable)
                VALUES (?, ?, ?, ?, ?, ?, ?)""", rows, BATCH_SIZE, (ps, row) -> {
                    MetadataSnapshot.Column column = (MetadataSnapshot.Column) row[1];
                    ps.setLong(1, (Long) row[0]);
                    ps.setString(2, column.name());
                    ps.setInt(3, column.ordinal());
                    ps.setString(4, column.dbType());
                    ps.setString(5, column.dataType().name());
                    ps.setBoolean(6, column.tzAware());
                    ps.setBoolean(7, column.nullable());
                });
    }

    private static SyncRow syncRow(ResultSet rs, int rowNum) throws SQLException {
        return new SyncRow(rs.getLong("datasource_id"), rs.getLong("run_id"), rs.getString("status"),
                instant(rs, "started_at"), instant(rs, "finished_at"), instant(rs, "last_succeeded_at"),
                integer(rs, "table_count"), integer(rs, "column_count"), rs.getBoolean("truncated"),
                rs.getString("error_message"));
    }

    private static OffsetDateTime timestamp(Instant instant) {
        return instant.atOffset(ZoneOffset.UTC);
    }

    private static Instant instant(ResultSet rs, String column) throws SQLException {
        OffsetDateTime value = rs.getObject(column, OffsetDateTime.class);
        return value == null ? null : value.toInstant();
    }

    private static Integer integer(ResultSet rs, String column) throws SQLException {
        int value = rs.getInt(column);
        return rs.wasNull() ? null : value;
    }
}
