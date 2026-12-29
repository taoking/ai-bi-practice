// Charts on a dashboard that the user may not see (PRD US-98, 按人可见范围设计 §6.1, §8.2).
import type { Dashboard, DashboardChartSummary, DashboardFilter, DashboardLayoutItem, Id } from '../../api/types'
import { filterAppliesToChart } from './filters'

/** Stands for the name, which must not be shown. */
export const HIDDEN_CHART_LABEL = '无权查看的图表'

/** Older servers leave `accessible` out: every chart could be seen then. */
export function isChartHidden(chart: Pick<DashboardChartSummary, 'accessible'> | undefined): boolean {
  return chart?.accessible === false
}

/**
 * Charts that not every user may see, among those the user may. The backend leaves `visibility` out where the user may
 * not know it.
 */
export function limitedCharts(charts: readonly DashboardChartSummary[]): DashboardChartSummary[] {
  return charts.filter((c) => !isChartHidden(c) && c.visibility !== undefined && c.visibility !== 'ALL_USERS')
}

/** What the backend sends for a chart the user may not see. */
export function hideChart({ id, ownerId, ownerName }: DashboardChartSummary): DashboardChartSummary {
  return { id, accessible: false, name: null, chartType: null, datasetId: null, ownerId, ownerName }
}

/** Without the cross filters of these charts: the user must not learn of them, and saving them is refused. */
export function dropCrossFilters(layout: readonly DashboardLayoutItem[], chartIds: ReadonlySet<Id>): DashboardLayoutItem[] {
  return layout.map((item) => (chartIds.has(item.chartId) ? { ...item, crossFilter: null } : item))
}

/** The dashboard as the backend sends it once the user may not see these charts any more. */
export function hideCharts(dashboard: Dashboard, chartIds: ReadonlySet<Id>): Dashboard {
  if (chartIds.size === 0) return dashboard
  return {
    ...dashboard,
    layout: dropCrossFilters(dashboard.layout, chartIds),
    charts: dashboard.charts.map((c) => (chartIds.has(c.id) ? hideChart(c) : c)),
  }
}

/** The filters that act on at least one chart the user may see: the others would do nothing, and have no values. */
export function filtersInUse(
  filters: readonly DashboardFilter[],
  charts: readonly DashboardChartSummary[],
): DashboardFilter[] {
  return filters.filter((f) => charts.some((c) => !isChartHidden(c) && filterAppliesToChart(f, c)))
}
