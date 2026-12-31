package org.aibi.export;

import java.util.Objects;

/**
 * An imported cell; a merged region is one cell at its top left.
 *
 * @param row        1-based, hidden rows not counted
 * @param column     1-based, hidden columns not counted
 * @param rowSpan    rows covered, hidden ones not counted; 1 for a cell that is not merged
 * @param columnSpan columns covered, hidden ones not counted
 * @param text       as Excel shows it, empty if there is none
 * @param style      always of type {@code STRING}; an alignment is set where Excel does not align like text
 */
public record ReadCell(int row, int column, int rowSpan, int columnSpan, String text, TabularCellStyle style) {

    public ReadCell {
        Objects.requireNonNull(text, "text");
        Objects.requireNonNull(style, "style");
    }
}
