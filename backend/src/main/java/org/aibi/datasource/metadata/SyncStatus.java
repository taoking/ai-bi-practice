package org.aibi.datasource.metadata;

/** openapi {@code SyncStatus} (PRD US-16). {@code NEVER} is the absence of a {@code datasource_sync} row. */
public enum SyncStatus {
    NEVER, RUNNING, SUCCEEDED, FAILED
}
