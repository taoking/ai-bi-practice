package org.aibi.export;

import java.util.Arrays;
import java.util.Comparator;
import java.util.List;

/**
 * Tells whether a cell is in one of the ranges that array formulas and data tables fill; rows must be asked in
 * ascending order.
 *
 * <p>A file can have hundreds of thousands of ranges, of any size and overlapping. A range costs some 30 steps and a
 * question 15, whatever their number and size.
 */
final class FormulaRanges {

    private static final int COLUMNS = TabularSheet.MAX_EXCEL_COLUMNS;

    private final CellRange[] byFirstRow;
    private int next;
    /**
     * Segment tree over the columns: the last row of the ranges seen so far that cover all columns below a node. Ranges
     * that have ended need not be taken out, as the rows asked for are then greater.
     */
    private final int[] lastRows = new int[2 * COLUMNS];

    FormulaRanges(List<CellRange> ranges) {
        this.byFirstRow = ranges.toArray(CellRange[]::new);
        Arrays.sort(byFirstRow, Comparator.comparingInt(CellRange::firstRow));
    }

    boolean contain(int row, int column) {
        while (next < byFirstRow.length && byFirstRow[next].firstRow() <= row) {
            add(byFirstRow[next++]);
        }
        for (int node = COLUMNS + column - 1; node > 0; node /= 2) {
            if (lastRows[node] >= row) {
                return true;
            }
        }
        return false;
    }

    private void add(CellRange range) {
        int from = COLUMNS + range.firstColumn() - 1;
        int to = COLUMNS + range.lastColumn();
        while (from < to) {
            if (from % 2 == 1) {
                lastRows[from] = Math.max(lastRows[from], range.lastRow());
                from++;
            }
            if (to % 2 == 1) {
                to--;
                lastRows[to] = Math.max(lastRows[to], range.lastRow());
            }
            from /= 2;
            to /= 2;
        }
    }
}
