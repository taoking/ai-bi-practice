package org.aibi.export;

/**
 * Time grain of a date/date-time cell for display formatting when exported to Excel (架构 §2.16.2).
 * Mirrors {@code TimeGrain} in {@code openapi.yaml} without depending on {@code org.aibi.query}.
 */
public enum TabularTimeGrain {
    DAY,
    WEEK,
    MONTH,
    QUARTER,
    YEAR
}
