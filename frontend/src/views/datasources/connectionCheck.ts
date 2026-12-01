// What the form shows under "测试连接" (US-11, US-12). Both a connection test (200 with the
// result in the body) and a rejected save (422 DATASOURCE_*) end up in one of these states.
import { isApiError } from '../../api/errors'
import type { ConnectionFailureReason, ConnectionTestResult, PrivilegeReport } from '../../api/types'
import { FAILURE_REASON_LABELS } from './labels'

export type CheckSource = 'test' | 'save'

export type ConnectionCheck =
  | { kind: 'connected'; source: CheckSource; serverVersion?: string; privilege: PrivilegeReport }
  | { kind: 'failed'; source: CheckSource; reason: ConnectionFailureReason; message: string }

function isFailureReason(v: unknown): v is ConnectionFailureReason {
  return typeof v === 'string' && v in FAILURE_REASON_LABELS
}

function privilegeFrom(details: unknown): PrivilegeReport | null {
  if (typeof details !== 'object' || details === null) return null
  const d = details as Partial<PrivilegeReport>
  if (typeof d.level !== 'string' || !Array.isArray(d.findings)) return null
  return { level: d.level, findings: d.findings }
}

export function fromTestResult(result: ConnectionTestResult): ConnectionCheck {
  if (result.success) {
    return {
      kind: 'connected',
      source: 'test',
      serverVersion: result.serverVersion,
      // The contract always sends it on success; without it nothing can be said about rights.
      privilege: result.privilege ?? { level: 'UNKNOWN', findings: [] },
    }
  }
  const reason = result.failure?.reason ?? 'OTHER'
  return { kind: 'failed', source: 'test', reason, message: result.failure?.message ?? '' }
}

/**
 * The 422 errors of create / update that belong in the result area (US-10～12); null for
 * any other error (those go through the normal US-71 handling).
 */
export function fromSaveError(e: unknown): ConnectionCheck | null {
  if (!isApiError(e)) return null
  switch (e.code) {
    case 'DATASOURCE_CONNECTION_FAILED': {
      const reason = (e.details as { reason?: unknown } | undefined)?.reason
      return {
        kind: 'failed',
        source: 'save',
        reason: isFailureReason(reason) ? reason : 'OTHER',
        message: e.message,
      }
    }
    case 'DATASOURCE_TARGET_FORBIDDEN':
      return { kind: 'failed', source: 'save', reason: 'TARGET_FORBIDDEN', message: e.message }
    case 'DATASOURCE_SUPERUSER_FORBIDDEN':
      return {
        kind: 'connected',
        source: 'save',
        privilege: privilegeFrom(e.details) ?? { level: 'SUPERUSER', findings: [] },
      }
    case 'DATASOURCE_WRITE_RISK_UNACKNOWLEDGED':
      return {
        kind: 'connected',
        source: 'save',
        privilege: privilegeFrom(e.details) ?? { level: 'UNKNOWN', findings: [] },
      }
    default:
      return null
  }
}
