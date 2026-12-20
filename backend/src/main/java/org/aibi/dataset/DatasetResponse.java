package org.aibi.dataset;

import java.time.Instant;
import java.util.List;

import org.aibi.common.security.Role;
import org.aibi.common.type.DataType;
import org.aibi.datasource.api.DatabaseKind;
import org.aibi.query.result.Aggregation;
import org.aibi.query.spi.DatasetKind;
import org.aibi.query.spi.FieldRole;

import com.fasterxml.jackson.annotation.JsonInclude;

/**
 * openapi {@code Dataset}: every field, hidden ones too, by ordinal. {@code description}, {@code source} and
 * {@code defaultAggregation} are sent as {@code null} when empty, as the contract types them {@code [..., 'null']};
 * {@code sql} is left out unless the reader is an ADMIN and the dataset is a SQL dataset (US-33).
 */
record DatasetResponse(
        long id,
        String name,
        String description,
        DatasetKind kind,
        long datasourceId,
        String datasourceName,
        DatabaseKind datasourceType,
        Source source,
        @JsonInclude(JsonInclude.Include.NON_NULL) String sql,
        List<Field> fields,
        long ownerId,
        String ownerName,
        long version,
        Instant createdAt,
        Instant updatedAt) {

    /** openapi {@code DatasetSource}. */
    record Source(String schema, String table) {

        static Source of(Dataset d) {
            return d.kind() == DatasetKind.TABLE ? new Source(d.sourceSchema(), d.sourceTable()) : null;
        }
    }

    /** openapi {@code DatasetField}. */
    record Field(long id, String columnName, int ordinal, DataType dataType, String displayName, FieldRole role,
            Aggregation defaultAggregation, boolean hidden, String description) {

        static Field of(DatasetField f) {
            return new Field(f.id(), f.columnName(), f.ordinal(), f.dataType(), f.displayName(), f.role(),
                    f.defaultAggregation(), f.hidden(), f.description());
        }
    }

    /**
     * @param datasourceName {@code ""} if unknown (cannot happen: {@code fk_dataset_datasource_id} restricts)
     * @param reader         decides whether {@code sql} is shown
     */
    static DatasetResponse from(Dataset d, List<DatasetField> fields, String datasourceName,
            DatabaseKind datasourceType, String ownerName, Role reader) {
        String sql = reader == Role.ADMIN && d.kind() == DatasetKind.SQL ? d.sqlText() : null;
        return new DatasetResponse(d.id(), d.name(), d.description(), d.kind(), d.datasourceId(),
                datasourceName == null ? "" : datasourceName, datasourceType, Source.of(d), sql,
                fields.stream().map(Field::of).toList(), d.ownerId(), ownerName == null ? "" : ownerName, d.version(),
                d.createdAt(), d.updatedAt());
    }

    @Override
    public String toString() {
        // Keeps SQL text out of logs and exception messages (CR-004); Jackson still serializes sql() for ADMIN.
        return "DatasetResponse[id=" + id + ", name=" + name + ", description=" + description + ", kind=" + kind
                + ", datasourceId=" + datasourceId + ", datasourceName=" + datasourceName
                + ", datasourceType=" + datasourceType + ", source=" + source
                + ", sqlLength=" + (sql == null ? "null" : sql.length())
                + ", fields=" + fields + ", ownerId=" + ownerId + ", ownerName=" + ownerName
                + ", version=" + version + ", createdAt=" + createdAt + ", updatedAt=" + updatedAt + "]";
    }

    /** openapi {@code DatasetSummary}: a list item, without fields. */
    record Summary(long id, String name, String description, DatasetKind kind, long datasourceId,
            String datasourceName, Source source, long fieldCount, long ownerId, String ownerName, long version,
            Instant createdAt, Instant updatedAt) {

        static Summary from(DatasetQueries.Row row, String datasourceName, String ownerName) {
            Dataset d = row.dataset();
            return new Summary(d.id(), d.name(), d.description(), d.kind(), d.datasourceId(),
                    datasourceName == null ? "" : datasourceName, Source.of(d), row.fieldCount(), d.ownerId(),
                    ownerName == null ? "" : ownerName, d.version(), d.createdAt(), d.updatedAt());
        }
    }
}
