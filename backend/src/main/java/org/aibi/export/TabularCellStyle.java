package org.aibi.export;

import java.util.Objects;

import org.aibi.common.type.DataType;

/**
 * Display style of a {@link TabularCell} (架构 §2.16.2).
 *
 * @param dataType     system data type (controls default alignment and formatting)
 * @param timeGrain    optional time grain for {@code DATE}/{@code DATETIME} cells
 * @param numberFormat optional numeric format (applied only to numeric values; {@code null} means {@code AUTO})
 * @param align        optional explicit horizontal alignment ({@code null} defaults to {@code RIGHT} for numeric types
 *                     and {@code LEFT} for all other types)
 */
public record TabularCellStyle(
        DataType dataType,
        TabularTimeGrain timeGrain,
        TabularNumberFormat numberFormat,
        TabularAlign align) {

    public static final TabularCellStyle DEFAULT_STRING = new TabularCellStyle(DataType.STRING, null, null, null);
    public static final TabularCellStyle DEFAULT_INTEGER = new TabularCellStyle(DataType.INTEGER, null, null, null);
    public static final TabularCellStyle DEFAULT_DECIMAL = new TabularCellStyle(DataType.DECIMAL, null, null, null);
    public static final TabularCellStyle DEFAULT_DATE = new TabularCellStyle(DataType.DATE, null, null, null);
    public static final TabularCellStyle DEFAULT_DATETIME = new TabularCellStyle(DataType.DATETIME, null, null, null);
    public static final TabularCellStyle DEFAULT_BOOLEAN = new TabularCellStyle(DataType.BOOLEAN, null, null, null);

    public TabularCellStyle {
        Objects.requireNonNull(dataType, "dataType");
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
