package org.aibi.dataset;

import org.aibi.common.web.SortField;

/** {@code x-sort-fields} of {@code GET /api/datasets}. */
enum DatasetSort implements SortField {
    NAME("name", "name"),
    CREATED_AT("createdAt", "created_at"),
    UPDATED_AT("updatedAt", "updated_at");

    private final String apiName;
    private final String column;

    DatasetSort(String apiName, String column) {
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
