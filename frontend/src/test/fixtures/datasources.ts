// Fixed datasource data for unit tests and `npm run dev:fixtures` (架构 §3.1 "mock").
// Accounts follow sample-data/README.md (US-18): bi_reader is read-only, bi_writer may INSERT
// into sample.feedback, postgres is the superuser. Bound to generated types with `satisfies`.
import type {
  ConnectionTestResult,
  Datasource,
  DatasourcePage,
  PrivilegeFinding,
} from '../../api/types'

export const writerFindings = [
  { code: 'TABLE_WRITE', message: '对 sample.feedback 有 INSERT 权限' },
] satisfies PrivilegeFinding[]

export const superuserFindings = [
  { code: 'ROLE_ATTRIBUTE', message: '账号具有 SUPERUSER 属性' },
] satisfies PrivilegeFinding[]

export const unknownFindings = [
  { code: 'CHECK_FAILED', message: '无法读取 pg_roles，权限检查未完成' },
] satisfies PrivilegeFinding[]

const NEVER_SYNCED = { status: 'NEVER', truncated: false } satisfies Datasource['sync']

export const readerDatasource = {
  id: 1,
  name: '示例库（只读）',
  type: 'POSTGRESQL',
  host: 'sample-pg',
  port: 5432,
  database: 'sample',
  username: 'bi_reader',
  passwordSet: true,
  timezone: 'UTC',
  description: '内置示例数据（US-18）',
  serverVersion: 'PostgreSQL 17.2',
  privilege: { level: 'READ_ONLY', findings: [], checkedAt: '2026-11-30T08:10:00Z' },
  writeRiskAcknowledgement: null,
  sync: NEVER_SYNCED,
  ownerId: 1,
  ownerName: '管理员',
  version: 0,
  createdAt: '2026-11-30T08:10:00Z',
  updatedAt: '2026-11-30T08:10:00Z',
} satisfies Datasource

export const writerDatasource = {
  id: 2,
  name: '示例库（写账号）',
  type: 'POSTGRESQL',
  host: 'sample-pg',
  port: 5432,
  database: 'sample',
  username: 'bi_writer',
  passwordSet: true,
  timezone: 'Asia/Shanghai',
  serverVersion: 'PostgreSQL 17.2',
  privilege: { level: 'WRITABLE', findings: writerFindings, checkedAt: '2026-11-30T09:00:00Z' },
  writeRiskAcknowledgement: { userId: 1, userName: '管理员', acknowledgedAt: '2026-11-30T09:00:00Z' },
  sync: NEVER_SYNCED,
  ownerId: 1,
  ownerName: '管理员',
  version: 2,
  createdAt: '2026-11-30T09:00:00Z',
  updatedAt: '2026-11-30T09:30:00Z',
} satisfies Datasource

export const datasourcePage = {
  items: [writerDatasource, readerDatasource],
  page: 1,
  size: 20,
  total: 2,
} satisfies DatasourcePage

export const readOnlyResult = {
  success: true,
  serverVersion: 'PostgreSQL 17.2',
  privilege: { level: 'READ_ONLY', findings: [] },
} satisfies ConnectionTestResult

export const writableResult = {
  success: true,
  serverVersion: 'PostgreSQL 17.2',
  privilege: { level: 'WRITABLE', findings: writerFindings },
} satisfies ConnectionTestResult

export const unknownResult = {
  success: true,
  serverVersion: 'PostgreSQL 17.2',
  privilege: { level: 'UNKNOWN', findings: unknownFindings },
} satisfies ConnectionTestResult

export const superuserResult = {
  success: true,
  serverVersion: 'PostgreSQL 17.2',
  privilege: { level: 'SUPERUSER', findings: superuserFindings },
} satisfies ConnectionTestResult

export const authFailedResult = {
  success: false,
  failure: { reason: 'AUTH_FAILED', message: '用户名或密码错误' },
} satisfies ConnectionTestResult
