package org.aibi.report.render;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;

import org.aibi.common.error.ApiException;
import org.aibi.common.error.ErrorCode;
import org.aibi.query.result.Aggregation;
import org.aibi.query.result.ReportRows;
import org.aibi.query.result.ValueNotUniqueDetails;
import org.aibi.report.render.QueryPlan.AggregateBinding;
import org.aibi.report.render.QueryPlan.DetailBinding;
import org.aibi.report.render.QueryPlan.GroupBinding;
import org.aibi.report.render.QueryPlan.SourcePlan;

/** Indexes {@link ReportRows} produced by {@code QueryService.runReport} for O(1) lookup during layout. */
final class ReportRowsData implements LayoutData {

    private static final int[] EMPTY_CHILDREN = new int[0];
    /** Instead of a value: a problem only if the report shows it. */
    private static final Object NOT_UNIQUE = new Object();

    private final Map<String, Map<IntKey, int[]>> groupChildren;
    private final Map<String, Object[]> groupValues;
    private final Map<String, Map<IntKey, List<Object[]>>> detailRows;
    private final Map<String, Map<String, Integer>> detailColumns;
    private final Map<String, Map<IntKey, Object>> aggregateValues;
    private final Map<String, Map<IntKey, Object>> uniqueValues;

    private ReportRowsData(
            Map<String, Map<IntKey, int[]>> groupChildren,
            Map<String, Object[]> groupValues,
            Map<String, Map<IntKey, List<Object[]>>> detailRows,
            Map<String, Map<String, Integer>> detailColumns,
            Map<String, Map<IntKey, Object>> aggregateValues,
            Map<String, Map<IntKey, Object>> uniqueValues) {
        this.groupChildren = groupChildren;
        this.groupValues = groupValues;
        this.detailRows = detailRows;
        this.detailColumns = detailColumns;
        this.aggregateValues = aggregateValues;
        this.uniqueValues = uniqueValues;
    }

    static ReportRowsData from(QueryPlan plan, Map<String, ReportRows> rowsBySource) {
        Map<String, Map<IntKey, int[]>> groupChildren = new HashMap<>();
        Map<String, Object[]> groupValues = new HashMap<>();
        Map<String, Map<IntKey, List<Object[]>>> detailRows = new HashMap<>();
        Map<String, Map<String, Integer>> detailColumns = new HashMap<>();
        Map<String, Map<IntKey, Object>> aggregateValues = new HashMap<>();
        Map<String, Map<IntKey, Object>> uniqueValues = new HashMap<>();

        for (SourcePlan sourcePlan : plan.sources()) {
            ReportRows rows = rowsBySource.get(sourcePlan.source().id());
            if (rows == null) {
                throw new IllegalArgumentException("Missing ReportRows for source " + sourcePlan.source().id());
            }
            // Not those of the groups it is only linked to: their owner says what is shown.
            sourcePlan.groupBindings().keySet().forEach(id -> groupValues.put(id, rows.groupValues().get(id)));

            for (Map.Entry<String, GroupBinding> entry : sourcePlan.groupBindings().entrySet()) {
                String groupCellId = entry.getKey();
                GroupBinding binding = entry.getValue();
                ReportRows.LevelRows levelRows = rows.levels().get(binding.levelIndex());
                Map<IntKey, TreeSet<Integer>> sets = new HashMap<>();
                for (ReportRows.Row r : levelRows.rows()) {
                    int[] nums = r.numbers();
                    int[] parent = new int[binding.parentPositions().length];
                    for (int p = 0; p < parent.length; p++) {
                        parent[p] = nums[binding.parentPositions()[p]];
                    }
                    sets.computeIfAbsent(new IntKey(parent), ignored -> new TreeSet<>())
                            .add(nums[binding.selfPosition()]);
                }
                Map<IntKey, int[]> indexed = new HashMap<>(sets.size() * 2);
                for (Map.Entry<IntKey, TreeSet<Integer>> e : sets.entrySet()) {
                    int[] arr = new int[e.getValue().size()];
                    int idx = 0;
                    for (int n : e.getValue()) {
                        arr[idx++] = n;
                    }
                    indexed.put(e.getKey(), arr);
                }
                groupChildren.put(groupCellId, indexed);
            }

            for (Map.Entry<String, DetailBinding> entry : sourcePlan.detailBindings().entrySet()) {
                String detailCellId = entry.getKey();
                DetailBinding binding = entry.getValue();
                ReportRows.LevelRows levelRows = rows.levels().get(binding.levelIndex());
                Map<IntKey, List<Object[]>> byParent = new HashMap<>();
                for (ReportRows.Row r : levelRows.rows()) {
                    byParent.computeIfAbsent(new IntKey(r.numbers()), ignored -> new ArrayList<>()).add(r.values());
                }
                detailRows.put(detailCellId, byParent);
                detailColumns.put(detailCellId, binding.columnIndexByCellId());
            }

            for (Map.Entry<String, AggregateBinding> entry : sourcePlan.aggregateBindings().entrySet()) {
                String aggCellId = entry.getKey();
                AggregateBinding binding = entry.getValue();
                ReportRows.LevelRows levelRows = rows.levels().get(binding.levelIndex());
                Map<IntKey, Object> byKey = new HashMap<>(levelRows.rows().size() * 2);
                for (ReportRows.Row r : levelRows.rows()) {
                    byKey.put(new IntKey(r.numbers()), r.values()[binding.measureIndex()]);
                }
                aggregateValues.put(aggCellId, byKey);
            }

            for (Map.Entry<String, Integer> entry : sourcePlan.uniqueValueLevels().entrySet()) {
                String valueCellId = entry.getKey();
                ReportRows.LevelRows levelRows = rows.levels().get(entry.getValue());
                Map<IntKey, Object> byKey = new HashMap<>(levelRows.rows().size() * 2);
                for (ReportRows.Row r : levelRows.rows()) {
                    byKey.put(new IntKey(r.numbers()), r.notUnique() ? NOT_UNIQUE : r.values()[0]);
                }
                uniqueValues.put(valueCellId, byKey);
            }
        }

        return new ReportRowsData(groupChildren, groupValues, detailRows, detailColumns, aggregateValues,
                uniqueValues);
    }

