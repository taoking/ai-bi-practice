package org.aibi.dashboard;

import org.aibi.common.web.SortField;

/** Sort whitelist for {@code GET /api/dashboards} (openapi.yaml {@code listDashboards.x-sort-fields}). */
enum DashboardSort implements SortField {
    NAME("name", "name"),
    CREATED_AT("createdAt", "created_at"),
    UPDATED_AT("updatedAt", "updated_at");

    private final String apiName;
    private final String column;

    DashboardSort(String apiName, String column) {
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
