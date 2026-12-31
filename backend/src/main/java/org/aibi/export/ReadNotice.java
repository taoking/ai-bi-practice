package org.aibi.export;

/**
 * Something of the file that was not imported or was changed. Never says what it was, only how much.
 *
 * @param count {@code null} for codes that only say that there was some
 */
public record ReadNotice(Code code, Integer count) {

    /**
     * Same names and order as {@code ReportImportNoticeCode} of the contract, which says what each means. Not here:
     * {@code SIZE_NEAR_LIMIT}, as only the caller knows the size of what it makes of the cells.
     */
    public enum Code {
        FORMULAS,
        COVERED_TEXT,
        HIDDEN_ROWS,
        HIDDEN_COLUMNS,
        OTHER_SHEETS,
        CONDITIONAL_FORMATS,
        /** This one and those up to {@link #TEXT_EFFECTS} have no count. */
        IMAGES_OR_CHARTS,
        COMMENTS,
        DATA_VALIDATIONS,
        ROW_COLUMN_STYLES,
        TEXT_EFFECTS,
        BORDER_STYLES,
        FILL_PATTERNS,
        ALIGNMENTS,
        FONT_SIZES,
        COLUMN_WIDTHS,
        NUMBER_FORMATS,
        CONTROL_CHARACTERS
    }
}
