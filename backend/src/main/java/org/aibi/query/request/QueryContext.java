package org.aibi.query.request;

import java.util.Objects;

import org.aibi.common.security.Role;

/**
 * Who runs a query, through which endpoint, and optional saved resource identifiers for structured query logs
 * (架构 §2.2, §2.6.2, CR-004). The policy decides on it (row-level access, CR-001); the role also decides how much of
 * a database error the user sees (架构 §2.6.3).
 *
 * @param chartId     optional saved chart ID ({@code CHART_DATA}, {@code DASHBOARD_CHART_DATA}); {@code null} when none
 * @param dashboardId optional dashboard ID ({@code DASHBOARD_CHART_DATA}, {@code DASHBOARD_FILTER_VALUES});
 *                    {@code null} when none
 */
public record QueryContext(long userId, Role role, QueryEntry entry, Long chartId, Long dashboardId) {

    public QueryContext {
        Objects.requireNonNull(role, "role");
        Objects.requireNonNull(entry, "entry");
    }

    /** Backward-compatible constructor when no chart or dashboard ID applies. */
    public QueryContext(long userId, Role role, QueryEntry entry) {
        this(userId, role, entry, null, null);
    }
}
