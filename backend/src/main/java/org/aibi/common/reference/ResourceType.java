package org.aibi.common.reference;

/**
 * The type of a referrer, same values as openapi {@code ResourceType}. The declaration order is the order of
 * {@code details.references} (数据模型 §6). Not to be confused with {@code common.error.NotFoundDetails.ResourceType}.
 */
public enum ResourceType {
    DATASOURCE,
    DATASET,
    CHART,
    DASHBOARD,
    REPORT
}
