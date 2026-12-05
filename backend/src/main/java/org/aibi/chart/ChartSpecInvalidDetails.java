package org.aibi.chart;

/**
 * {@code details} of 422 {@code CHART_SPEC_INVALID} (openapi {@code ChartSpecInvalidDetails}).
 *
 * @param path   JSON path relative to the spec root (e.g. {@code datasetId}, {@code measures[0].aggregation}), empty
 *               string for root-level errors
 * @param reason reason code from openapi {@code ChartSpecErrorReason}
 */
record ChartSpecInvalidDetails(String path, String reason) {

    static final String SPEC_VERSION_UNSUPPORTED = "SPEC_VERSION_UNSUPPORTED";
    static final String INVALID_STRUCTURE = "INVALID_STRUCTURE";
    static final String DATASET_NOT_FOUND = "DATASET_NOT_FOUND";
    static final String FIELD_NOT_FOUND = "FIELD_NOT_FOUND";
}
