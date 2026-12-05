// Texts and the delete flow shared by the chart list and view pages (PRD US-51, US-72).
import { ElMessageBox } from 'element-plus'
import { isApiError } from '../../api/errors'
import type { ChartType, ResourceInUseDetails } from '../../api/types'
import { chartTypes } from '../../charts/index'
import { handleApiError } from '../../utils/handleError'

/** Display label of a chart type from the registry (US-41); falls back to the code if unregistered. */
export function chartTypeLabel(type: ChartType): string {
  return chartTypes.has(type) ? chartTypes.get(type).label : type
}

/** ElMessageBox rejects with 'cancel' / 'close' when dismissed. */
async function confirmed(box: Promise<unknown>): Promise<boolean> {
  try {
    await box
    return true
  } catch {
    return false
  }
}

export function confirmDeleteChart(name: string): Promise<boolean> {
  return confirmed(
    ElMessageBox.confirm(`确定删除图表「${name}」？删除后不能恢复。`, '删除图表', {
      type: 'warning',
      confirmButtonText: '删除',
      cancelButtonText: '取消',
    }),
  )
}

function inUseDetails(details: unknown): { total: number; names: string[] } {
  const d = details as Partial<ResourceInUseDetails> | undefined
  const total = typeof d?.total === 'number' ? d.total : 0
  const names = Array.isArray(d?.references)
    ? d.references.map((r) => r.name).filter((n): n is string => typeof n === 'string' && n.length > 0)
    : []
  return { total, names }
}

/**
 * Explains why deleting a chart failed.
 * - 409 `RESOURCE_IN_USE` (referenced by dashboards, US-72): alerts the user, naming the
 *   referencing dashboards when provided (Sprint 4+) or explaining the block (Sprint 3 FK).
 * - 404 `NOT_FOUND`: returns `'gone'` so the caller can refresh or leave.
 */
export function explainChartDeleteError(name: string, e: unknown): 'in-use' | 'gone' | 'other' {
  if (isApiError(e) && e.code === 'RESOURCE_IN_USE') {
    const { total, names } = inUseDetails(e.details)
    const count = total || names.length
    const used = count > 0 ? `被 ${count} 个仪表盘引用` : '仍被仪表盘引用'
    const refText = names.length > 0 ? `（${names.slice(0, 5).join('、')}${names.length > 5 ? ' 等' : ''}）` : ''
    void confirmed(
      ElMessageBox.alert(`「${name}」${used}${refText}，不能删除。请先从引用它的仪表盘中移除，再删除它。`, '无法删除', {
        type: 'warning',
        confirmButtonText: '知道了',
      }),
    )
    return 'in-use'
  }
  handleApiError(e)
  return isApiError(e) && e.code === 'NOT_FOUND' ? 'gone' : 'other'
}
