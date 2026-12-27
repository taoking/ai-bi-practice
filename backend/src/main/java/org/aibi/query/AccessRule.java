package org.aibi.query;

import org.aibi.query.request.QueryEntry;

/**
 * Whether a request needs the right to use its datasource (PRD US-95, 架构 §2.14.3). The public methods of
 * {@link QueryService} decide on it, the {@link QueryEntry} alone does not: running a saved chart and showing its SQL
 * have the same entry, but not the same rule.
 */
enum AccessRule {

    /** Shows the source's structure or asks something new: 403 {@code DATASOURCE_NOT_GRANTED} without the right. */
    GRANT_REQUIRED,
    /** What others have already published: open to all, but without the right, errors read as for a VIEWER. */
    PUBLISHED;

    /** The rule for running the requests of {@code entry}. No {@code default}: a new entry has to be decided on here. */
    static AccessRule toRun(QueryEntry entry) {
        return switch (entry) {
            case CHART_DATA, DASHBOARD_CHART_DATA, CHART_EXPORT, DASHBOARD_CHART_EXPORT, DASHBOARD_FILTER_VALUES,
                REPORT_DATA, REPORT_EXPORT, REPORT_PARAMETER_VALUES -> PUBLISHED;
            case CHART_PREVIEW, DATASET_PREVIEW, TABLE_PREVIEW, FIELD_VALUES, SQL_DRY_RUN, SQL_FIELD_INFERENCE,
                REPORT_PREVIEW -> GRANT_REQUIRED;
        };
    }
}
