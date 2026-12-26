package org.aibi.export;

/**
 * Thrown before workbook creation when any cell's text length exceeds Excel's hard limit of 32,767 UTF-16 code units
 * (CR-008 §6.3 case 1, 架构 §2.16.2).
 *
 * <p>Callers in business modules (such as {@code report}) translate this into their contract error (e.g. 422
 * {@code REPORT_TOO_LARGE} with {@code limit = CELL_TEXT_LENGTH}, {@code max = 32767}, {@code row}, {@code column}).
 */
public final class CellTextTooLongException extends RuntimeException {

    private final int row;
    private final int column;
    private final long length;
    private final int maxLength;

    public CellTextTooLongException(int row, int column, long length, int maxLength) {
        super("Cell (" + row + ", " + column + ") text length " + length + " exceeds Excel limit of " + maxLength);
        this.row = row;
        this.column = column;
        this.length = length;
        this.maxLength = maxLength;
    }

    /** 1-based row number in the exported sheet. */
    public int row() {
        return row;
    }

    /** 1-based column number in the exported sheet. */
    public int column() {
        return column;
    }

    /** Actual text length (UTF-16 code units). */
    public long length() {
        return length;
    }

    /** Maximum permitted text length ({@value ExcelExporter#MAX_CELL_TEXT_LENGTH}). */
    public int maxLength() {
        return maxLength;
    }
}
