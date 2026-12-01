// Display texts for datasource enums (PRD US-10～12). Keys come from the generated types, so a
// new enum value in openapi.yaml fails typecheck until it gets a label.
import type { ConnectionFailureReason, Datasource, DatasourceType, PrivilegeLevel } from '../../api/types'

export interface DatasourceTypeOption {
  value: DatasourceType
  label: string
  defaultPort: number
  /** Not selectable yet; shown with the hint. */
  unavailable?: string
}

/** US-10: MySQL opens in Sprint 2 (US-15); the backend answers 400 until then. */
export const DATASOURCE_TYPES: readonly DatasourceTypeOption[] = [
  { value: 'POSTGRESQL', label: 'PostgreSQL', defaultPort: 5432 },
  { value: 'MYSQL', label: 'MySQL', defaultPort: 3306, unavailable: '暂未开放' },
]

export const DATASOURCE_TYPE_LABELS: Record<DatasourceType, string> = {
  POSTGRESQL: 'PostgreSQL',
  MYSQL: 'MySQL',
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
  TARGET_FORBIDDEN: '不能接入系统元数据库',
  TIMEZONE_UNSUPPORTED: '数据库服务器不支持该时区',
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
