package org.aibi.common.error;

/** {@code details} of {@code NOT_FOUND} (openapi.yaml {@code NotFoundDetails}). */
public record NotFoundDetails(ResourceType resourceType) {

    /** {@code API} means a path that matches no endpoint; {@code TABLE} a table missing from synced metadata. */
    public enum ResourceType {
        API, USER, DATASOURCE, TABLE, DATASET, DATASET_FIELD, CHART, DASHBOARD, DASHBOARD_FILTER, REPORT,
        REPORT_PARAMETER
    }

    public static final NotFoundDetails API = new NotFoundDetails(ResourceType.API);
}
