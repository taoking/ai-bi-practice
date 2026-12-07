package org.aibi.dashboard;

/**
 * One chart card on a dashboard's 12-column grid (openapi.yaml {@code DashboardLayoutItem}, PRD US-61, 数据模型 §5.2).
 */
public record DashboardLayoutItem(long chartId, int x, int y, int w, int h) {
}
