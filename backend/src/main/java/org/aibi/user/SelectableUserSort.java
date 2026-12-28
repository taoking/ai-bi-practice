package org.aibi.user;

import org.aibi.common.web.SortField;

/** The fixed order of {@code GET /api/users/options}; clients cannot choose one. */
enum SelectableUserSort implements SortField {
    USERNAME;

    @Override
    public String apiName() {
        return "username";
    }

    @Override
    public String column() {
        return "lower(username)";
    }
}
