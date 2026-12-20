// Display texts for datasource enums (PRD US-10～12, US-16). Keys come from the generated types, so
// a new enum value in openapi.yaml fails typecheck until it gets a label.
import type {
  ConnectionFailureReason,
  Datasource,
  DatasourceSync,
  DatasourceType,
  PrivilegeLevel,
  SyncStatus,
} from '../../api/types'
import { formatDateTime } from '../../utils/format'

export interface DatasourceTypeOption {
  value: DatasourceType
  label: string
  defaultPort: number
  /** Not selectable yet; shown with the hint. */
  unavailable?: string
}

/** US-10: PostgreSQL since Sprint 1, MySQL since Sprint 2 (US-15). */
export const DATASOURCE_TYPES: readonly DatasourceTypeOption[] = [
  { value: 'POSTGRESQL', label: 'PostgreSQL', defaultPort: 5432 },
  { value: 'MYSQL', label: 'MySQL', defaultPort: 3306 },
]

export const DATASOURCE_TYPE_LABELS: Record<DatasourceType, string> = {
  POSTGRESQL: 'PostgreSQL',
  MYSQL: 'MySQL',
  MARIADB: 'MariaDB',
}

export function defaultPort(type: DatasourceType): number {
  return DATASOURCE_TYPES.find((t) => t.value === type)?.defaultPort ?? 5432
}

export const PRIVILEGE_LABELS: Record<PrivilegeLevel, string> = {
  READ_ONLY: '只读',
  WRITABLE: '有写权限',
  SUPERUSER: '超级用户',
  UNKNOWN: '无法判定',
}

/** US-11: at least these five are told apart; texts say what to check. */
export const FAILURE_REASON_LABELS: Record<ConnectionFailureReason, string> = {
  HOST_UNREACHABLE: '主机不可达或端口拒绝连接',
  AUTH_FAILED: '认证失败',
  DATABASE_NOT_FOUND: '数据库不存在',
  TIMEOUT: '连接超时',
  TARGET_FORBIDDEN: '数据源目标受限',
  TIMEZONE_UNSUPPORTED: '数据库服务器不支持该时区',
  VENDOR_MISMATCH: '数据源类型与目标数据库不匹配',
  OTHER: '其他错误',
}

/** Levels that need "我已了解风险，仍然保存" before saving (US-12). */
export function needsRiskAcknowledgement(level: PrivilegeLevel): boolean {
  return level === 'WRITABLE' || level === 'UNKNOWN'
}

/** List column "权限检查结果" (US-10): "只读" or "有写权限，已确认风险". */
export function privilegeSummary(ds: Pick<Datasource, 'privilege' | 'writeRiskAcknowledgement'>): string {
  const label = PRIVILEGE_LABELS[ds.privilege.level]
  return ds.privilege.level === 'READ_ONLY' || !ds.writeRiskAcknowledgement ? label : `${label}，已确认风险`
}

// ---- Metadata sync (US-16) ----

export const SYNC_STATUS_LABELS: Record<SyncStatus, string> = {
  NEVER: '从未同步',
  RUNNING: '同步中',
  SUCCEEDED: '同步成功',
  FAILED: '同步失败',
}

export const SYNC_TAG_TYPES: Record<SyncStatus, 'info' | 'primary' | 'success' | 'danger'> = {
  NEVER: 'info',
  RUNNING: 'primary',
  SUCCEEDED: 'success',
  FAILED: 'danger',
}

/** List column "元数据同步" (US-10): the status, plus "已截断" when only part of the tables were synced. */
export function syncSummary(sync: DatasourceSync): string {
  const label = SYNC_STATUS_LABELS[sync.status]
  return sync.status === 'SUCCEEDED' && sync.truncated ? `${label}，已截断` : label
}

/** "6 张表，34 个字段" of the last successful sync; empty when the counts are missing. */
export function syncCounts(sync: DatasourceSync): string {
  if (sync.tableCount === undefined || sync.columnCount === undefined) return ''
  return `${sync.tableCount} 张表，${sync.columnCount} 个字段`
}

/** One line with the details of a status (list tooltip): time and counts, or the failure reason. */
export function syncDetail(sync: DatasourceSync): string {
  switch (sync.status) {
    case 'NEVER':
      return ''
    case 'RUNNING':
      return sync.startedAt ? `开始于 ${formatDateTime(sync.startedAt)}` : ''
    case 'SUCCEEDED':
      return [sync.finishedAt ? formatDateTime(sync.finishedAt) : '', syncCounts(sync), sync.truncated ? '已截断' : '']
        .filter(Boolean)
        .join('，')
    case 'FAILED':
      return sync.errorMessage ?? ''
  }
}
