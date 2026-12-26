package org.aibi.export;

import java.util.Objects;

/**
 * A single cell in a sparse {@link TabularSheet} (架构 §2.16.1).
 *
 * @param row    1-based row coordinate within the sheet body
 * @param column 1-based column coordinate within the sheet body
 * @param value  cell value: {@code null}, {@link String}, {@link Number}, {@link Boolean}, {@link java.time.LocalDate},
 *               or {@link java.time.LocalDateTime}
 * @param style  cell display style, never {@code null}
 */
public record TabularCell(int row, int column, Object value, TabularCellStyle style) {

    public TabularCell {
        if (row < 1) {
            throw new IllegalArgumentException("row must be >= 1");
        }
        if (column < 1) {
            throw new IllegalArgumentException("column must be >= 1");
        }
        Objects.requireNonNull(style, "style");
    }
}
