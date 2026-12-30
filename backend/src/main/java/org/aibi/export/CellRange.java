package org.aibi.export;

/** A 1-based inclusive range written like {@code A1:C5}, or {@code C5} for a single cell. */
record CellRange(int firstRow, int lastRow, int firstColumn, int lastColumn) {

    /** Anything else, or a range from the end to the start, means the file is corrupted. */
    static CellRange parse(String text) {
        int colon = text.indexOf(':');
        CellRef first = CellRef.parse(colon < 0 ? text : text.substring(0, colon));
        CellRef last = colon < 0 ? first : CellRef.parse(text.substring(colon + 1));
        if (last.row() < first.row() || last.column() < first.column()) {
            throw SheetUnreadableException.corrupted();
        }
        return new CellRange(first.row(), last.row(), first.column(), last.column());
    }

    boolean isSingleCell() {
        return firstRow == lastRow && firstColumn == lastColumn;
    }
}
