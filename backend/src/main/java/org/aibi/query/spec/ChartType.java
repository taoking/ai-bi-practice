package org.aibi.query.spec;

/** Chart types of {@code ChartType} in openapi.yaml (US-40). {@code PIVOT} is not enabled yet (CR-006). */
public enum ChartType {
    TABLE,
    BAR,
    LINE,
    KPI,
    PIE,
    PIVOT
}
