package org.aibi.dashboard;

import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.aibi.common.error.FieldErrorItem;
import org.aibi.query.spec.ChartSpec;

/**
 * The filters and cross filters a dashboard already has, and what an EDITOR without a grant for their datasource may
 * still save: the same ones or fewer, on the same charts or fewer (PRD US-95, openapi.yaml {@code DashboardWriteFields},
 * 架构 §2.14.4). Only compares; whether a grant is needed is up to {@link DashboardValidator}.
 *
 * <p>Suspended cross filters count like the others, because they may come back without the dashboard being saved.
 */
final class StoredConditions {

    private static final String NO_GRANT = "你没有这个数据源的使用授权，";

    /** What a filter lets viewers ask. Not its ID: keeping the ID and changing the field would be something new. */
    private record FilterKey(long datasetId, long fieldId, DashboardFilterType type) {
    }

    private record CrossFilterKey(long sourceChartId, Set<ChartSpec.Dimension> fields) {
    }

    /**
     * The charts in the request's layout that a condition may apply to.
     *
     * @param datasetByChart     those the user sees, with the dataset they use now
     * @param storedHiddenCharts those the user does not see but which were on the dashboard before. They count for every
     *                           dataset: if only those of the condition's dataset did, excluding one and taking that
     *                           back would tell which dataset it uses (架构 §2.14.4)
     */
    record Reach(Map<Long, Long> datasetByChart, Set<Long> storedHiddenCharts) {

        private Set<Long> affected(long datasetId, List<Long> excluded) {
            Set<Long> charts = new HashSet<>(storedHiddenCharts);
            datasetByChart.forEach((chartId, chartDatasetId) -> {
                if (chartDatasetId == datasetId) {
                    charts.add(chartId);
                }
            });
            if (excluded != null) {
                excluded.forEach(charts::remove);
            }
            return charts;
        }
    }

    /**
     * By key, the charts of the stored layout that are not excluded; of several filters with one key, all of theirs.
     * Whether a chart uses the dataset is not looked at here: it is asked once, of the chart as it is now, for the
     * charts of the request.
     */
    private final Map<FilterKey, Set<Long>> filters = new HashMap<>();
    private final Map<CrossFilterKey, Set<Long>> crossFilters = new HashMap<>();

    /** Both empty for a new dashboard. */
    StoredConditions(List<DashboardLayoutItem> layout, List<DashboardFilter> storedFilters) {
        List<Long> chartIds = layout.stream().map(DashboardLayoutItem::chartId).toList();
        for (DashboardFilter f : storedFilters) {
            add(filters, new FilterKey(f.datasetId(), f.fieldId(), f.type()), chartIds, f.excludedChartIds());
        }
        for (DashboardLayoutItem item : layout) {
            if (item.crossFilter() != null) {
                add(crossFilters, new CrossFilterKey(item.chartId(), Set.copyOf(item.crossFilter().fields())), chartIds,
                        item.crossFilter().excludedChartIds());
            }
        }
    }

    /** Whether the chart is stored as a cross filter source with exactly these fields, in any order. */
    boolean hasCrossFilter(long sourceChartId, Set<ChartSpec.Dimension> fields) {
        return crossFilters.containsKey(new CrossFilterKey(sourceChartId, fields));
    }

    /**
     * @param path of the filter in the request
     * @return {@code null} when the filter opens nothing new
     */
    FieldErrorItem refuseFilter(String path, DashboardRequests.FilterInput filter, Reach reach) {
        Set<Long> stored = filters.get(new FilterKey(filter.datasetId(), filter.fieldId(), filter.type()));
        if (stored == null) {
            return notGranted(path + ".fieldId", "不能新增筛选器，也不能改它绑定的字段和类型");
        }
        return stored.containsAll(reach.affected(filter.datasetId(), filter.excludedChartIds()))
                ? null
                : notGranted(path + ".excludedChartIds", "不能让筛选器作用到更多图表，请排除新加的图表");
    }

    /**
     * @param path      of the cross filter in the request
     * @param datasetId the dataset the source chart uses now
     * @return {@code null} when the cross filter opens nothing new
     */
    FieldErrorItem refuseCrossFilter(String path, long sourceChartId, long datasetId, Set<ChartSpec.Dimension> fields,
            List<Long> excludedChartIds, Reach reach) {
        Set<Long> stored = crossFilters.get(new CrossFilterKey(sourceChartId, fields));
        if (stored == null) {
            return notGranted(path + ".fields", "不能开启联动，也不能改联动字段");
        }
        // The source itself is in both sets: it cannot be excluded.
        return stored.containsAll(reach.affected(datasetId, excludedChartIds))
                ? null
                : notGranted(path + ".excludedChartIds", "不能让联动作用到更多图表，请排除新加的图表");
    }

    private static <K> void add(Map<K, Set<Long>> byKey, K key, List<Long> chartIds, List<Long> excluded) {
        Set<Long> charts = byKey.computeIfAbsent(key, k -> new HashSet<>());
        chartIds.stream().filter(id -> !excluded.contains(id)).forEach(charts::add);
    }

    private static FieldErrorItem notGranted(String field, String message) {
        return new FieldErrorItem(field, FieldErrorItem.NOT_GRANTED, NO_GRANT + message);
    }
}
