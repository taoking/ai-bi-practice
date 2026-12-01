package org.aibi.user;

import org.aibi.common.web.SortField;

/** {@code x-sort-fields} of {@code GET /api/users}. */
enum UserSort implements SortField {
    USERNAME("username", "username"),
    DISPLAY_NAME("displayName", "display_name"),
    ROLE("role", "role"),
    CREATED_AT("createdAt", "created_at"),
    UPDATED_AT("updatedAt", "updated_at");

    private final String apiName;
    private final String column;

    UserSort(String apiName, String column) {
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
