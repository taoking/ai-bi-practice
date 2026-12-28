// Texts and the delete flow shared by the chart list and view pages (PRD US-51, US-72).
import { ElMessageBox } from 'element-plus'
import { isApiError } from '../../api/errors'
import type { ChartType } from '../../api/types'
import { chartTypes } from '../../charts/index'
import { useUiStore } from '../../stores/ui'
import { handleApiError } from '../../utils/handleError'
import { extractResourceInUse } from '../../utils/references'
import { isResourceNotVisible } from '../../utils/visibility'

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

/**
 * Explains why deleting a chart failed.
 * - 409 `RESOURCE_IN_USE` (referenced by dashboards, US-72): opens the shared references dialog
 *   with clickable items (or a fallback notice when no list was returned).
 * - 404 `NOT_FOUND`, or not visible any more: returns `'gone'` so the caller can refresh or leave.
 */
export function explainChartDeleteError(name: string, e: unknown): 'in-use' | 'gone' | 'other' {
  if (isApiError(e) && e.code === 'RESOURCE_IN_USE') {
    const { references, total } = extractResourceInUse(e.details)
    const count = Math.max(total, references.length)
    useUiStore().openReferences({
      title: '无法删除',
      summary:
        count > 0
          ? `「${name}」被 ${count} 个仪表盘引用，不能删除。`
          : `「${name}」仍被仪表盘引用，不能删除。`,
      hint: '请先从引用它的仪表盘中移除，再删除它。',
      references,
      total,
    })
    return 'in-use'
  }
  handleApiError(e)
  return isResourceNotVisible(e) || (isApiError(e) && e.code === 'NOT_FOUND') ? 'gone' : 'other'
}
