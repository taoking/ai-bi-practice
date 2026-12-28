// Who may see a chart, dashboard or report (PRD US-97, US-98; 按人可见范围设计 §2, §8): labels, and taking a change
// of the visibility over into what a page shows.
import { isApiError, type ApiError } from '../api/errors'
import type { ReportVisibility, ReportVisibilitySettings } from '../api/types'

/** Same limit as `VisibilityUserIds` in openapi.yaml. */
export const MAX_VISIBLE_USERS = 500

/** Without a number of people: other users must not learn it, and old audit records do not have it. */
export const VISIBILITY_LABELS: Readonly<Record<ReportVisibility, string>> = {
  UNPUBLISHED: '未发布',
  ALL_USERS: '所有人',
  SPECIFIC_USERS: '指定可见',
}

/** `visibleUserCount` is only sent to ADMINs and the owner. A value this version does not know is shown as it is. */
export function visibilityLabel(resource: { visibility: string; visibleUserCount?: number }): string {
  const { visibility, visibleUserCount: count } = resource
  if (visibility === 'SPECIFIC_USERS' && count !== undefined) return count === 0 ? '仅自己' : `指定 ${count} 人`
  return Object.hasOwn(VISIBILITY_LABELS, visibility) ? VISIBILITY_LABELS[visibility as ReportVisibility] : visibility
}

export function visibilityTagType(visibility: string): 'warning' | 'success' | 'info' {
  if (visibility === 'UNPUBLISHED') return 'warning'
  if (visibility === 'ALL_USERS') return 'success'
  return 'info'
}

/** The user may not see this chart, dashboard or report, or not any more. Pages say so in place. */
export function isResourceNotVisible(e: unknown): e is ApiError {
  return isApiError(e) && e.code === 'RESOURCE_NOT_VISIBLE'
}

/** A saved change of the visibility. */
export interface VisibilityChange {
  settings: ReportVisibilitySettings
  /** Of the resource right before the change. */
  previousVersion: number
}

/**
 * The visibility shares its `version` with the content, so a page that goes on editing needs the new one. But when
 * the page had an older version than the change was made on, somebody else has saved in between: it keeps its own, so
 * that its next save conflicts instead of overwriting that.
 */
export function applyVisibility<T extends { visibility: ReportVisibility; visibleUserCount?: number; version: number }>(
  resource: T,
  { settings, previousVersion }: VisibilityChange,
): T {
  return {
    ...resource,
    visibility: settings.visibility,
    visibleUserCount: settings.visibility === 'SPECIFIC_USERS' ? settings.users.length : undefined,
    version: resource.version === previousVersion ? settings.version : resource.version,
  }
}
