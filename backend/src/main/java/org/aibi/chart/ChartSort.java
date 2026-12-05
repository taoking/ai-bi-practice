package org.aibi.chart;

import org.aibi.common.web.SortField;

/** {@code x-sort-fields} of {@code GET /api/charts}. */
enum ChartSort implements SortField {
    NAME("name", "name"),
    CHART_TYPE("chartType", "chart_type"),
    CREATED_AT("createdAt", "created_at"),
    UPDATED_AT("updatedAt", "updated_at");

    private final String apiName;
    private final String column;

    ChartSort(String apiName, String column) {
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
