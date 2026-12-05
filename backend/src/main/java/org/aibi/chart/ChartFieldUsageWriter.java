package org.aibi.chart;

import java.util.Collection;
import java.util.List;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/**
 * Rewrites the derived {@code chart_field_usage} table in the same transaction as the {@code chart} root (数据模型
 * §1.1 写入规则 1, §3.9). Always call <em>after</em> writing the root row so the root's row lock orders concurrent
 * writers, then delete old rows and batch-insert the deduplicated field IDs in ascending order.
 */
@Repository
class ChartFieldUsageWriter {

    static final int BATCH_SIZE = 1000;

    private final JdbcTemplate jdbc;

    ChartFieldUsageWriter(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /**
     * Replaces all field references of {@code chartId} with the deduplicated, ascending-sorted {@code fieldIds}.
     */
    void replace(long chartId, Collection<Long> fieldIds) {
        jdbc.update("DELETE FROM chart_field_usage WHERE chart_id = ?", chartId);
        List<Long> uniqueSorted = fieldIds.stream().distinct().sorted().toList();
        if (uniqueSorted.isEmpty()) {
            return;
        }
        jdbc.batchUpdate(
                "INSERT INTO chart_field_usage (chart_id, field_id) VALUES (?, ?)",
                uniqueSorted,
                BATCH_SIZE,
                (ps, fieldId) -> {
                    ps.setLong(1, chartId);
                    ps.setLong(2, fieldId);
                });
    }
}
