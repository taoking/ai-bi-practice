// Report visibility labels (openapi.yaml `ReportVisibility`, PRD US-97).
// Unknown values must be displayed as-is rather than assumed to mean "published".
import type { ReportVisibility } from '../api/types'

export const REPORT_VISIBILITY_LABELS: Readonly<Record<ReportVisibility, string>> = {
  UNPUBLISHED: '未发布',
  ALL_USERS: '已发布',
  SPECIFIC_USERS: '指定用户可见',
}

export function reportVisibilityLabel(visibility: string): string {
  if (Object.hasOwn(REPORT_VISIBILITY_LABELS, visibility)) {
    return REPORT_VISIBILITY_LABELS[visibility as ReportVisibility]
  }
  return visibility
}

export function reportVisibilityTagType(visibility: string): 'warning' | 'success' | 'info' {
  if (visibility === 'UNPUBLISHED') return 'warning'
  if (visibility === 'ALL_USERS') return 'success'
  return 'info'
}
