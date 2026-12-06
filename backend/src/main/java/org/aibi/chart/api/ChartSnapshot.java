package org.aibi.chart.api;

import java.util.Objects;

import org.aibi.query.spec.ChartType;

import tools.jackson.databind.JsonNode;

/**
 * Summary metadata plus normalised {@code spec} JSON of a saved chart (used by {@code dashboard} when executing a
 * chart on a dashboard with filter values, 架构 §2.2).
 */
public record ChartSnapshot(long id, String name, ChartType chartType, long datasetId, long ownerId, JsonNode spec) {

    public ChartSnapshot {
        Objects.requireNonNull(name, "name");
        Objects.requireNonNull(chartType, "chartType");
        Objects.requireNonNull(spec, "spec");
    }

    /** Metadata portion without {@code spec}. */
    public ChartSummary summary() {
        return new ChartSummary(id, name, chartType, datasetId, ownerId);
    }
}
