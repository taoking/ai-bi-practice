package org.aibi.export;

/**
 * A 1-based inclusive merged region within a {@link TabularSheet} (架构 §2.16.1).
 * Must cover at least two cells ({@code lastRow > firstRow || lastColumn > firstColumn}).
 */
public record TabularMerge(int firstRow, int lastRow, int firstColumn, int lastColumn) {

    public TabularMerge {
        if (firstRow < 1 || firstColumn < 1) {
            throw new IllegalArgumentException("firstRow and firstColumn must be >= 1");
        }
        if (lastRow < firstRow) {
            throw new IllegalArgumentException("lastRow must be >= firstRow");
        }
        if (lastColumn < firstColumn) {
            throw new IllegalArgumentException("lastColumn must be >= firstColumn");
        }
        if (lastRow == firstRow && lastColumn == firstColumn) {
            throw new IllegalArgumentException("merged region must span at least two cells");
        }
    }

    /** Creates a merged region from a 1-based top-left cell and positive spans (at least one span >= 2). */
    public static TabularMerge ofSpan(int row, int column, int rowSpan, int columnSpan) {
        if (rowSpan < 1 || columnSpan < 1) {
            throw new IllegalArgumentException("rowSpan and columnSpan must be >= 1");
        }
        return new TabularMerge(row, row + rowSpan - 1, column, column + columnSpan - 1);
    }

    /** Returns {@code true} if this region shares at least one cell with {@code other}. */
    public boolean overlaps(TabularMerge other) {
        return this.firstRow <= other.lastRow
                && other.firstRow <= this.lastRow
                && this.firstColumn <= other.lastColumn
                && other.firstColumn <= this.lastColumn;
    }
}
