package org.aibi.dashboard;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.Collection;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import org.aibi.common.persistence.Paging;
import org.aibi.common.security.CurrentUser;
import org.aibi.common.security.OwnedResource;
import org.aibi.common.security.ResourceVisibility;
import org.aibi.common.web.PageQuery;
import org.aibi.common.web.PageResult;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/**
 * {@code dashboard} statements outside the aggregate repository (ADR-005 rule 8): paginated list (computing
 * {@code chartCount} from {@code layout} without loading JSONB payloads), current version lookup for optimistic
 * locking, the row lock, and {@code dashboard_chart} membership verification for chart data execution.
 */
@Repository
class DashboardQueries {

    private static final String LIST_COLUMNS = """
            id, name, description, jsonb_array_length(layout) AS chart_count, visibility, owner_id, version, created_at,
            updated_at""";

    private final JdbcClient jdbc;

    DashboardQueries(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    /** One row of the list without loading {@code layout} / {@code filters} JSONB. */
    record SummaryRow(
            long id,
            String name,
            String description,
            int chartCount,
            ResourceVisibility visibility,
            long ownerId,
            long version,
            Instant createdAt,
            Instant updatedAt) implements OwnedResource {
    }

    /**
     * What the dashboards of a filtered list have at least one of; either set may be empty, which matches nothing.
     *
     * @param datasetIds a filter on one of these datasets, with or without a chart on the dashboard
     * @param chartIds   one of these charts as a cross filter source, suspended or not
     */
    record Publishing(Set<Long> datasetIds, Set<Long> chartIds) {
    }

    /**
     * PRD §2.6, US-70, US-98: only what {@code user} may see; {@code q} matches the dashboard name.
     *
     * @param publishing {@code null} = all of them
     */
    PageResult<SummaryRow> list(PageQuery query, Publishing publishing, CurrentUser user) {
        Paging paging = DashboardAccess.onlyVisible(Paging.from("dashboard", LIST_COLUMNS), user)
                .search(query.q(), "name");
        if (publishing != null) {
            paging.where("""
                    EXISTS (SELECT 1 FROM dashboard_filter_usage u
                             WHERE u.dashboard_id = dashboard.id AND u.dataset_id = ANY (?))
                    OR EXISTS (SELECT 1 FROM jsonb_array_elements(layout) item
                                WHERE jsonb_typeof(item -> 'crossFilter') = 'object'
                                  AND (item ->> 'chartId')::bigint = ANY (?))""",
                    publishing.datasetIds().toArray(Long[]::new), publishing.chartIds().toArray(Long[]::new));
        }
        return paging.build(query).fetch(jdbc, DashboardQueries::summaryRow);
    }

    /** The current version, empty when the dashboard is gone (for {@code OptimisticLocks}). */
    Optional<Long> findVersion(long id) {
        return jdbc.sql("SELECT version FROM dashboard WHERE id = ?").param(id).query(Long.class).optional();
    }

    /** Locks the row until the transaction ends; does nothing when the dashboard is gone. */
    void lock(long id) {
        jdbc.sql("SELECT id FROM dashboard WHERE id = ? FOR UPDATE").param(id).query(Long.class).optional();
    }

    /** Whether the user is on the dashboard's visibility list, also while the list does not count. */
    boolean isOnVisibilityList(long dashboardId, long userId) {
        return jdbc.sql("SELECT EXISTS (SELECT 1 FROM dashboard_visibility_user WHERE dashboard_id = ? AND user_id = ?)")
                .params(dashboardId, userId).query(Boolean.class).single();
    }

    /** Whether {@code chartId} is placed on {@code dashboardId} (via {@code dashboard_chart}, 数据模型 §3.11). */
    boolean containsChart(long dashboardId, long chartId) {
        return jdbc.sql("SELECT 1 FROM dashboard_chart WHERE dashboard_id = ? AND chart_id = ?")
                .params(dashboardId, chartId)
                .query(Integer.class)
                .optional()
                .isPresent();
    }

    /**
     * How many users are on the visibility list of each dashboard, disabled ones and ADMINs too; one statement for all
     * IDs.
     *
     * @return every one of {@code ids}, 0 when its list is empty
     */
    Map<Long, Integer> countVisibleUsers(Collection<Long> ids) {
        Map<Long, Integer> counts = new HashMap<>();
        if (ids.isEmpty()) {
            return counts;
        }
        ids.forEach(id -> counts.put(id, 0));
        jdbc.sql("""
                SELECT dashboard_id, count(*) AS users
                  FROM dashboard_visibility_user
                 WHERE dashboard_id IN (:ids)
                 GROUP BY dashboard_id""")
                .param("ids", ids)
                .query(rs -> {
                    counts.put(rs.getLong("dashboard_id"), rs.getInt("users"));
                });
        return counts;
    }

    private static SummaryRow summaryRow(ResultSet rs, int rowNum) throws SQLException {
        return new SummaryRow(
                rs.getLong("id"),
                rs.getString("name"),
                rs.getString("description"),
                rs.getInt("chart_count"),
                ResourceVisibility.valueOf(rs.getString("visibility")),
                rs.getLong("owner_id"),
                rs.getLong("version"),
                instant(rs, "created_at"),
                instant(rs, "updated_at"));
    }

    private static Instant instant(ResultSet rs, String column) throws SQLException {
        OffsetDateTime value = rs.getObject(column, OffsetDateTime.class);
        return value == null ? null : value.toInstant();
    }
}
