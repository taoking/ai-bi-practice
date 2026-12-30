package org.aibi.export;

/**
 * Something of the file that was not imported or was changed. Never says what it was, only how much.
 *
 * @param count {@code null} for codes that only say that there was some
 */
public record ReadNotice(Code code, Integer count) {

    /** Same names and order as {@code ReportImportNoticeCode} of the contract; #676 adds the others. */
    public enum Code {
        HIDDEN_ROWS,
        HIDDEN_COLUMNS,
        COLUMN_WIDTHS,
        CONTROL_CHARACTERS
    }
}
