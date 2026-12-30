package org.aibi.export;

/**
 * The worksheet has more than {@link ReadLimits} allows.
 *
 * <p>Row and column are the 1-based position in the file, hidden ones counted, of the cell that was too much (of a
 * merged region its top left).
 */
public final class SheetTooLargeException extends RuntimeException {

    /** Cells and merges are apart because the contract words them differently. */
    public enum Limit {
        ROWS,
        COLUMNS,
        CELLS,
        MERGES,
        TOTAL_TEXT
    }

    private final Limit limit;
    private final int max;
    private final Integer row;
    private final Integer column;

    SheetTooLargeException(Limit limit, int max, Integer row, Integer column) {
        super("Worksheet exceeds the limit " + limit + " of " + max);
        this.limit = limit;
        this.max = max;
        this.row = row;
        this.column = column;
    }

    public Limit limit() {
        return limit;
    }

    public int max() {
        return max;
    }

    /** {@code null} for {@link Limit#TOTAL_TEXT}. */
    public Integer row() {
        return row;
    }

    /** {@code null} for {@link Limit#TOTAL_TEXT}. */
    public Integer column() {
        return column;
    }
}
