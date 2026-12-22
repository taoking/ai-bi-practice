// Filters of the audit log page (PRD US-93) and their query parameters.
import type { AuditAction, AuditTargetType, QueryParams } from '../../api/types'

export interface AuditFilters {
  /** First and last day (`YYYY-MM-DD`, both included) in the browser's time zone. */
  days?: readonly [string, string]
  action?: AuditAction
  targetType?: AuditTargetType
}

/** Start of a local day, `offset` days later, as UTC. Goes by the calendar, so DST days are right. */
function dayStart(day: string, offset = 0): string {
  const [y, m, d] = day.split('-').map(Number)
  return new Date(y, m - 1, d + offset).toISOString()
}

/** `to` is exclusive in the API, so the last day ends at the start of the next one. */
export function toAuditQuery(
  filters: AuditFilters,
): Pick<QueryParams<'listAuditLogs'>, 'from' | 'to' | 'action' | 'targetType'> {
  const { days, action, targetType } = filters
  return {
    ...(days && { from: dayStart(days[0]), to: dayStart(days[1], 1) }),
    ...(action && { action }),
    ...(targetType && { targetType }),
  }
}

export function hasFilters(filters: AuditFilters): boolean {
  return Object.keys(toAuditQuery(filters)).length > 0
}
