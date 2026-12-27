package org.aibi.common.audit;

/**
 * Audited actions, same values and order as {@code AuditAction} in openapi.yaml. {@code AuditLog.details} there says
 * when each one is written and with which keys. Actions may be added, but existing ones must keep their meaning.
 */
public enum AuditAction {
    LOGIN_SUCCEEDED,
    LOGIN_FAILED,
    LOGOUT,
    USER_CREATED,
    USER_UPDATED,
    USER_ROLE_CHANGED,
    USER_PASSWORD_RESET,
    USER_ENABLED,
    USER_DISABLED,
    USER_DELETED,
    DATASOURCE_CREATED,
    DATASOURCE_UPDATED,
    DATASOURCE_WRITE_RISK_ACKNOWLEDGED,
    DATASOURCE_ACCESS_CHANGED,
    DATASOURCE_DELETED,
    DATASOURCE_SYNC_STARTED,
    DATASOURCE_SYNC_FINISHED,
    DATASET_CREATED,
    DATASET_UPDATED,
    DATASET_SQL_UPDATED,
    DATASET_DELETED,
    CHART_CREATED,
    CHART_UPDATED,
    CHART_EXPORTED,
    CHART_DELETED,
    DASHBOARD_CREATED,
    DASHBOARD_UPDATED,
    DASHBOARD_DELETED,
    REPORT_CREATED,
    REPORT_UPDATED,
    REPORT_PUBLISHED,
    REPORT_UNPUBLISHED,
    REPORT_EXPORTED,
    REPORT_DELETED,
    AUDIT_PURGED
}
