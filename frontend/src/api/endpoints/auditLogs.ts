// /api/audit-logs (openapi.yaml tag `audit`, PRD US-93). Read only, ADMIN only.
import { request } from '../http'
import type { QueryParams, SuccessResponse } from '../types'

/**
 * GET /api/audit-logs (operationId `listAuditLogs`). `q` matches the actor's username and the
 * target name. `from` (inclusive) and `to` (exclusive) must be UTC with seconds and a `Z`, as
 * `Date.toISOString()` gives; any other offset is a 400.
 */
export function listAuditLogs(
  query: QueryParams<'listAuditLogs'> = {},
  signal?: AbortSignal,
): Promise<SuccessResponse<'listAuditLogs'>> {
  return request<SuccessResponse<'listAuditLogs'>>('GET', '/audit-logs', { query, signal })
}
