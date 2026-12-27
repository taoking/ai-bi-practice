package org.aibi.chart.file;

import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.aibi.query.result.ColumnKind;
import org.aibi.query.result.PivotTotals;
import org.aibi.query.result.QueryResult;
import org.aibi.query.result.ResultColumn;

/**
 * Like render.ts and pivotLines.ts without pagination. The query normalizes the spelling of each
 * dimension across levels. Prefixes of different lengths identify different subtotal levels.
 */
final class PivotGrid {

    private final ChartTable table;
    private final List<ResultColumn> dimensions;
    private final List<ResultColumn> series;
    private final List<ResultColumn> measures;
    private final List<List<Object>> columns;
    private final Map<List<Object>, Integer> positions = new HashMap<>();
    private final Map<List<Object>, Map<Integer, List<Object>>> lines = new LinkedHashMap<>();
    private final Map<List<Object>, List<Object>> totals = new HashMap<>();
    private final Set<Integer> subtotalLevels = new HashSet<>();
    private final Set<Integer> cutLevels = new HashSet<>();
    private final boolean rowTotals;
    private int row;

    PivotGrid(ChartTable table, QueryResult result) {
        this.table = table;
        dimensions = fields(result, ColumnKind.DIMENSION);
        series = fields(result, ColumnKind.SERIES);
        measures = fields(result, ColumnKind.MEASURE);
        boolean split = !series.isEmpty();
        columns = split ? result.totals().stream().filter(t -> t.rowDimensionCount() == 0 && t.bySeries())
                .findFirst().orElseThrow().rows().stream().map(r -> r.subList(0, series.size())).toList()
                : List.of(List.of());
        for (int i = 0; i < columns.size(); i++) {
            positions.put(columns.get(i), i);
        }

        index(result.rows(), dimensions.size());
        for (PivotTotals level : result.totals()) {
            int depth = level.rowDimensionCount();
            if (split && !level.bySeries()) {
                for (List<Object> values : level.rows()) {
                    totals.put(values.subList(0, depth), values.subList(depth, values.size()));
                }
            } else {
                index(level.rows(), depth);
                if (depth > 0) {
                    subtotalLevels.add(depth);
                    // If the query discarded unseen groups, the last visible group is complete.
                    if (level.truncated() && level.rows().size() >= result.limit()) {
                        cutLevels.add(depth);
                    }
                }
            }
        }
        rowTotals = split && result.totals().stream()
                .anyMatch(t -> !t.bySeries() && t.rowDimensionCount() == dimensions.size());
    }

    private static List<ResultColumn> fields(QueryResult result, ColumnKind kind) {
        return result.columns().stream().filter(field -> field.kind() == kind).toList();
    }

    private void index(List<List<Object>> values, int depth) {
        int start = depth + series.size();
        for (List<Object> tuple : values) {
            int position = positions.get(tuple.subList(depth, start));
            lines.computeIfAbsent(tuple.subList(0, depth), key -> new HashMap<>())
                    .put(position, tuple.subList(start, tuple.size()));
        }
    }

    void write(boolean showColumnTotals) {
        int width = startOf(columns.size() + (rowTotals ? 1 : 0)) - 1;
        headers(width);
        List<List<Object>> keys = lines.keySet().stream().filter(k -> k.size() == dimensions.size()).toList();
        writeGroups(keys, 0, keys.size(), 0);
        if (showColumnTotals && lines.containsKey(List.of())) {
            table.text(row, 1, "总计", true);
            table.merge(row, 1, 1, dimensions.size());
            writeLine(List.of(), true);
        }
        table.size(row - 1, width);
    }

    private int startOf(int position) {
        return dimensions.size() + 1 + position * measures.size();
    }

    private void headers(int width) {
        for (int d = 0; d < series.size(); d++) {
            ResultColumn field = series.get(d);
            table.header(d + 1, 1, field);
            table.merge(d + 1, 1, 1, dimensions.size());
            for (int i = 0; i < columns.size();) {
                int end = endOfGroup(columns, i, columns.size(), d);
                group(d + 1, startOf(i), field, columns.get(i).get(d), true);
                table.merge(d + 1, startOf(i), 1, (end - i) * measures.size());
                i = end;
            }
        }
        if (rowTotals) {
            table.text(1, startOf(columns.size()), "总计", true);
            table.merge(1, startOf(columns.size()), series.size(), measures.size());
        }
        row = series.size() + 1;
        for (int i = 0; i < dimensions.size(); i++) {
            table.header(row, i + 1, dimensions.get(i));
        }
        for (int c = dimensions.size(); c < width; c++) {
            table.header(row, c + 1, measures.get((c - dimensions.size()) % measures.size()));
        }
        row++;
    }

    /** The same inner name under different parents starts a new group. */
    private static int endOfGroup(List<List<Object>> keys, int start, int limit, int d) {
        int end = start + 1;
        while (end < limit && keys.get(start).subList(0, d + 1).equals(keys.get(end).subList(0, d + 1))) {
            end++;
        }
        return end;
    }

    private void group(int r, int c, ResultColumn field, Object value, boolean bold) {
        if (value == null) {
            table.text(r, c, "—", bold);
        } else {
            table.value(r, c, field, value, bold);
        }
    }

    /** Close a vertical merge after inner subtotals, before this group's own subtotal. */
    private void writeGroups(List<List<Object>> keys, int from, int limit, int d) {
        ResultColumn field = dimensions.get(d);
        for (int i = from; i < limit;) {
            int end = endOfGroup(keys, i, limit, d);
            int first = row;
            List<Object> key = keys.get(i);
            group(row, d + 1, field, key.get(d), false);
            if (d + 1 == dimensions.size()) {
                writeLine(key, false);
            } else {
                writeGroups(keys, i, end, d + 1);
                table.merge(first, d + 1, row - first, 1);
                if (subtotalLevels.contains(d + 1)) {
                    table.text(row, d + 1, ChartTable.groupName(field, key.get(d)) + " 小计", true);
                    table.merge(row, d + 1, 1, dimensions.size() - d);
                    List<Object> prefix = key.subList(0, d + 1);
                    markMissing(prefix, keys, i, end);
                    writeLine(prefix, true);
                }
            }
            i = end;
        }
    }

    /** Missing shown cells and the unknown tail of the last cut group are distinct from empty intersections. */
    private void markMissing(List<Object> prefix, List<List<Object>> keys, int from, int end) {
        Map<Integer, List<Object>> cells = lines.computeIfAbsent(prefix, unused -> new HashMap<>());
        if (end == keys.size() && cutLevels.contains(prefix.size())) {
            int last = cells.keySet().stream().mapToInt(Integer::intValue).max().orElse(-1);
            for (int c = last + 1; c < columns.size(); c++) {
                cells.put(c, null);
            }
        }
        for (int i = from; i < end; i++) {
            for (int c : lines.get(keys.get(i)).keySet()) {
                cells.putIfAbsent(c, null);
            }
        }
    }

    private void writeLine(List<Object> key, boolean bold) {
        lines.get(key).forEach((position, values) -> writeMeasures(startOf(position), values, bold));
        if (rowTotals && (!key.isEmpty() || totals.containsKey(key))) {
            writeMeasures(startOf(columns.size()), totals.get(key), true);
        }
        row++;
    }

    private void writeMeasures(int column, List<Object> values, boolean bold) {
        for (int m = 0; m < measures.size(); m++) {
            if (values == null) {
                table.text(row, column + m, "未返回", bold);
            } else {
                table.value(row, column + m, measures.get(m), values.get(m), bold);
            }
        }
    }
}
