package org.aibi.export;

/** A 1-based position written like {@code C5}. */
record CellRef(int row, int column) {

    /** Without {@code $}; anything else, or a position Excel does not have, means the file is corrupted. */
    static CellRef parse(String text) {
        int column = 0;
        int i = 0;
        for (; i < text.length() && text.charAt(i) >= 'A' && text.charAt(i) <= 'Z'; i++) {
            column = column * 26 + text.charAt(i) - 'A' + 1;
            if (column > TabularSheet.MAX_EXCEL_COLUMNS) {
                throw SheetUnreadableException.corrupted();
            }
        }
        if (column == 0) {
            throw SheetUnreadableException.corrupted();
        }
        return new CellRef(XmlHandler.parseIndex(text.substring(i), TabularSheet.MAX_EXCEL_ROWS), column);
    }
}
