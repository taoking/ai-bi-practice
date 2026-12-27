package org.aibi.export;

import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.PriorityQueue;
import java.util.TreeMap;

/** Finds the merged region of a cell without listing every position; rows must be asked in ascending order. */
final class MergeSweep {

    private final List<TabularMerge> byFirstRow;
    private int next;
    /** Regions reaching the current row, by first column; they do not overlap. */
    private final TreeMap<Integer, TabularMerge> open = new TreeMap<>();
    private final PriorityQueue<TabularMerge> byLastRow =
            new PriorityQueue<>(Comparator.comparingInt(TabularMerge::lastRow));

    MergeSweep(List<TabularMerge> merges) {
        this.byFirstRow = merges.stream().sorted(Comparator.comparingInt(TabularMerge::firstRow)).toList();
    }

    TabularMerge at(int row, int column) {
        while (next < byFirstRow.size() && byFirstRow.get(next).firstRow() <= row) {
            closeBefore(byFirstRow.get(next).firstRow());
            open.put(byFirstRow.get(next).firstColumn(), byFirstRow.get(next));
            byLastRow.add(byFirstRow.get(next));
            next++;
        }
        closeBefore(row);
        Map.Entry<Integer, TabularMerge> entry = open.floorEntry(column);
        return entry != null && entry.getValue().lastColumn() >= column ? entry.getValue() : null;
    }

    private void closeBefore(int row) {
        while (!byLastRow.isEmpty() && byLastRow.peek().lastRow() < row) {
            open.remove(byLastRow.poll().firstColumn());
        }
    }
}
