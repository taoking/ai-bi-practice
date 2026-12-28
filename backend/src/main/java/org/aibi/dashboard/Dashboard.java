package org.aibi.dashboard;

import java.time.Instant;

import org.aibi.common.security.OwnedResource;
import org.aibi.common.security.ResourceVisibility;
import org.springframework.data.annotation.Id;
import org.springframework.data.annotation.Version;
import org.springframework.data.relational.core.mapping.Table;

/**
 * The dashboard aggregate root, table {@code dashboard} (数据模型 §3.10). Layout cards and filter configs are persisted
 * as JSONB arrays; their derived reference tables {@code dashboard_chart} and {@code dashboard_filter_usage} are
 * rewritten in the same transaction by {@link DashboardUsageWriter}.
 *
 * @param ownerId the creator, never changes (PRD US-07)
 * @param version {@code null} for a new dashboard; Spring Data JDBC inserts 0 (ADR-005 rule 5)
 */
@Table("dashboard")
record Dashboard(
        @Id Long id,
        String name,
        String description,
        DashboardLayoutJson layout,
        DashboardFiltersJson filters,
        ResourceVisibility visibility,
        long ownerId,
        @Version Long version,
        Instant createdAt,
        Instant updatedAt) implements OwnedResource {

    /**
     * A new dashboard (US-60), for specific users with nobody on the list yet: only its owner and ADMINs see it
     * (按人可见范围设计 §2.3). The default of the column stays {@code ALL_USERS}, for dashboards from before v2.0.
     */
    static Dashboard create(String name, String description, DashboardLayoutJson layout, DashboardFiltersJson filters,
            long ownerId, Instant now) {
        return new Dashboard(null, name, description, layout, filters, ResourceVisibility.SPECIFIC_USERS, ownerId, null,
                now, now);
    }

    /**
     * Name, description, layout and filters replaced (PUT), with the request's version (ADR-005 rule 5). The visibility
     * stays.
     */
    Dashboard withChanges(String newName, String newDescription, DashboardLayoutJson newLayout,
            DashboardFiltersJson newFilters, long requestVersion, Instant now) {
        return new Dashboard(id, newName, newDescription, newLayout, newFilters, visibility, ownerId, requestVersion,
                createdAt, now);
    }
}
