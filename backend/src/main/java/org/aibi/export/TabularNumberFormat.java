package org.aibi.export;

import java.util.Objects;

/**
 * Numeric display format for Excel export (架构 §2.16.2, openapi {@code ReportNumberFormat}).
 * Only applies to numeric cells written as {@code CellType.NUMERIC}; non-numeric cells ignore it.
 *
 * @param type     format type ({@code AUTO}, {@code INTEGER}, {@code DECIMAL}, {@code PERCENT})
 * @param decimals decimal places ({@code 0..8}); defaults to {@code 2} for {@code DECIMAL} and {@code 1} for
 *                 {@code PERCENT}; ignored for {@code AUTO} and {@code INTEGER}
 * @param grouping whether to show thousands separators; defaults to {@code true} for {@code INTEGER} and
 *                 {@code DECIMAL}; ignored for {@code AUTO} and {@code PERCENT}
 */
public record TabularNumberFormat(Type type, Integer decimals, Boolean grouping) {

    public static final int MAX_DECIMALS = 8;
    public static final int DEFAULT_DECIMAL_PLACES = 2;
    public static final int DEFAULT_PERCENT_PLACES = 1;

    public static final TabularNumberFormat AUTO = new TabularNumberFormat(Type.AUTO, null, null);

    public enum Type {
        AUTO,
        INTEGER,
        DECIMAL,
        PERCENT
    }

    public TabularNumberFormat {
        Objects.requireNonNull(type, "type");
        if (decimals != null && (decimals < 0 || decimals > MAX_DECIMALS)) {
            throw new IllegalArgumentException("decimals must be between 0 and " + MAX_DECIMALS);
        }
    }

    public static TabularNumberFormat auto() {
        return AUTO;
    }

    public static TabularNumberFormat integer(boolean grouping) {
        return new TabularNumberFormat(Type.INTEGER, null, grouping);
    }

    public static TabularNumberFormat decimal(int decimals, boolean grouping) {
        return new TabularNumberFormat(Type.DECIMAL, decimals, grouping);
    }

    public static TabularNumberFormat percent(int decimals) {
        return new TabularNumberFormat(Type.PERCENT, decimals, null);
    }

    /** Maps this format to an Excel OOXML format string (架构 §2.16.2 item 4). */
    public String toExcelFormatString() {
        boolean useGrouping = grouping == null || grouping;
        return switch (type) {
            case AUTO -> "General";
            case INTEGER -> useGrouping ? "#,##0" : "0";
            case DECIMAL -> {
                int places = decimals == null ? DEFAULT_DECIMAL_PLACES : decimals;
                if (places == 0) {
                    yield useGrouping ? "#,##0" : "0";
                }
                yield (useGrouping ? "#,##0." : "0.") + "0".repeat(places);
            }
            case PERCENT -> {
                int places = decimals == null ? DEFAULT_PERCENT_PLACES : decimals;
                yield places == 0 ? "0%" : "0." + "0".repeat(places) + "%";
            }
        };
    }
}
