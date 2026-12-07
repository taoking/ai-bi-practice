package org.aibi.dashboard;

import java.util.Collection;
import java.util.Comparator;
import java.util.List;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/**
 * Rewrites the derived index tables {@code dashboard_chart} and {@code dashboard_filter_usage} in the same transaction
 * as the {@code dashboard} root (数据模型 §1.1 写入规则 1, §3.11, §3.12). Always call <em>after</em> writing the root row
 * so the root's row lock orders concurrent writers, then delete old rows and batch-insert the new rows in ascending
 * key order.
 */
@Repository
class DashboardUsageWriter {

    static final int BATCH_SIZE = 1000;

    private final JdbcTemplate jdbc;

    DashboardUsageWriter(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** One row of {@code dashboard_filter_usage}. */
    record FilterUsage(String filterId, long datasetId, long fieldId) {
    }

    /**
     * Replaces all {@code dashboard_chart} rows for {@code dashboardId} with the deduplicated, ascending-sorted
     * {@code chartIds}.
     */
    void replaceCharts(long dashboardId, Collection<Long> chartIds) {
        jdbc.update("DELETE FROM dashboard_chart WHERE dashboard_id = ?", dashboardId);
        List<Long> uniqueSorted = chartIds.stream().distinct().sorted().toList();
        if (uniqueSorted.isEmpty()) {
            return;
        }
        jdbc.batchUpdate(
                "INSERT INTO dashboard_chart (dashboard_id, chart_id) VALUES (?, ?)",
                uniqueSorted,
                BATCH_SIZE,
                (ps, chartId) -> {
                    ps.setLong(1, dashboardId);
                    ps.setLong(2, chartId);
                });
    }

    /**
     * Replaces all {@code dashboard_filter_usage} rows for {@code dashboardId}, ordered by {@code filterId} ascending.
     */
    void replaceFilterUsages(long dashboardId, Collection<FilterUsage> usages) {
        jdbc.update("DELETE FROM dashboard_filter_usage WHERE dashboard_id = ?", dashboardId);
        List<FilterUsage> sorted = usages.stream()
                .sorted(Comparator.comparing(FilterUsage::filterId))
                .toList();
        if (sorted.isEmpty()) {
            return;
        }
        jdbc.batchUpdate(
                "INSERT INTO dashboard_filter_usage (dashboard_id, filter_id, dataset_id, field_id) VALUES (?, ?, ?, ?)",
                sorted,
                BATCH_SIZE,
                (ps, u) -> {
                    ps.setLong(1, dashboardId);
                    ps.setString(2, u.filterId());
                    ps.setLong(3, u.datasetId());
                    ps.setLong(4, u.fieldId());
                });
    }
}
