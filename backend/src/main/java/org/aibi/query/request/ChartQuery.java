package org.aibi.query.request;

import java.util.List;
import java.util.Objects;

import tools.jackson.databind.JsonNode;

/**
 * Request to execute a chart spec through {@code QueryService} (架构 §2.6.1): chart preview ({@code CHART_PREVIEW}),
 * saved chart data ({@code CHART_DATA}), or dashboard chart data ({@code DASHBOARD_CHART_DATA} with optional
 * {@link ExtraFilter}s).
 */
public record ChartQuery(QueryEntry entry, JsonNode spec, List<ExtraFilter> extraFilters) implements QueryRequest {

    public ChartQuery {
        Objects.requireNonNull(entry, "entry");
        if (entry != QueryEntry.CHART_PREVIEW && entry != QueryEntry.CHART_DATA
                && entry != QueryEntry.DASHBOARD_CHART_DATA) {
            throw new IllegalArgumentException("ChartQuery does not support entry " + entry);
        }
        extraFilters = extraFilters == null ? List.of() : List.copyOf(extraFilters);
    }

    /** Chart editor preview ({@code POST /api/charts/preview}). */
    public static ChartQuery preview(JsonNode spec) {
        return new ChartQuery(QueryEntry.CHART_PREVIEW, spec, List.of());
    }

    /** Saved chart data ({@code GET /api/charts/{id}/data}). */
    public static ChartQuery data(JsonNode spec) {
        return new ChartQuery(QueryEntry.CHART_DATA, spec, List.of());
    }

    /** Dashboard chart data ({@code POST /api/dashboards/{id}/charts/{chartId}/data}, Sprint 4). */
    public static ChartQuery dashboardData(JsonNode spec, List<ExtraFilter> extraFilters) {
        return new ChartQuery(QueryEntry.DASHBOARD_CHART_DATA, spec, extraFilters);
    }
}
