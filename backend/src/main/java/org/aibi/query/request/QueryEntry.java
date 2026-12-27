package org.aibi.query.request;

/** The data endpoints that go through {@code QueryService} (架构 §2.6.1); logged with every query. */
public enum QueryEntry {
    CHART_PREVIEW,
    CHART_DATA,
    DASHBOARD_CHART_DATA,
    /** The Excel file of a saved chart. */
    CHART_EXPORT,
    /** The Excel file of a chart on a dashboard. */
    DASHBOARD_CHART_EXPORT,
    DATASET_PREVIEW,
    TABLE_PREVIEW,
    FIELD_VALUES,
    DASHBOARD_FILTER_VALUES,
    SQL_DRY_RUN,
    SQL_FIELD_INFERENCE,
    /** A report's preview, and a saved one that is not published. */
    REPORT_PREVIEW,
    /** A published report. */
    REPORT_DATA,
    /** The Excel file of a published report. */
    REPORT_EXPORT,
    /** Parameter option values of a published report. */
    REPORT_PARAMETER_VALUES
}
