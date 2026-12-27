package org.aibi.export;

import java.util.Objects;

import org.aibi.common.type.DataType;

/**
 * Display style of a {@link TabularCell} (架构 §2.16.2, §2.16.3).
 *
 * @param dataType     system data type (controls default alignment and formatting)
 * @param timeGrain    optional time grain for {@code DATE}/{@code DATETIME} cells
 * @param numberFormat optional numeric format (applied only to numeric values; {@code null} means {@code AUTO})
 * @param align        optional explicit horizontal alignment ({@code null} defaults to {@code RIGHT} for numeric types
 *                     and {@code LEFT} for all other types)
 * @param fontSizePt      font size in points, {@code null} for Excel's default 11
 * @param color           text color {@code #RRGGBB}, stored in upper case; {@code null} for the default
 * @param backgroundColor {@code #RRGGBB}, stored in upper case; {@code null} for none
 * @param borders         {@code null} for none; a cell without any line is stored as {@code null} too
 */
public record TabularCellStyle(
        DataType dataType,
        TabularTimeGrain timeGrain,
        TabularNumberFormat numberFormat,
        TabularAlign align,
        boolean bold,
        boolean italic,
        Integer fontSizePt,
        String color,
        String backgroundColor,
        TabularBorders borders) {

    /** Excel's largest font size. */
    public static final int MAX_FONT_SIZE_PT = 409;

    public static final TabularCellStyle DEFAULT_STRING = new TabularCellStyle(DataType.STRING, null, null, null);
    public static final TabularCellStyle DEFAULT_INTEGER = new TabularCellStyle(DataType.INTEGER, null, null, null);
    public static final TabularCellStyle DEFAULT_DECIMAL = new TabularCellStyle(DataType.DECIMAL, null, null, null);
    public static final TabularCellStyle DEFAULT_DATE = new TabularCellStyle(DataType.DATE, null, null, null);
    public static final TabularCellStyle DEFAULT_DATETIME = new TabularCellStyle(DataType.DATETIME, null, null, null);
    public static final TabularCellStyle DEFAULT_BOOLEAN = new TabularCellStyle(DataType.BOOLEAN, null, null, null);

    public TabularCellStyle {
        Objects.requireNonNull(dataType, "dataType");
        if (fontSizePt != null && (fontSizePt < 1 || fontSizePt > MAX_FONT_SIZE_PT)) {
            throw new IllegalArgumentException("fontSizePt must be between 1 and " + MAX_FONT_SIZE_PT);
        }
        color = TabularColors.normalize(color, "color");
        backgroundColor = TabularColors.normalize(backgroundColor, "backgroundColor");
        borders = borders == null || borders.isEmpty() ? null : borders;
    }

    /** Without font, background and borders. */
    public TabularCellStyle(DataType dataType, TabularTimeGrain timeGrain, TabularNumberFormat numberFormat,
            TabularAlign align) {
        this(dataType, timeGrain, numberFormat, align, false, false, null, null, null, null);
    }

    public static TabularCellStyle of(DataType dataType) {
        return new TabularCellStyle(dataType, null, null, null);
    }

    public TabularAlign effectiveAlign() {
        if (align != null) {
            return align;
        }
        return dataType.isNumeric() ? TabularAlign.RIGHT : TabularAlign.LEFT;
    }

    public TabularNumberFormat effectiveNumberFormat() {
        return numberFormat != null ? numberFormat : TabularNumberFormat.AUTO;
    }
}
