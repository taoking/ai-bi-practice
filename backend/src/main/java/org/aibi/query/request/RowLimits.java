package org.aibi.query.request;

/**
 * Default row counts of the data endpoints (PRD US-25, 架构 §2.6.1), used when the request names no limit. Every
 * limit, default or not, is at most {@code BI_QUERY_MAX_ROWS}: a spec's explicit {@code limit} above it is rejected
 * (R11), a default above it is lowered to it ({@link #capped}), and {@code QueryService} refuses an IR above it.
 */
public final class RowLimits {

    /** Detail table, bar and line charts. */
    public static final int CHART = 1000;
    /** Pie and donut charts. */
    public static final int PIE = 50;
    /** KPI cards. */
    public static final int KPI = 1;
    /** Table preview, dataset preview and SQL dry run. */
    public static final int PREVIEW = 100;
    /** Field values and dashboard filter values; {@code BI_FIELD_VALUES_LIMIT} will configure it (US-35). */
    public static final int FIELD_VALUES = 1000;

    private RowLimits() {
    }

    /**
     * The default of an entry whose default does not depend on the request. Chart entries depend on the chart
     * type ({@link #CHART}, {@link #PIE}, {@link #KPI}) and have none here; neither have reports.
     *
     * @throws IllegalArgumentException for {@code CHART_PREVIEW}, {@code CHART_DATA}, {@code DASHBOARD_CHART_DATA},
     *                                  {@code CHART_EXPORT}, {@code DASHBOARD_CHART_EXPORT}, {@code REPORT_PREVIEW},
     *                                  {@code REPORT_DATA}, {@code REPORT_EXPORT}
     */
    public static int defaultFor(QueryEntry entry) {
        return switch (entry) {
            case DATASET_PREVIEW, TABLE_PREVIEW, SQL_DRY_RUN -> PREVIEW;
            case FIELD_VALUES, DASHBOARD_FILTER_VALUES, REPORT_PARAMETER_VALUES -> FIELD_VALUES;
            // Only the result's columns are needed (架构 §2.6.1).
            case SQL_FIELD_INFERENCE -> 0;
            case CHART_PREVIEW, CHART_DATA, DASHBOARD_CHART_DATA, CHART_EXPORT, DASHBOARD_CHART_EXPORT ->
                    throw new IllegalArgumentException("the default of " + entry + " depends on the chart type");
            // Always BI_QUERY_MAX_ROWS, and never truncated (架构 §2.6.7).
            case REPORT_PREVIEW, REPORT_DATA, REPORT_EXPORT ->
                    throw new IllegalArgumentException(entry + " has no default");
        };
    }

    /** {@code rows} lowered to {@code maxRows} ({@code BI_QUERY_MAX_ROWS}) when above it. */
    public static int capped(int rows, int maxRows) {
        return Math.min(rows, maxRows);
    }
}
