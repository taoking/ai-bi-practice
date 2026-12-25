// Texts and the delete flow shared by the dataset list and detail pages (PRD US-30, US-72).
import { ElMessageBox } from 'element-plus'
import { isApiError } from '../../api/errors'
import type { DatasetSummary } from '../../api/types'
import { useUiStore } from '../../stores/ui'
import { handleApiError } from '../../utils/handleError'
import { extractResourceInUse } from '../../utils/references'

/** "sample.orders" for a table dataset; "SQL" for a SQL dataset (Sprint 4). */
export function sourceLabel(ds: Pick<DatasetSummary, 'kind' | 'source'>): string {
  if (ds.source) return `${ds.source.schema}.${ds.source.table}`
  return ds.kind === 'SQL' ? 'SQL' : '—'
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

export function confirmDelete(name: string): Promise<boolean> {
  return confirmed(
    ElMessageBox.confirm(`确定删除数据集「${name}」？删除后不能恢复。`, '删除数据集', {
      type: 'warning',
      confirmButtonText: '删除',
      cancelButtonText: '取消',
    }),
  )
}

/**
 * Shows why a delete failed.
 * - 409 `RESOURCE_IN_USE` (referenced by charts, dashboard filters or reports, US-72): opens the
 *   shared references dialog with clickable items (or a fallback notice when no list was returned).
 * - 404 `NOT_FOUND`: returns `'gone'` so the caller can leave or refresh.
 */
export function explainDeleteError(name: string, e: unknown): 'in-use' | 'gone' | 'other' {
  if (isApiError(e) && e.code === 'RESOURCE_IN_USE') {
    const { references, total } = extractResourceInUse(e.details)
    const count = Math.max(total, references.length)
    useUiStore().openReferences({
      title: '无法删除',
      summary:
        count > 0
          ? `「${name}」被 ${count} 个图表、仪表盘筛选器或报表引用，不能删除。`
          : `「${name}」仍被图表、仪表盘筛选器或报表引用，不能删除。`,
      hint: '先删除引用它的图表、仪表盘筛选器或报表，再删除它。',
      references,
      total,
    })
    return 'in-use'
  }
  handleApiError(e)
  return isApiError(e) && e.code === 'NOT_FOUND' ? 'gone' : 'other'
}
