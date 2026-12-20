package org.aibi.query.spi;

import java.util.List;
import java.util.Objects;
import java.util.Optional;

import org.aibi.common.type.DataType;
import org.aibi.query.result.Aggregation;

/**
 * Dataset definitions for the query module (架构 §2.3 "反向需要" 1): spec validation and spec → IR need each field's
 * physical column and type; the dataset preview needs the visible fields and their display names. Implemented by the
 * dataset module ({@code DatasetLookupImpl}); query depends on this interface only.
 */
public interface DatasetLookup {

    /** Empty when no dataset has this ID. */
    Optional<Dataset> find(long datasetId);

    /**
     * A dataset as stored.
     *
     * @param schema {@code TABLE} datasets: the source schema (PG schema, MySQL database); {@code null} for SQL
     * @param table  {@code TABLE} datasets: the source table; {@code null} for SQL
     * @param sql    SQL datasets (Sprint 4): the stored text, validated again on every query (ADR-006 §4 rule 9);
     *               {@code null} for TABLE
     * @param fields every field, hidden ones too, by {@code ordinal}
     */
    record Dataset(long id, long datasourceId, DatasetKind kind, String schema, String table, String sql,
            List<Field> fields) {

        public Dataset {
            Objects.requireNonNull(kind, "kind");
            fields = List.copyOf(fields);
        }

        /** The field with this ID, if it belongs to the dataset. */
        public Optional<Field> field(long fieldId) {
            return fields.stream().filter(f -> f.id() == fieldId).findFirst();
        }

        /** Leaves stored SQL text out: it must not reach logs or exception messages (CR-004 §4.3). */
        @Override
        public String toString() {
            return "Dataset[id=" + id + ", datasourceId=" + datasourceId + ", kind=" + kind
                    + ", schema=" + schema + ", table=" + table
                    + ", sqlLength=" + (sql == null ? "null" : sql.length())
                    + ", fields=" + fields + "]";
        }
    }

    /**
     * A dataset field.
     *
     * @param id                 the {@code fieldId} of chart specs
     * @param columnName         the physical column, from metadata; never from a request (ADR-003 rule 2)
     * @param tzAware            only for {@code DATETIME}: PG {@code timestamptz}, MySQL {@code TIMESTAMP}
     * @param defaultAggregation {@code null} for dimensions
     */
    record Field(long id, String columnName, int ordinal, DataType dataType, boolean tzAware, String displayName,
            FieldRole role, Aggregation defaultAggregation, boolean hidden) {

        public Field {
            Objects.requireNonNull(columnName, "columnName");
            Objects.requireNonNull(dataType, "dataType");
            Objects.requireNonNull(displayName, "displayName");
            Objects.requireNonNull(role, "role");
        }
    }
}
