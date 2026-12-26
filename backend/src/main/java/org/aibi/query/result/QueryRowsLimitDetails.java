package org.aibi.query.result;

import com.fasterxml.jackson.annotation.JsonInclude;

/**
 * {@code details} of 422 {@code REPORT_TOO_LARGE} as this module knows them (openapi.yaml {@code ReportTooLargeDetails}): a
 * query has more than {@code max} rows. The {@code report} module adds {@code sourceId}.
 *
 * @param max       {@code BI_QUERY_MAX_ROWS}
 * @param sourceKey key of the source in {@code ReportSourcesQuery}; {@code null} (left out) for a single
 *                  {@code ReportQuery}
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record QueryRowsLimitDetails(String limit, int max, String sourceKey) {

    public static final String LIMIT = "QUERY_ROWS";

    public QueryRowsLimitDetails(int max) {
        this(LIMIT, max, null);
    }
}
