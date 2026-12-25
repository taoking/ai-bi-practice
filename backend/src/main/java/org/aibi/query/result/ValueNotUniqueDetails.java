package org.aibi.query.result;

/**
 * {@code details} of 422 {@code REPORT_DATA_INVALID} as this module knows them (openapi.yaml
 * {@code ReportDataInvalidDetails}): it has no notion of the sources of a report, so the {@code report} module adds
 * {@code sourceId}.
 *
 * @param cellId {@code key} of the {@code ReportQuery.UniqueValue}
 */
public record ValueNotUniqueDetails(String reason, String cellId) {

    public static final String REASON = "VALUE_NOT_UNIQUE";

    public ValueNotUniqueDetails(String cellId) {
        this(REASON, cellId);
    }
}
