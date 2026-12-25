// Shared delete confirmation and error handling for report list and view pages (PRD US-96).
import { ElMessageBox } from 'element-plus'
import { isApiError } from '../../api/errors'
import { handleApiError } from '../../utils/handleError'

async function confirmed(box: Promise<unknown>): Promise<boolean> {
  try {
    await box
    return true
  } catch {
    return false
  }
}

export function confirmDeleteReport(name: string): Promise<boolean> {
  return confirmed(
    ElMessageBox.confirm(`确定删除报表「${name}」？删除后不能恢复。`, '删除报表', {
      type: 'warning',
      confirmButtonText: '删除',
      cancelButtonText: '取消',
    }),
  )
}

/** Reports are not referenced by other resources (no 409); 404 returns `'gone'`. */
export function explainReportDeleteError(e: unknown): 'gone' | 'other' {
  handleApiError(e)
  return isApiError(e) && e.code === 'NOT_FOUND' ? 'gone' : 'other'
}
