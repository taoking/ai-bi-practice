package org.aibi.dashboard;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.Optional;

import org.aibi.common.persistence.Paging;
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
            id, name, description, jsonb_array_length(layout) AS chart_count, owner_id, version, created_at, updated_at""";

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
            long ownerId,
            long version,
            Instant createdAt,
            Instant updatedAt) {
    }

    /** PRD §2.6, US-70; {@code q} matches the dashboard name. */
    PageResult<SummaryRow> list(PageQuery query) {
        return Paging.from("dashboard", LIST_COLUMNS)
                .search(query.q(), "name")
                .build(query)
                .fetch(jdbc, DashboardQueries::summaryRow);
    }

    /** The current version, empty when the dashboard is gone (for {@code OptimisticLocks}). */
    Optional<Long> findVersion(long id) {
        return jdbc.sql("SELECT version FROM dashboard WHERE id = ?").param(id).query(Long.class).optional();
    }

    /** Locks the row until the transaction ends; does nothing when the dashboard is gone. */
    void lock(long id) {
        jdbc.sql("SELECT id FROM dashboard WHERE id = ? FOR UPDATE").param(id).query(Long.class).optional();
    }

    /** Whether {@code chartId} is placed on {@code dashboardId} (via {@code dashboard_chart}, 数据模型 §3.11). */
    boolean containsChart(long dashboardId, long chartId) {
        return jdbc.sql("SELECT 1 FROM dashboard_chart WHERE dashboard_id = ? AND chart_id = ?")
                .params(dashboardId, chartId)
                .query(Integer.class)
                .optional()
                .isPresent();
    }

    private static SummaryRow summaryRow(ResultSet rs, int rowNum) throws SQLException {
        return new SummaryRow(
                rs.getLong("id"),
                rs.getString("name"),
                rs.getString("description"),
                rs.getInt("chart_count"),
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
