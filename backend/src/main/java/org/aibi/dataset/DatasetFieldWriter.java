package org.aibi.dataset;

import java.util.List;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/**
 * Writes {@code dataset_field} rows by primary key, in the transaction of the root's save (ADR-005 rule 4, 数据模型
 * §3.7): fields are never deleted and re-inserted, so their IDs (the {@code fieldId} of chart specs) stay. Call after
 * the root's write, so the root's row lock orders concurrent writers (数据模型 §1.1 写入规则 1).
 */
@Repository
class DatasetFieldWriter {

    /** Rows per JDBC batch. */
    static final int BATCH_SIZE = 1000;

    private final JdbcTemplate jdbc;

    DatasetFieldWriter(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** New fields of a new dataset; their {@code id} and {@code datasetId} are ignored. */
    void insert(long datasetId, List<DatasetField> fields) {
        jdbc.batchUpdate("""
                INSERT INTO dataset_field (dataset_id, column_name, ordinal, db_type, data_type, tz_aware, display_name,
                                           role, default_aggregation, hidden, description)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)""", fields, BATCH_SIZE, (ps, f) -> {
                    ps.setLong(1, datasetId);
                    ps.setString(2, f.columnName());
                    ps.setInt(3, f.ordinal());
                    ps.setString(4, f.dbType());
                    ps.setString(5, f.dataType().name());
                    ps.setBoolean(6, f.tzAware());
                    ps.setString(7, f.displayName());
                    ps.setString(8, f.role().name());
                    ps.setString(9, f.defaultAggregation() == null ? null : f.defaultAggregation().name());
                    ps.setBoolean(10, f.hidden());
                    ps.setString(11, f.description());
                });
    }

    /** The user-editable columns of existing fields (US-31); source column, types and ordinal are left alone. */
    void updateSettings(long datasetId, List<DatasetField> fields) {
        jdbc.batchUpdate("""
                UPDATE dataset_field
                   SET display_name = ?, role = ?, default_aggregation = ?, hidden = ?, description = ?
                 WHERE id = ? AND dataset_id = ?""", fields, BATCH_SIZE, (ps, f) -> {
                    ps.setString(1, f.displayName());
                    ps.setString(2, f.role().name());
                    ps.setString(3, f.defaultAggregation() == null ? null : f.defaultAggregation().name());
                    ps.setBoolean(4, f.hidden());
                    ps.setString(5, f.description());
                    ps.setLong(6, f.id());
                    ps.setLong(7, datasetId);
                });
    }

    /**
     * Updates the inferred schema columns (and role / defaultAggregation if reset due to type incompatibility) of
     * retained fields when a SQL dataset's SQL changes (数据模型 §3.7, US-33), keeping their IDs and user settings.
     */
    void updateSchema(long datasetId, List<DatasetField> fields) {
        if (fields.isEmpty()) {
            return;
        }
        jdbc.batchUpdate("""
                UPDATE dataset_field
                   SET ordinal = ?, db_type = ?, data_type = ?, tz_aware = ?, role = ?, default_aggregation = ?
                 WHERE id = ? AND dataset_id = ?""", fields, BATCH_SIZE, (ps, f) -> {
                    ps.setInt(1, f.ordinal());
                    ps.setString(2, f.dbType());
                    ps.setString(3, f.dataType().name());
                    ps.setBoolean(4, f.tzAware());
                    ps.setString(5, f.role().name());
                    ps.setString(6, f.defaultAggregation() == null ? null : f.defaultAggregation().name());
                    ps.setLong(7, f.id());
                    ps.setLong(8, datasetId);
                });
    }

    /** Deletes disappeared fields of a SQL dataset by primary key (数据模型 §3.7, US-33). */
    void deleteByIds(long datasetId, List<Long> fieldIds) {
        if (fieldIds.isEmpty()) {
            return;
        }
        jdbc.batchUpdate("DELETE FROM dataset_field WHERE id = ? AND dataset_id = ?", fieldIds, BATCH_SIZE, (ps, id) -> {
            ps.setLong(1, id);
            ps.setLong(2, datasetId);
        });
    }
}
