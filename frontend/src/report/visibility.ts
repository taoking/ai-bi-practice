// Report visibility labels (openapi.yaml `ReportVisibility`, PRD US-97).
// Do NOT treat visibility as a boolean: Sprint 5 will add a third value for specific users, and
// unknown values must be displayed as-is rather than assumed to mean "published".
import type { ReportVisibility } from '../api/types'

export const REPORT_VISIBILITY_LABELS: Readonly<Record<ReportVisibility, string>> = {
  UNPUBLISHED: '未发布',
  ALL_USERS: '已发布',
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
