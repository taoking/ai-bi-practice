package org.aibi.dashboard;

import java.util.List;
import java.util.Objects;

import org.aibi.query.spec.ChartSpec;

/**
 * One chart card on a dashboard's 12-column grid as stored in {@code dashboard.layout} (PRD US-61, 数据模型 §5.2). The
 * response is {@link DashboardResponse.LayoutItem}, which adds the computed {@code stale}.
 *
 * @param crossFilter {@code null} when the chart is no cross filter source, and for layouts stored before v1.3, which
 *                    do not have the key
 */
public record DashboardLayoutItem(long chartId, int x, int y, int w, int h, CrossFilter crossFilter) {

    /**
     * The chart as a cross filter source (US-64, 架构 §2.6.6).
     *
     * @param fields           what viewers may filter by, frozen when the dashboard was saved; never follows the chart
     * @param excludedChartIds charts on this dashboard the source does not filter
     */
    public record CrossFilter(List<ChartSpec.Dimension> fields, List<Long> excludedChartIds) {

        public CrossFilter {
            fields = List.copyOf(Objects.requireNonNull(fields, "fields"));
            excludedChartIds = excludedChartIds == null ? List.of() : List.copyOf(excludedChartIds);
        }
    }
}
