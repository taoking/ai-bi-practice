package org.aibi.report.render;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.stream.IntStream;

import org.aibi.query.result.ReportRows;
import org.aibi.report.render.AxisLayout.Placement;
import org.aibi.report.render.AxisLayout.Slot;
import org.aibi.report.render.QueryPlan.SourcePlan;
import org.aibi.report.template.Axis;
import org.aibi.report.template.ReportTemplate.Cell;

/**
 * Data of a source without a place in the report (CR-008 §5.4, 架构 §2.15.10): combinations of groups that the owners of the
 * groups do not have. They are looked for among what has been read anyway.
 *
 * @param groupKeys the groups, in the order of a level of the source
 * @param numbers   one or more combinations, each with a number per group; ascending, which is the order of the values
 */
record UnmatchedGroups(List<String> groupKeys, List<int[]> numbers) {

    /**
     * One for each finest combination of groups that repeats cells of the source and has a group of another source; those
     * with every combination shown are absent. Two blocks side by side are two.
     *
     * @param cells by ID
     * @return by the position of the cells
     */
    static List<UnmatchedGroups> of(SourcePlan source, ReportRows rows, Map<String, Cell> cells, Placement rowSlots,
            Placement columnSlots) {
        // Every bound cell has its groups in a level or, when it is a GROUP, in a finer one. So these are all of them.
        List<ReportRows.LevelRows> finest = new ArrayList<>();
        for (ReportRows.LevelRows level : rows.levels()) {
            Set<String> keys = new HashSet<>(level.groupKeys());
            if (keys.stream().anyMatch(source.linkedGroups()::contains)
                    && rows.levels().stream().noneMatch(other -> other.groupKeys().size() > keys.size()
                            && other.groupKeys().containsAll(keys))
                    && finest.stream().noneMatch(other -> keys.equals(Set.copyOf(other.groupKeys())))) {
                finest.add(level);
            }
        }
        List<UnmatchedGroups> unmatched = new ArrayList<>();
        for (ReportRows.LevelRows level : finest) {
            Set<int[]> shownRows = shown(Axis.ROWS, level.groupKeys(), cells, rowSlots);
            Set<int[]> shownColumns = shown(Axis.COLUMNS, level.groupKeys(), cells, columnSlots);
            int[] rowPositions = positions(Axis.ROWS, level.groupKeys(), cells);
            int[] columnPositions = positions(Axis.COLUMNS, level.groupKeys(), cells);
            // Sorted, and once for all rows of a detail level.
            Set<int[]> missing = new TreeSet<>(Arrays::compare);
            for (ReportRows.Row row : level.rows()) {
                if (!shownRows.contains(pick(row.numbers(), rowPositions))
                        || !shownColumns.contains(pick(row.numbers(), columnPositions))) {
                    missing.add(row.numbers());
                }
            }
            if (!missing.isEmpty()) {
                unmatched.add(new UnmatchedGroups(level.groupKeys(), List.copyOf(missing)));
            }
        }
        unmatched.sort((a, b) -> comparePositions(a.groupKeys, b.groupKeys, cells));
        return unmatched;
    }

    /**
     * The combinations the report has along an axis; only the empty one for none of the groups. Rows and columns do not
     * depend on each other, so a combination is shown when it is along both.
     */
    private static Set<int[]> shown(Axis axis, List<String> groupKeys, Map<String, Cell> cells, Placement placement) {
        Set<int[]> shown = new TreeSet<>(Arrays::compare);
        int[] positions = positions(axis, groupKeys, cells);
        if (positions.length == 0) {
            shown.add(new int[0]);
            return shown;
        }
        // The groups along an axis are the anchors of the last of them, so its copies have the numbers of all.
        for (Slot slot : placement.slots().getOrDefault(groupKeys.get(positions[positions.length - 1]), List.of())) {
            shown.add(slot.groupNumbers());
        }
        return shown;
    }

    /** Which of the groups expand along the axis. */
    private static int[] positions(Axis axis, List<String> groupKeys, Map<String, Cell> cells) {
        return IntStream.range(0, groupKeys.size())
                .filter(i -> axis.expands(cells.get(groupKeys.get(i)))).toArray();
    }

    private static int[] pick(int[] numbers, int[] positions) {
        return Arrays.stream(positions).map(position -> numbers[position]).toArray();
    }

    private static int comparePositions(List<String> one, List<String> other, Map<String, Cell> cells) {
        Comparator<Cell> byPosition = Comparator.comparingInt(Cell::row).thenComparingInt(Cell::column);
        for (int i = 0; i < Math.min(one.size(), other.size()); i++) {
            int result = byPosition.compare(cells.get(one.get(i)), cells.get(other.get(i)));
            if (result != 0) {
                return result;
            }
        }
        return Integer.compare(one.size(), other.size());
    }
}
