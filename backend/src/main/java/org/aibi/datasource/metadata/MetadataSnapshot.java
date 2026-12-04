package org.aibi.datasource.metadata;

import java.util.List;
import java.util.Objects;

import org.aibi.common.type.DataType;

/**
 * What one sync read from a datasource: tables and views in {@code (schema, name)} order, at most the configured
 * maximum, each with its columns in ordinal order.
 *
 * @param truncated there were more tables than the maximum (PRD US-16)
 */
public record MetadataSnapshot(List<Table> tables, boolean truncated) {

    public MetadataSnapshot {
        tables = List.copyOf(tables);
    }

    public int columnCount() {
        return tables.stream().mapToInt(t -> t.columns().size()).sum();
    }

    public record Table(String schema, String name, TableType type, List<Column> columns) {

        public Table {
            Objects.requireNonNull(schema, "schema");
            Objects.requireNonNull(name, "name");
            Objects.requireNonNull(type, "type");
            columns = List.copyOf(columns);
        }
    }

    /** @param dbType the declaration as the database shows it (数据模型 §3.5) */
    public record Column(String name, int ordinal, String dbType, DataType dataType, boolean tzAware,
            boolean nullable) {

        public Column {
            Objects.requireNonNull(name, "name");
            Objects.requireNonNull(dbType, "dbType");
            Objects.requireNonNull(dataType, "dataType");
        }
    }
}
