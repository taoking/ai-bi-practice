// Confirmations and error handling shared by the report pages: delete (PRD US-96), publish and unpublish (US-97).
import { ElMessage, ElMessageBox } from 'element-plus'
import { publishReport, unpublishReport } from '../../api/endpoints/reports'
import { isApiError } from '../../api/errors'
import type { Report, ReportSummary } from '../../api/types'
import { isReportNotVisible } from '../../report/renderError'
import { isNotGranted, REPORT_PUBLISH_NOTICE } from '../../utils/datasourceAccess'
import { handleApiError, showErrorToast } from '../../utils/handleError'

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

export type VisibilityAction = 'publish' | 'unpublish'

export const VISIBILITY_ACTION_LABELS: Readonly<Record<VisibilityAction, string>> = {
  publish: '发布',
  unpublish: '取消发布',
}

/** The action to offer. A visibility this version does not know can only be taken back, never widened. */
export function visibilityActionFor(visibility: string): VisibilityAction {
  return visibility === 'UNPUBLISHED' ? 'publish' : 'unpublish'
}

export function confirmVisibilityAction(action: VisibilityAction, name: string): Promise<boolean> {
  const label = VISIBILITY_ACTION_LABELS[action]
  const message =
    action === 'publish'
      ? `确定发布报表「${name}」？${REPORT_PUBLISH_NOTICE}`
      : `确定取消发布报表「${name}」？取消后只有所有者和管理员能看到它，再次发布需要有它用到的全部数据源的使用授权。`
  return confirmed(
    ElMessageBox.confirm(message, `${label}报表`, {
      type: 'warning',
      confirmButtonText: label,
      cancelButtonText: '取消',
    }),
  )
}

export type VisibilityOutcome =
  | { kind: 'done'; report: Report }
  /** To be explained in place by the page. */
  | { kind: 'not-granted' }
  /** The report is gone, or no longer the user's: what the page shows is outdated. */
  | { kind: 'outdated' }
  | { kind: 'failed' }

/**
 * Sends the request and reports the result, except for `not-granted`.
 * `stillHere`: whether the page still shows this report. When it does not, a failure is only a toast (somebody
 * who thinks a report is no longer public has to know), not a conflict dialog that would reload another page.
 */
export async function runVisibilityAction(
  action: VisibilityAction,
  target: Pick<ReportSummary, 'id' | 'name' | 'version'>,
  stillHere: () => boolean,
): Promise<VisibilityOutcome> {
  const send = action === 'publish' ? publishReport : unpublishReport
  const label = VISIBILITY_ACTION_LABELS[action]
  try {
    const report = await send(target.id, { version: target.version })
    ElMessage.success(`已${label}「${target.name}」`)
    return { kind: 'done', report }
  } catch (e) {
    if (!stillHere()) {
      if (isApiError(e) && e.code !== 'UNAUTHENTICATED') {
        showErrorToast({ message: `「${target.name}」${label}失败：${e.message}`, requestId: e.requestId })
      }
      return { kind: 'failed' }
    }
    if (isNotGranted(e)) return { kind: 'not-granted' }
    handleApiError(e)
    const outdated = isReportNotVisible(e) || (isApiError(e) && ['NOT_FOUND', 'FORBIDDEN'].includes(e.code))
    return { kind: outdated ? 'outdated' : 'failed' }
  }
}
