package org.aibi.dashboard;

/**
 * One chart card on a dashboard's 12-column grid as stored in {@code dashboard.layout} (PRD US-61, 数据模型 §5.2). The
 * response adds {@code crossFilter} ({@link DashboardResponse.LayoutItem}), which is not stored yet (CR-006).
 */
public record DashboardLayoutItem(long chartId, int x, int y, int w, int h) {
}
