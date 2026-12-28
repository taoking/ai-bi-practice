package org.aibi.chart.api;

import java.util.Objects;

import org.aibi.common.security.ResourceVisibility;
import org.aibi.query.spec.ChartType;

/**
 * Summary metadata of a saved chart without its {@code spec} JSONB (used by {@code dashboard} layout validation and
 * {@code DashboardChartSummary}, 架构 §2.2).
 */
public record ChartSummary(long id, String name, ChartType chartType, long datasetId, ResourceVisibility visibility,
        long ownerId) {

    public ChartSummary {
        Objects.requireNonNull(name, "name");
        Objects.requireNonNull(chartType, "chartType");
        Objects.requireNonNull(visibility, "visibility");
    }
}
