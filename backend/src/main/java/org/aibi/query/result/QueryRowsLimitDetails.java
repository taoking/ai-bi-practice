package org.aibi.query.result;

/**
 * {@code details} of 422 {@code REPORT_TOO_LARGE} as this module knows them (openapi.yaml {@code ReportTooLargeDetails}): a
 * query has more than {@code max} rows. The {@code report} module adds {@code sourceId}.
 *
 * @param max {@code BI_QUERY_MAX_ROWS}
 */
public record QueryRowsLimitDetails(String limit, int max) {

    public static final String LIMIT = "QUERY_ROWS";

    public QueryRowsLimitDetails(int max) {
        this(LIMIT, max);
    }
}
