// Texts and the delete flow shared by the dataset list and detail pages (PRD US-30, US-72).
import { ElMessageBox } from 'element-plus'
import { isApiError } from '../../api/errors'
import type { DatasetSummary, ResourceInUseDetails } from '../../api/types'
import { handleApiError } from '../../utils/handleError'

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

function inUseCount(details: unknown): number {
  const d = details as Partial<ResourceInUseDetails> | undefined
  return typeof d?.total === 'number' ? d.total : 0
}

/**
 * Shows why a delete failed. 409 `RESOURCE_IN_USE` (charts or dashboard filters use it): Sprint 3
 * has no reference list yet (US-72, from the foreign key), so it says what to do. Returns `gone`
 * for 404 (someone deleted it first) so the caller can leave or refresh.
 */
export function explainDeleteError(name: string, e: unknown): 'in-use' | 'gone' | 'other' {
  if (isApiError(e) && e.code === 'RESOURCE_IN_USE') {
    const count = inUseCount(e.details)
    const used = count > 0 ? `被 ${count} 个图表或仪表盘筛选器引用` : '仍被图表或仪表盘筛选器引用'
    void confirmed(
      ElMessageBox.alert(`「${name}」${used}，不能删除。先删除引用它的图表或筛选器，再删除它。`, '无法删除', {
        type: 'warning',
        confirmButtonText: '知道了',
      }),
    )
    return 'in-use'
  }
  handleApiError(e)
  return isApiError(e) && e.code === 'NOT_FOUND' ? 'gone' : 'other'
}
