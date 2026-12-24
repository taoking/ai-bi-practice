// Texts of the datasource usage grants (PRD US-95, CR-007 §3.1), shared by the datasource pages, the audit log and
// the pages that meet a missing grant.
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
