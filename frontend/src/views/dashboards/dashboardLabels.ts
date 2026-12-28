// Shared confirmation & delete-error helpers for dashboard list and detail pages (PRD US-60).
import { ElMessageBox } from 'element-plus'
import { isApiError } from '../../api/errors'
import { handleApiError } from '../../utils/handleError'
import { isResourceNotVisible } from '../../utils/visibility'

async function confirmed(box: Promise<unknown>): Promise<boolean> {
  try {
    await box
    return true
  } catch {
    return false
  }
}

export function confirmDeleteDashboard(name: string): Promise<boolean> {
  return confirmed(
    ElMessageBox.confirm(
      `确定删除仪表盘「${name}」？删除后不能恢复（仪表盘上的图表不会被删除）。`,
      '删除仪表盘',
      {
        type: 'warning',
        confirmButtonText: '删除',
        cancelButtonText: '取消',
      },
    ),
  )
}

/** `'gone'`: deleted already, or not visible any more, so the caller can refresh or leave. */
export function explainDashboardDeleteError(e: unknown): 'gone' | 'other' {
  handleApiError(e)
  return isResourceNotVisible(e) || (isApiError(e) && e.code === 'NOT_FOUND') ? 'gone' : 'other'
}
