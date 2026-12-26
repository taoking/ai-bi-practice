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

/**
 * Datasource edit page, while the form points at another database than the saved one (#522): saving a new
 * connection keeps the access mode, the grants and everything already published.
 */
export const CONNECTION_TARGET_NOTICE = '使用范围、授权名单和已经公开的图表、筛选器会用在新的库上。'
export const CONNECTION_TARGET_ADVICE =
  '保存后，所有登录用户马上能从已经公开的内容里看到新库的数据。不想沿用时，先在详情页的「使用授权」里收紧并清空名单、处理「已经公开的内容」，再改连接；或者直接新建数据源。'

/**
 * Shown to an EDITOR whose dataset list or datasource / dataset picker is empty (#522). Always the same text:
 * it must not tell whether anything is hidden.
 */
export const GRANTED_ONLY_NOTICE = '这里只列出你有使用授权的数据源的内容，需要时请联系管理员。'

/** Shown in place wherever an EDITOR meets a datasource they may not use (CR-007 §3.1). */
export const NOT_GRANTED_NOTICE = '你没有这个数据源的使用授权，请联系管理员。'

/** Fixed notice where a chart is saved (CR-007 §3.1). */
export const CHART_PUBLISH_NOTICE = '保存后，所有登录用户都能看到这张图的数据，包括没有该数据源授权的人。'

/** Fixed notice where a dashboard with filters or cross filters is saved (CR-007 §3.1). */
export const DASHBOARD_PUBLISH_NOTICE =
  '保存后，所有登录用户都能看到筛选器字段的全部取值（不受图表自身条件限制），并能按筛选器和联动字段任意切分图表数据，包括没有该数据源授权的人。'

/** Asked before a report is published (US-97, CR-008 §7.2). */
export const REPORT_PUBLISH_NOTICE =
  '发布后，所有登录用户都能看到这张报表的数据、导出 Excel，并能看到参数候选值字段的全部取值，包括没有数据源使用授权的人。以后保存的修改也会立即对他们生效。'

/** The user may not use the datasource. Pages say so in place instead of a toast (架构 §3.6). */
export function isNotGranted(e: unknown): boolean {
  return isApiError(e) && e.code === 'DATASOURCE_NOT_GRANTED'
}
