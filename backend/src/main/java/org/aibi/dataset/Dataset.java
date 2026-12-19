package org.aibi.dataset;

import java.time.Instant;

import org.aibi.common.security.OwnedResource;
import org.aibi.query.spi.DatasetKind;
import org.springframework.data.annotation.Id;
import org.springframework.data.annotation.Version;
import org.springframework.data.relational.core.mapping.Table;

/**
 * The dataset aggregate root, table {@code dataset} (数据模型 §3.6). Its fields are not mapped here: they live in
 * {@code dataset_field} with stable IDs and are written row by row by {@link DatasetFieldWriter} (ADR-005 rule 4).
 *
 * @param sourceSchema {@code TABLE}: the source table's schema (MySQL: the database); {@code null} for {@code SQL}
 * @param sourceTable  {@code TABLE}: the source table, recorded by name, never by {@code source_table.id}
 * @param sqlText      {@code SQL} (Sprint 4): the stored SQL; {@code null} for {@code TABLE}
 * @param ownerId      the creator, never changes (PRD US-07)
 * @param version      {@code null} for a new dataset; Spring Data JDBC inserts 0 (ADR-005 rule 5)
 */
@Table("dataset")
record Dataset(
        @Id Long id,
        String name,
        String description,
        DatasetKind kind,
        long datasourceId,
        String sourceSchema,
        String sourceTable,
        String sqlText,
        long ownerId,
        @Version Long version,
        Instant createdAt,
        Instant updatedAt) implements OwnedResource {

    /** A new single-table dataset (US-30). */
    static Dataset newTable(String name, String description, long datasourceId, String schema, String table,
            long ownerId, Instant now) {
        return new Dataset(null, name, description, DatasetKind.TABLE, datasourceId, schema, table, null, ownerId, null,
                now, now);
    }

    /** A new SQL dataset (US-33); {@code sqlText} is the normalized SQL from {@code SqlGuard}. */
    static Dataset newSql(String name, String description, long datasourceId, String sqlText, long ownerId,
            Instant now) {
        return new Dataset(null, name, description, DatasetKind.SQL, datasourceId, null, null, sqlText, ownerId, null,
                now, now);
    }

    /** Name and description replaced (PUT), with the request's version (ADR-005 rule 5). */
    Dataset withSettings(String newName, String newDescription, long requestVersion, Instant now) {
        return new Dataset(id, newName, newDescription, kind, datasourceId, sourceSchema, sourceTable, sqlText, ownerId,
                requestVersion, createdAt, now);
    }

    /** SQL text replaced ({@code PUT /api/datasets/{id}/sql}), with the request's version (ADR-005 rule 5). */
    Dataset withSql(String newSqlText, long requestVersion, Instant now) {
        return new Dataset(id, name, description, kind, datasourceId, sourceSchema, sourceTable, newSqlText, ownerId,
                requestVersion, createdAt, now);
    }

    @Override
    public String toString() {
        // Keeps stored SQL text out of logs and exception messages (CR-004).
        return "Dataset[id=" + id + ", name=" + name + ", description=" + description + ", kind=" + kind
                + ", datasourceId=" + datasourceId + ", sourceSchema=" + sourceSchema + ", sourceTable=" + sourceTable
                + ", sqlLength=" + (sqlText == null ? "null" : sqlText.length())
                + ", ownerId=" + ownerId + ", version=" + version + ", createdAt=" + createdAt
                + ", updatedAt=" + updatedAt + "]";
    }
}
