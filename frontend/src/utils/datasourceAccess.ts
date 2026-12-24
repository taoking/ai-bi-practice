// Texts of the datasource usage grants (PRD US-95, CR-007 §3.1), shared by the datasource pages, the audit log and
// the pages that meet a missing grant.
import { isApiError } from '../api/errors'
import type { DatasourceAccessMode } from '../api/types'

export const ACCESS_MODE_LABELS: Readonly<Record<DatasourceAccessMode, string>> = {
  ALL_EDITORS: '所有编辑者可用',
  GRANTED: '只限指定的编辑者',
}

/** `ALL_EDITORS` always stands out: every editor can browse all tables of the datasource. */
export const ACCESS_MODE_TAG_TYPES: Readonly<Record<DatasourceAccessMode, 'warning' | 'info'>> = {
  ALL_EDITORS: 'warning',
  GRANTED: 'info',
}

/** Fixed notice where the grants are set (CR-007 §3.1). */
export const ACCESS_SCOPE_NOTICE =
  '这里只管谁能用这个数据源做图。已经做好的图表、仪表盘筛选器和联动，所有登录用户仍能看、能用。'

/** Shown in place wherever an EDITOR meets a datasource they may not use (CR-007 §3.1). */
export const NOT_GRANTED_NOTICE = '你没有这个数据源的使用授权，请联系管理员。'

/** Fixed notice where a chart is saved (CR-007 §3.1). */
export const CHART_PUBLISH_NOTICE = '保存后，所有登录用户都能看到这张图的数据，包括没有该数据源授权的人。'

/** Fixed notice where a dashboard with filters or cross filters is saved (CR-007 §3.1). */
export const DASHBOARD_PUBLISH_NOTICE =
  '保存后，所有登录用户都能看到筛选器字段的全部取值（不受图表自身条件限制），并能按筛选器和联动字段任意切分图表数据，包括没有该数据源授权的人。'

/** The user may not use the datasource. Pages say so in place instead of a toast (架构 §3.6). */
export function isNotGranted(e: unknown): boolean {
  return isApiError(e) && e.code === 'DATASOURCE_NOT_GRANTED'
}
