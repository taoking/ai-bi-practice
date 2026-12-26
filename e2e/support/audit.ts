// Audit log helpers (US-93, #377). Expected rows come from openapi.yaml `AuditLog.details`.
import { expect, type APIResponse } from '@playwright/test'
import type { Api, Role } from './api'
import { metadbSql } from './env'

export const AUDIT_LOGS = '/api/audit-logs'
export type AuditTargetType = 'USER' | 'DATASOURCE' | 'DATASET' | 'CHART' | 'DASHBOARD' | 'REPORT'

export interface AuditLogDto {
  id: number
  occurredAt: string
  action: string
  actor: { type: 'USER' | 'SYSTEM' | 'ANONYMOUS'; id: number | null; username: string | null; role: Role | null }
  target: { type: AuditTargetType; id: number; name: string } | null
  clientIp: string | null
  requestId: string | null
  details: Record<string, unknown>
}

type AuditQuery = Partial<
  Record<'q' | 'action' | 'targetType' | 'targetId' | 'from' | 'to' | 'sort' | 'page' | 'size', string | number>
>

/** Matching rows, oldest first unless `sort` says otherwise. Fails when they do not fit on one page. */
export async function auditLogs(admin: Api, query: AuditQuery): Promise<AuditLogDto[]> {
  const params = new URLSearchParams({ sort: 'occurredAt,asc', size: '100' })
  for (const [key, value] of Object.entries(query)) params.set(key, String(value))
  const res = await admin.get(`${AUDIT_LOGS}?${params}`)
  expect(res.status(), await res.text()).toBe(200)
  const body = (await res.json()) as { items: AuditLogDto[]; total: number }
  if (!query.size) expect(body.items, 'all matching rows on one page').toHaveLength(body.total)
  return body.items
}

export function targetLogs(admin: Api, targetType: AuditTargetType, targetId: number): Promise<AuditLogDto[]> {
  return auditLogs(admin, { targetType, targetId })
}

export function requestIdOf(res: APIResponse): string {
  const id = res.headers()['x-request-id']
  expect(id, 'X-Request-Id header').toBeTruthy()
  return id
}

function quote(text: string): string {
  return `'${text.replaceAll("'", "''")}'`
}

/** Actions stored for one request. Asks metadb because the API has no request ID filter. */
export function actionsOfRequest(requestId: string): string[] {
  return metadbSql(`SELECT action FROM audit_log WHERE request_id = ${quote(requestId)} ORDER BY id`)
}

/**
 * Number of audit rows that hold `text` in any column. Searches the complete stored rows of the
 * whole table, not only the ones a spec knows about or the columns the API returns.
 */
export function auditRowsContaining(text: string): number {
  // to_json escapes the text the way JSONB prints it; the outer quotes are cut off.
  const inJson = `trim(both '"' from to_json(${quote(text)}::text)::text)`
  return Number(
    metadbSql(
      `SELECT count(*) FROM audit_log a WHERE strpos(a::text, ${quote(text)}) > 0 ` +
        `OR strpos(row_to_json(a)::text, ${inJson}) > 0`,
    )[0],
  )
}
