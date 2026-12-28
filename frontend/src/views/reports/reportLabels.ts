// Confirmation and error handling shared by the report pages (PRD US-96, US-97).
import { ElMessageBox } from 'element-plus'
import { isApiError } from '../../api/errors'
import { isReportNotVisible, maskNotVisible } from '../../report/renderError'
import { handleApiError } from '../../utils/handleError'

export async function confirmDeleteReport(name: string): Promise<boolean> {
  try {
    await ElMessageBox.confirm(`确定删除报表「${name}」？删除后不能恢复。`, '删除报表', {
      type: 'warning',
      confirmButtonText: '删除',
      cancelButtonText: '取消',
    })
    return true
  } catch {
    return false
  }
}

/** Reports are not referenced by other resources (no 409). `'gone'`: deleted, or not visible to this user any more. */
export function explainReportDeleteError(e: unknown): 'gone' | 'other' {
  handleApiError(maskNotVisible(e))
  return isReportNotVisible(e) || (isApiError(e) && e.code === 'NOT_FOUND') ? 'gone' : 'other'
}
