package org.aibi.dashboard;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Objects;
import java.util.function.Predicate;

/**
 * Stored and returned global filter configuration on a dashboard (openapi.yaml {@code DashboardFilter}, PRD US-63,
 * 数据模型 §5.3). {@code defaultValues} may contain {@code null} elements (open-ended {@code DATE_RANGE} bounds).
 */
public record DashboardFilter(
        String id,
        String name,
        DashboardFilterType type,
        boolean multiple,
        long datasetId,
        long fieldId,
        List<Long> excludedChartIds,
        List<Object> defaultValues) {

    public DashboardFilter {
        Objects.requireNonNull(id, "id");
        Objects.requireNonNull(name, "name");
        Objects.requireNonNull(type, "type");
        excludedChartIds = excludedChartIds == null ? List.of() : List.copyOf(excludedChartIds);
        defaultValues = defaultValues == null
                ? List.of()
                : Collections.unmodifiableList(new ArrayList<>(defaultValues));
    }

    /** Whether this filter applies to a chart with the given {@code chartId} and {@code chartDatasetId}. */
    public boolean appliesTo(long chartId, long chartDatasetId) {
        return datasetId == chartDatasetId && !excludedChartIds.contains(chartId);
    }

    /** The same filter as told to somebody who may only know of the exclusions that match {@code told}. */
    DashboardFilter withExclusions(Predicate<Long> told) {
        return new DashboardFilter(id, name, type, multiple, datasetId, fieldId,
                excludedChartIds.stream().filter(told).toList(), defaultValues);
    }
}