    @Override
    public int[] groupChildren(String groupCellId, int[] parentGroupNumbers) {
        Map<IntKey, int[]> map = groupChildren.get(groupCellId);
        if (map == null) {
            return EMPTY_CHILDREN;
        }
        return map.getOrDefault(new IntKey(parentGroupNumbers), EMPTY_CHILDREN);
    }

    @Override
    public Object groupValue(String groupCellId, int groupNumber) {
        Object[] values = groupValues.get(groupCellId);
        if (values == null || groupNumber < 1 || groupNumber > values.length) {
            throw new IllegalStateException("Missing group value for " + groupCellId + " #" + groupNumber);
        }
        return values[groupNumber - 1];
    }

    @Override
    public List<Object[]> detailRows(String detailCellId, int[] parentGroupNumbers) {
        Map<IntKey, List<Object[]>> map = detailRows.get(detailCellId);
        if (map == null) {
            return List.of();
        }
        return map.getOrDefault(new IntKey(parentGroupNumbers), List.of());
    }

    @Override
    public Object detailColumnValue(String detailCellId, Object[] detailRow, String cellId) {
        Integer idx = detailColumns.get(detailCellId).get(cellId);
        if (idx == null) {
            throw new IllegalStateException("Missing detail column " + cellId + " under " + detailCellId);
        }
        return detailRow[idx];
    }

    @Override
    public Object aggregateValue(String aggCellId, Aggregation aggregation, int[] groupNumbers) {
        Map<IntKey, Object> map = aggregateValues.get(aggCellId);
        IntKey key = new IntKey(groupNumbers);
        if (map != null && map.containsKey(key)) {
            return map.get(key);
        }
        return aggregation == Aggregation.COUNT || aggregation == Aggregation.COUNT_DISTINCT ? 0L : null;
    }

    @Override
    public Object uniqueValue(String valueCellId, int[] groupNumbers) {
        Map<IntKey, Object> map = uniqueValues.get(valueCellId);
        Object value = map == null ? null : map.get(new IntKey(groupNumbers));
        if (value == NOT_UNIQUE) {
            throw new ApiException(ErrorCode.REPORT_DATA_INVALID, null, new ValueNotUniqueDetails(valueCellId));
        }
        return value;
    }

    private record IntKey(int[] values) {

        @Override
        public boolean equals(Object o) {
            return o instanceof IntKey other && Arrays.equals(values, other.values);
        }

        @Override
        public int hashCode() {
            return Arrays.hashCode(values);
        }
    }
}
