package org.aibi.datasource.api;

import java.util.List;
import java.util.Objects;
import java.util.Optional;

import org.aibi.common.type.DataType;

/**
 * The synced table metadata for other modules (架构 §2.2, PRD US-16): what the last successful sync stored in
 * {@code source_table} / {@code source_column}. Identifiers the query module puts into SQL come from here, never
 * from the request (ADR-003 rule 2). Implemented in the datasource module.
 */
public interface SourceMetadata {

    /**
     * A synced table with its columns. Schema and table match exactly (case-sensitive).
     *
     * @return empty when the table is not in the metadata of {@code datasourceId} (never synced, not synced yet,
     *         or gone at the last sync); does not check that the datasource exists
     */
    Optional<Table> findTable(long datasourceId, String schema, String table);

    /**
     * A synced table or view.
     *
     * @param schema  PG schema; for MySQL the datasource's database
     * @param columns in ordinal order
     */
    record Table(String schema, String name, List<Column> columns) {

        public Table {
            Objects.requireNonNull(schema, "schema");
            Objects.requireNonNull(name, "name");
            columns = List.copyOf(columns);
        }
    }

    /**
     * A synced column.
     *
     * @param ordinal 1-based column position from the source database
     * @param dbType  raw type text from the source database (e.g. {@code numeric(10,2)}, {@code varchar(64)})
     * @param tzAware only for {@code DATETIME}: PG {@code timestamptz}, MySQL {@code TIMESTAMP} (数据模型 §4)
     */
    record Column(String name, int ordinal, String dbType, DataType dataType, boolean tzAware) {

        public Column {
            Objects.requireNonNull(name, "name");
            Objects.requireNonNull(dbType, "dbType");
            Objects.requireNonNull(dataType, "dataType");
        }
    }
}
