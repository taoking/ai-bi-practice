package org.aibi.query.request;

import java.util.Objects;

/**
 * Table preview (PRD US-17, openapi {@code previewSourceTable}): the first {@link RowLimits#PREVIEW} rows of a synced
 * table, every column, in database order. {@code schema} and {@code table} only select the table in the synced
 * metadata; the identifiers that reach SQL are the metadata's own.
 */
public record TablePreviewQuery(long datasourceId, String schema, String table) implements QueryRequest {

    public TablePreviewQuery {
        Objects.requireNonNull(schema, "schema");
        Objects.requireNonNull(table, "table");
    }

    @Override
    public QueryEntry entry() {
        return QueryEntry.TABLE_PREVIEW;
    }
}
