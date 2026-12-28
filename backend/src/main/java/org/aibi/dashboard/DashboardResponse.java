package org.aibi.dashboard;

import java.time.Instant;
import java.util.List;
import java.util.Map;

import org.aibi.chart.api.ChartSummary;
import org.aibi.common.security.ResourceVisibility;
import org.aibi.query.spec.ChartSpec;
import org.aibi.query.spec.ChartType;

import com.fasterxml.jackson.annotation.JsonInclude;

/**
 * Response bodies of {@code /api/dashboards} (openapi {@code Dashboard}, {@code DashboardSummary},
 * {@code DashboardChartSummary}).
 *
 * @param visibleUserCount left out of the JSON when {@code null}, see {@link DashboardService#seesUserCount}
 */
record DashboardResponse(
        long id,
        String name,
        String description,
        List<LayoutItem> layout,
        List<DashboardFilter> filters,
        List<ChartSummaryItem> charts,
        ResourceVisibility visibility,
        @JsonInclude(JsonInclude.Include.NON_NULL) Integer visibleUserCount,
        long ownerId,
        String ownerName,
        long version,
        Instant createdAt,
        Instant updatedAt) {

    /** @param crossFilterSources the charts of {@code dashboard} that have a {@code crossFilter} */
    static DashboardResponse from(Dashboard dashboard, List<ChartSummaryItem> charts, String ownerName,
            Integer visibleUserCount, Map<Long, CrossFilterFields.Source> crossFilterSources) {
        return new DashboardResponse(
                dashboard.id(),
                dashboard.name(),
                dashboard.description(),
                dashboard.layout().items().stream()
                        .map(item -> LayoutItem.from(item, crossFilterSources)).toList(),
                dashboard.filters().items(),
                charts,
                dashboard.visibility(),
                visibleUserCount,
                dashboard.ownerId(),
                ownerName == null ? "" : ownerName,
                dashboard.version(),
                dashboard.createdAt(),
                dashboard.updatedAt());
    }

    /**
     * openapi {@code DashboardLayoutItem}.
     *
     * @param crossFilter {@code null} when the chart is no cross filter source, and always written
     */
    record LayoutItem(long chartId, int x, int y, int w, int h, CrossFilter crossFilter) {

        static LayoutItem from(DashboardLayoutItem item, Map<Long, CrossFilterFields.Source> crossFilterSources) {
            DashboardLayoutItem.CrossFilter stored = item.crossFilter();
            return new LayoutItem(item.chartId(), item.x(), item.y(), item.w(), item.h(), stored == null
                    ? null
                    : new CrossFilter(stored.fields(), stored.excludedChartIds(),
                            CrossFilterFields.isStale(item, crossFilterSources)));
        }
    }

    /**
     * openapi {@code DashboardCrossFilter}.
     *
     * @param stale suspended because the chart's dimensions changed; computed on every read, not stored
     */
    record CrossFilter(List<ChartSpec.Dimension> fields, List<Long> excludedChartIds, boolean stale) {
    }

    /**
     * openapi {@code DashboardChartSummary}: summary of a chart placed in {@code layout}.
     *
     * @param accessible whether the reader can open the chart. Nothing restricts charts yet, whatever their
     *                   {@code visibility}: neither their own endpoints nor those of the dashboard. So it is always
     *                   {@code true}, until #638 and #639 restrict them and mask this item.
     * @param visibility left out of the JSON when {@code null}: only for whoever may change the dashboard
     */
    record ChartSummaryItem(
            long id,
            boolean accessible,
            @JsonInclude(JsonInclude.Include.NON_NULL) ResourceVisibility visibility,
            String name,
            ChartType chartType,
            long datasetId,
            long ownerId,
            String ownerName) {

        static ChartSummaryItem from(ChartSummary summary, String ownerName, boolean showVisibility) {
            return new ChartSummaryItem(
                    summary.id(),
                    true,
                    showVisibility ? summary.visibility() : null,
                    summary.name(),
                    summary.chartType(),
                    summary.datasetId(),
                    summary.ownerId(),
                    ownerName == null ? "" : ownerName);
        }
    }

    /**
     * openapi {@code DashboardDatasourceUsage}: what a dashboard publishes of the datasource the list was asked for.
     *
     * @param crossFilterCount includes the stale ones, which may come back by themselves
     */
    record DatasourceUsage(int filterCount, int crossFilterCount, int staleCrossFilterCount) {
    }

    /**
     * openapi {@code DashboardSummary}: one item of {@code GET /api/dashboards}.
     *
     * @param datasourceUsage only present when the list is filtered by {@code datasourceId}, otherwise {@code null}
     */
    record Summary(
            long id,
            String name,
            String description,
            int chartCount,
            @JsonInclude(JsonInclude.Include.NON_NULL) DatasourceUsage datasourceUsage,
            ResourceVisibility visibility,
            @JsonInclude(JsonInclude.Include.NON_NULL) Integer visibleUserCount,
            long ownerId,
            String ownerName,
            long version,
            Instant createdAt,
            Instant updatedAt) {

        static Summary from(DashboardQueries.SummaryRow row, String ownerName, DatasourceUsage datasourceUsage,
                Integer visibleUserCount) {
            return new Summary(
                    row.id(),
                    row.name(),
                    row.description(),
                    row.chartCount(),
                    datasourceUsage,
                    row.visibility(),
                    visibleUserCount,
                    row.ownerId(),
                    ownerName == null ? "" : ownerName,
                    row.version(),
                    row.createdAt(),
                    row.updatedAt());
        }
    }
}
