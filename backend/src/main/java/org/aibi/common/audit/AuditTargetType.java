package org.aibi.common.audit;

/** The type of the object an action was done to, same values as {@code AuditTargetType} in openapi.yaml. */
public enum AuditTargetType {
    USER,
    DATASOURCE,
    DATASET,
    CHART,
    DASHBOARD,
    REPORT
}
