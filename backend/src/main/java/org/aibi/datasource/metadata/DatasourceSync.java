package org.aibi.datasource.metadata;

import java.time.Instant;

import com.fasterxml.jackson.annotation.JsonInclude;

/**
 * openapi {@code DatasourceSync} (PRD US-16): the sync state as the datasource detail, the list and the sync endpoint
 * show it. The optional fields are left out of the JSON when {@code null}, as the contract does not type them
 * nullable. {@code tableCount}, {@code columnCount}, {@code lastSucceededAt} and {@code truncated} are those of the
 * last successful sync, also while a new one runs or after it failed.
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record DatasourceSync(
        SyncStatus status,
        Instant startedAt,
        Instant finishedAt,
        Instant lastSucceededAt,
        Integer tableCount,
        Integer columnCount,
        boolean truncated,
        String errorMessage) {

    /** No {@code datasource_sync} row: never synced. */
    public static final DatasourceSync NEVER = new DatasourceSync(SyncStatus.NEVER, null, null, null, null, null, false,
            null);
}
