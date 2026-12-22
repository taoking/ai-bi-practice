package org.aibi.audit;

import org.aibi.common.web.SortField;

/** {@code x-sort-fields} of {@code GET /api/audit-logs}. */
enum AuditSort implements SortField {
    OCCURRED_AT("occurredAt", "occurred_at");

    private final String apiName;
    private final String column;

    AuditSort(String apiName, String column) {
        this.apiName = apiName;
        this.column = column;
    }

    @Override
    public String apiName() {
        return apiName;
    }

    @Override
    public String column() {
        return column;
    }
}
