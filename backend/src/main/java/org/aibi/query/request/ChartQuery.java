package org.aibi.query.request;

import java.util.List;
import java.util.Objects;
import java.util.Set;

import tools.jackson.databind.JsonNode;

/**
 * Request to execute a chart spec through {@code QueryService} (架构 §2.6.1): chart preview ({@code CHART_PREVIEW}),
 * saved chart data ({@code CHART_DATA}), dashboard chart data ({@code DASHBOARD_CHART_DATA} with optional
 * {@link ExtraFilter}s), or the Excel file of either ({@code CHART_EXPORT}, {@code DASHBOARD_CHART_EXPORT}).
 */
public record ChartQuery(QueryEntry entry, JsonNode spec, List<ExtraFilter> extraFilters) implements QueryRequest {

    private static final Set<QueryEntry> ENTRIES = Set.of(QueryEntry.CHART_PREVIEW, QueryEntry.CHART_DATA,
            QueryEntry.DASHBOARD_CHART_DATA, QueryEntry.CHART_EXPORT, QueryEntry.DASHBOARD_CHART_EXPORT);

    public ChartQuery {
        Objects.requireNonNull(entry, "entry");
        if (!ENTRIES.contains(entry)) {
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

    /** The Excel file of a saved chart ({@code POST /api/charts/{id}/export}, 架构 §2.17). */
    public static ChartQuery export(JsonNode spec) {
        return new ChartQuery(QueryEntry.CHART_EXPORT, spec, List.of());
    }

    /** The Excel file of a dashboard chart ({@code POST /api/dashboards/{id}/charts/{chartId}/export}, 架构 §2.17). */
    public static ChartQuery dashboardExport(JsonNode spec, List<ExtraFilter> extraFilters) {
        return new ChartQuery(QueryEntry.DASHBOARD_CHART_EXPORT, spec, extraFilters);
    }
}
