// Audit records for unit tests (US-93): one per kind of actor, target and `details`.
import type { AuditLogPage } from '../../api/types'
import { markFixture } from './marker'

/** Found by `npm run check:dist` if any of this data reaches a production build (marker.ts). */
export const FIXTURE_MARKER = '__BI_FIXTURE__:auditLogs'

export const auditLogPage = markFixture({
  items: [
    {
      id: 5,
      occurredAt: '2026-12-22T03:04:05.678Z',
      action: 'DATASOURCE_UPDATED',
      actor: { type: 'USER', id: 1, username: 'admin', role: 'ADMIN' },
      target: { type: 'DATASOURCE', id: 3, name: '示例库' },
      clientIp: '10.0.0.8',
      requestId: 'req-5',
      details: { changedFields: ['host', 'password'], changes: { host: { from: 'db-a', to: 'db-b' } } },
    },
    {
      id: 4,
      occurredAt: '2026-12-22T03:03:00Z',
      action: 'LOGIN_FAILED',
      actor: { type: 'ANONYMOUS', id: null, username: null, role: null },
      target: null,
      clientIp: '10.0.0.9',
      requestId: 'req-4',
      details: { reason: 'BAD_CREDENTIALS', userKnown: false },
    },
    {
      id: 3,
      occurredAt: '2026-12-22T03:02:00Z',
      action: 'AUDIT_PURGED',
      actor: { type: 'SYSTEM', id: null, username: null, role: null },
      target: null,
      clientIp: null,
      requestId: null,
      details: { retentionDays: 365, cutoff: '2025-12-22T03:02:00Z', rowCount: 12 },
    },
    {
      id: 2,
      occurredAt: '2026-12-22T03:01:00Z',
      // Written by a newer version, then rolled back: nothing here is in this version's contract.
      action: 'REPORT_SENT',
      actor: { type: 'USER', id: 2, username: 'editor', role: 'EDITOR' },
      target: { type: 'REPORT', id: 8, name: '<img src=x onerror=alert(1)>' },
      clientIp: '10.0.0.8',
      requestId: 'req-2',
      details: { channel: '<b>mail</b>', retry: { count: 2 } },
    },
    {
      id: 1,
      occurredAt: '2026-12-22T03:00:00Z',
      action: 'LOGOUT',
      actor: { type: 'USER', id: 2, username: 'editor', role: 'EDITOR' },
      target: null,
      clientIp: '10.0.0.8',
      requestId: 'req-1',
      details: {},
    },
  ],
  page: 1,
  size: 20,
  total: 5,
} satisfies AuditLogPage, FIXTURE_MARKER)
