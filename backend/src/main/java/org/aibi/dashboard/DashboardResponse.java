package org.aibi.dashboard;

import java.time.Instant;
import java.util.List;

import org.aibi.chart.api.ChartSummary;
import org.aibi.query.spec.ChartSpec;
import org.aibi.query.spec.ChartType;

/**
 * Response bodies of {@code /api/dashboards} (openapi {@code Dashboard}, {@code DashboardSummary},
 * {@code DashboardChartSummary}).
 */
record DashboardResponse(
        long id,
        String name,
        String description,
        List<LayoutItem> layout,
        List<DashboardFilter> filters,
        List<ChartSummaryItem> charts,
        long ownerId,
        String ownerName,
        long version,
        Instant createdAt,
        Instant updatedAt) {

    static DashboardResponse from(Dashboard dashboard, List<ChartSummaryItem> charts, String ownerName) {
        return new DashboardResponse(
                dashboard.id(),
                dashboard.name(),
                dashboard.description(),
                dashboard.layout().items().stream().map(LayoutItem::from).toList(),
                dashboard.filters().items(),
                charts,
                dashboard.ownerId(),
                ownerName == null ? "" : ownerName,
                dashboard.version(),
                dashboard.createdAt(),
                dashboard.updatedAt());
    }

    /**
     * openapi {@code DashboardLayoutItem}.
     *
     * @param crossFilter {@code null} when the chart is no cross filter source, and always written; always
     *                    {@code null} until cross filtering is implemented (CR-006)
     */
    record LayoutItem(long chartId, int x, int y, int w, int h, CrossFilter crossFilter) {

        static LayoutItem from(DashboardLayoutItem item) {
            return new LayoutItem(item.chartId(), item.x(), item.y(), item.w(), item.h(), null);
        }
    }

    /** openapi {@code DashboardCrossFilter}. */
    record CrossFilter(List<ChartSpec.Dimension> fields, List<Long> excludedChartIds, boolean stale) {
    }

    /** openapi {@code DashboardChartSummary}: summary of a chart placed in {@code layout}. */
    record ChartSummaryItem(
            long id,
            String name,
            ChartType chartType,
            long datasetId,
            long ownerId,
            String ownerName) {

        static ChartSummaryItem from(ChartSummary summary, String ownerName) {
            return new ChartSummaryItem(
                    summary.id(),
                    summary.name(),
                    summary.chartType(),
                    summary.datasetId(),
                    summary.ownerId(),
                    ownerName == null ? "" : ownerName);
        }
    }

    /** openapi {@code DashboardSummary}: one item of {@code GET /api/dashboards}. */
    record Summary(
            long id,
            String name,
            String description,
            int chartCount,
            long ownerId,
            String ownerName,
            long version,
            Instant createdAt,
            Instant updatedAt) {

        static Summary from(DashboardQueries.SummaryRow row, String ownerName) {
            return new Summary(
                    row.id(),
                    row.name(),
                    row.description(),
                    row.chartCount(),
                    row.ownerId(),
                    ownerName == null ? "" : ownerName,
                    row.version(),
                    row.createdAt(),
                    row.updatedAt());
        }
    }
}
