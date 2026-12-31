package org.aibi.export;

/**
 * The file cannot be imported at all. Has no cause and no text of the parser, which would quote the file.
 *
 * <p>Row and column are 1-based positions in the file, hidden ones counted; only
 * {@link Reason#NUMBER_FORMAT_TOO_LONG} and {@link Reason#CELL_TEXT_TOO_LONG} have them.
 */
public final class SheetUnreadableException extends RuntimeException {

    /** Same names as {@code ReportImportInvalidReason} of the contract. */
    public enum Reason {
        NOT_XLSX,
        ENCRYPTED,
        XLSB,
        MACRO,
        STRICT_OPEN_XML,
        CORRUPTED,
        UNPACKED_TOO_LARGE,
        NUMBER_FORMAT_TOO_LONG,
        CELL_TEXT_TOO_LONG,
        NO_CONTENT,
        TOO_COMPLEX
    }

    private final Reason reason;
    private final Integer row;
    private final Integer column;

    SheetUnreadableException(Reason reason) {
        this(reason, null, null);
    }

    SheetUnreadableException(Reason reason, Integer row, Integer column) {
        super("Workbook cannot be read: " + reason);
        this.reason = reason;
        this.row = row;
        this.column = column;
    }

    static SheetUnreadableException corrupted() {
        return new SheetUnreadableException(Reason.CORRUPTED);
    }

    public Reason reason() {
        return reason;
    }

    /** {@code null} if the reason has no position. */
    public Integer row() {
        return row;
    }

    /** {@code null} if the reason has no position. */
    public Integer column() {
        return column;
    }
}
