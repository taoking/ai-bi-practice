package org.aibi.dashboard;

import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.LongFunction;

import org.aibi.chart.api.ChartDirectory;
import org.aibi.chart.api.ChartSnapshot;
import org.aibi.common.error.ApiException;
import org.aibi.common.type.DataType;
import org.aibi.query.spec.ChartSpec;
import org.aibi.query.spec.ChartSpecParser;
import org.aibi.query.spec.TableMode;
import org.aibi.query.spi.DatasetLookup;
import org.springframework.stereotype.Component;

import tools.jackson.databind.JsonNode;

/**
 * The dimensions of a chart that can be clicked to filter other charts <em>now</em> (openapi.yaml
 * {@code DashboardCrossFilter}, PRD US-64, 架构 §2.6.6). Saving a dashboard, {@code stale} and chart data all compare
 * the stored {@code crossFilter.fields} with this one answer.
 */
@Component
class CrossFilterFields {

    private final ChartDirectory charts;
    private final DatasetLookup datasets;

    CrossFilterFields(ChartDirectory charts, DatasetLookup datasets) {
        this.charts = charts;
        this.datasets = datasets;
    }

    /**
     * A chart that may be a cross filter source.
     *
     * @param fields its clickable dimensions; empty when it cannot be a source
     */
    record Source(long datasetId, Set<ChartSpec.Dimension> fields) {

        /** Same dimensions with the same time grains, in any order and channel. */
        boolean hasFields(Collection<ChartSpec.Dimension> saved) {
            return fields.equals(Set.copyOf(saved));
        }
    }

    /**
     * Loads all charts in one query, then each of their datasets once; no query at all for no IDs.
     *
     * @return by chart ID; IDs without a chart are missing
     */
    Map<Long, Source> load(Collection<Long> chartIds) {
        if (chartIds.isEmpty()) {
            return Map.of();
        }
        Map<Long, Map<Long, DataType>> typesByDataset = new HashMap<>();
        Map<Long, Source> sources = new HashMap<>();
        for (ChartSnapshot chart : charts.findSnapshots(chartIds).values()) {
            Map<Long, DataType> types = typesByDataset.computeIfAbsent(chart.datasetId(), this::fieldTypes);
            sources.put(chart.id(), new Source(chart.datasetId(), of(chart.spec(), types::get)));
        }
        return sources;
    }

    /** Whether the cross filter of {@code item} is suspended because its chart's dimensions changed. */
    static boolean isStale(DashboardLayoutItem item, Map<Long, Source> sources) {
        Source source = sources.get(item.chartId());
        return source == null || !source.hasFields(item.crossFilter().fields());
    }

    /** IDs of the charts in {@code layout} that are cross filter sources. */
    static List<Long> sourceIds(List<DashboardLayoutItem> layout) {
        return layout.stream().filter(i -> i.crossFilter() != null).map(DashboardLayoutItem::chartId).toList();
    }

    /** A stored spec that no longer parses has nothing to click; it must not break reading the dashboard. */
    private static Set<ChartSpec.Dimension> of(JsonNode storedSpec, LongFunction<DataType> fieldType) {
        ChartSpec spec;
        try {
            spec = ChartSpecParser.parse(storedSpec);
        } catch (ApiException e) {
            return Set.of();
        }
        return of(spec, fieldType);
    }

    /**
     * @param fieldType type of a dataset field; {@code null} when the dataset has no such field
     */
    static Set<ChartSpec.Dimension> of(ChartSpec spec, LongFunction<DataType> fieldType) {
        Set<ChartSpec.Dimension> fields = new LinkedHashSet<>();
        switch (spec) {
            case ChartSpec.Bar bar -> {
                fields.addAll(bar.dimensions());
                fields.addAll(bar.series());
            }
            case ChartSpec.Line line -> {
                fields.addAll(line.dimensions());
                fields.addAll(line.series());
            }
            case ChartSpec.Pie pie -> fields.addAll(pie.dimensions());
            case ChartSpec.Table table -> {
                if (table.mode() == TableMode.AGGREGATE) {
                    fields.addAll(table.dimensions());
                }
            }
            // Never a source; other charts still filter them.
            case ChartSpec.Kpi kpi -> {
            }
            case ChartSpec.Pivot pivot -> {
            }
        }
        fields.removeIf(d -> !isClickable(d, fieldType.apply(d.fieldId())));
        return fields;
    }

    /**
     * {@code DECIMAL} values lose digits in the browser and date-times come without fractions of a second, so neither
     * finds its rows again. The other exclusions only occur when a field changed after the chart was saved, which
     * makes the chart itself invalid.
     */
    private static boolean isClickable(ChartSpec.Dimension dimension, DataType type) {
        if (type == null) {
            return false;
        }
        return switch (type) {
            case STRING, INTEGER, BOOLEAN -> dimension.timeGrain() == null;
            case DATE -> true;
            case DATETIME -> dimension.timeGrain() != null;
            case DECIMAL, UNKNOWN -> false;
        };
    }

    private Map<Long, DataType> fieldTypes(long datasetId) {
        Map<Long, DataType> types = new HashMap<>();
        datasets.find(datasetId).ifPresent(d -> d.fields().forEach(f -> types.put(f.id(), f.dataType())));
        return types;
    }
}
