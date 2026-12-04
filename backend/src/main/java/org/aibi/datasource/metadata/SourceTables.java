package org.aibi.datasource.metadata;

import java.util.List;

import org.aibi.common.type.DataType;

/** Response bodies of the table tree (openapi {@code SourceTableList}, {@code SourceTable}, {@code SourceColumn}). */
public final class SourceTables {

    private SourceTables() {
    }

    /** openapi {@code SourceTable}. */
    public record Table(String schema, String name, TableType type) {
    }

    /**
     * openapi {@code SourceTableList}: not paged.
     *
     * @param total     tables matching {@code q} (and {@code schema})
     * @param truncated whether the last successful sync was cut off at the table limit
     */
    public record TableList(List<Table> items, int total, boolean truncated) {
    }

    /** openapi {@code SourceColumn}. */
    public record Column(String name, int ordinal, String dbType, DataType dataType, boolean nullable) {
    }
}
