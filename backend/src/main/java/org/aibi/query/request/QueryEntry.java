package org.aibi.query.request;

/** The data endpoints that go through {@code QueryService} (架构 §2.6.1); logged with every query. */
public enum QueryEntry {
    CHART_PREVIEW,
    CHART_DATA,
    DASHBOARD_CHART_DATA,
    DATASET_PREVIEW,
    TABLE_PREVIEW,
    FIELD_VALUES,
    DASHBOARD_FILTER_VALUES,
    SQL_DRY_RUN,
    SQL_FIELD_INFERENCE
}
