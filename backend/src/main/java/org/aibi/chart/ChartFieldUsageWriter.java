package org.aibi.chart;

import java.util.Collection;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import tools.jackson.databind.JsonNode;

/**
 * Rewrites the derived {@code chart_field_usage} table in the same transaction as the {@code chart} root (数据模型
 * §1.1 写入规则 1, §3.9). Always call <em>after</em> writing the root row so the root's row lock orders concurrent
 * writers, then delete old rows and batch-insert the deduplicated field IDs in ascending order.
 */
@Repository
class ChartFieldUsageWriter {

    /** Every channel / clause array in {@code ChartSpec} whose items reference a dataset field via {@code fieldId}. */
    static final List<String> FIELD_ARRAYS = List.of("dimensions", "series", "measures", "columns", "filters", "sorts");

    static final int BATCH_SIZE = 1000;

    private final JdbcTemplate jdbc;

    ChartFieldUsageWriter(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /**
     * Replaces all field references of {@code chartId} with the deduplicated, sorted {@code fieldIds}.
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

    /**
     * Extracts every {@code fieldId} referenced in {@code spec} (dimensions, series, measures, columns, filters,
     * sorts), deduplicated and sorted ascending (数据模型 §3.9).
     */
    static List<Long> extractFieldIds(JsonNode spec) {
        if (spec == null || !spec.isObject()) {
            return List.of();
        }
        Set<Long> ids = new TreeSet<>();
        for (String arrayName : FIELD_ARRAYS) {
            JsonNode array = spec.get(arrayName);
            if (array == null || !array.isArray()) {
                continue;
            }
            for (JsonNode item : array) {
                if (item != null && item.isObject()) {
                    JsonNode fieldId = item.get("fieldId");
                    if (fieldId != null && fieldId.isIntegralNumber() && fieldId.canConvertToLong()) {
                        ids.add(fieldId.asLong());
                    }
                }
            }
        }
        return List.copyOf(ids);
    }
}
