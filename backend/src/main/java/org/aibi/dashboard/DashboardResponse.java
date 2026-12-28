package org.aibi.dashboard;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Predicate;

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

    /**
     * @param filters            those of {@code dashboard} the reader is told of
     * @param visibleChartIds    the charts of {@code dashboard} the reader may see
     * @param crossFilterSources those of them that have a {@code crossFilter}
     * @param toldExclusions     the charts the reader is told of in {@code excludedChartIds}
     */
    static DashboardResponse from(Dashboard dashboard, List<DashboardFilter> filters, List<ChartSummaryItem> charts,
            String ownerName, Integer visibleUserCount, Set<Long> visibleChartIds,
            Map<Long, CrossFilterFields.Source> crossFilterSources, Predicate<Long> toldExclusions) {
        return new DashboardResponse(
                dashboard.id(),
                dashboard.name(),
                dashboard.description(),
                dashboard.layout().items().stream()
                        .map(item -> LayoutItem.from(item, visibleChartIds.contains(item.chartId()),
                                crossFilterSources, toldExclusions))
                        .toList(),
                filters,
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
     * @param crossFilter {@code null} when the chart is no cross filter source or the reader may not see it, and
     *                    always written
     */
    record LayoutItem(long chartId, int x, int y, int w, int h, CrossFilter crossFilter) {

        static LayoutItem from(DashboardLayoutItem item, boolean accessible,
                Map<Long, CrossFilterFields.Source> crossFilterSources, Predicate<Long> toldExclusions) {
            DashboardLayoutItem.CrossFilter stored = accessible ? item.crossFilter() : null;
            return new LayoutItem(item.chartId(), item.x(), item.y(), item.w(), item.h(), stored == null
                    ? null
                    : new CrossFilter(stored.fields(),
                            stored.excludedChartIds().stream().filter(toldExclusions).toList(),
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
     * openapi {@code DashboardChartSummary}: summary of a chart placed in {@code layout}. Of a chart the reader may
     * not see, only the ID and the owner are told; {@code name}, {@code chartType} and {@code datasetId} are then
     * {@code null} in the JSON.
     *
     * @param visibility left out of the JSON when {@code null}: only for whoever may change the dashboard
     */
    record ChartSummaryItem(
            long id,
            boolean accessible,
            @JsonInclude(JsonInclude.Include.NON_NULL) ResourceVisibility visibility,
            String name,
            ChartType chartType,
            Long datasetId,
            long ownerId,
            String ownerName) {

        static ChartSummaryItem from(ChartSummary summary, String ownerName, boolean accessible,
                boolean showVisibility) {
            return new ChartSummaryItem(
                    summary.id(),
                    accessible,
                    accessible && showVisibility ? summary.visibility() : null,
                    accessible ? summary.name() : null,
                    accessible ? summary.chartType() : null,
                    accessible ? summary.datasetId() : null,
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
