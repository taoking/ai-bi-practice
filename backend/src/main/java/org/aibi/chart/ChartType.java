package org.aibi.chart;

/**
 * Chart types of openapi {@code ChartType}. {@code PIE} arrives in Sprint 4 (cut tier 1); until then the spec
 * validator rejects it with 422 {@code CHART_SPEC_INVALID}.
 */
public enum ChartType {
    TABLE,
    BAR,
    LINE,
    KPI,
    PIE
}
