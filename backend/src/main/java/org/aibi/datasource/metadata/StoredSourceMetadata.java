package org.aibi.datasource.metadata;

import java.util.Optional;

import org.aibi.datasource.api.SourceMetadata;
import org.springframework.stereotype.Component;

/** {@link SourceMetadata} on {@code source_table} / {@code source_column} (数据模型 §3.4, §3.5). */
@Component
class StoredSourceMetadata implements SourceMetadata {

    private final SourceTableQueries queries;

    StoredSourceMetadata(SourceTableQueries queries) {
        this.queries = queries;
    }

    @Override
    public Optional<Table> findTable(long datasourceId, String schema, String table) {
        // PostgreSQL cannot compare text containing NUL, and no synced name has one.
        if (schema.indexOf('\u0000') >= 0 || table.indexOf('\u0000') >= 0) {
            return Optional.empty();
        }
        return queries.findQueryTable(datasourceId, schema, table);
    }
}
