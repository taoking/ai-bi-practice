// Fixed datasource data for unit tests (架构 §3.1 "mock").
// Accounts follow sample-data/README.md (US-18): bi_reader is read-only, bi_writer may INSERT
// into sample.feedback, postgres is the superuser. Bound to generated types with `satisfies`.
import type {
  ConnectionTestResult,
  Datasource,
  DatasourceAccessSettings,
  DatasourcePage,
  PrivilegeFinding,
} from '../../api/types'
import { markFixture } from './marker'

/** Found by `npm run check:dist` if any of this data reaches a production build (marker.ts). */
export const FIXTURE_MARKER = '__BI_FIXTURE__:datasources'

export const writerFindings = markFixture([
  { code: 'TABLE_WRITE', message: '对 sample.feedback 有 INSERT 权限' },
] satisfies PrivilegeFinding[], FIXTURE_MARKER)

export const superuserFindings = markFixture([
  { code: 'ROLE_ATTRIBUTE', message: '账号具有 SUPERUSER 属性' },
] satisfies PrivilegeFinding[], FIXTURE_MARKER)

export const unknownFindings = markFixture([
  { code: 'CHECK_FAILED', message: '无法读取 pg_roles，权限检查未完成' },
] satisfies PrivilegeFinding[], FIXTURE_MARKER)

const NEVER_SYNCED = { status: 'NEVER', truncated: false } satisfies Datasource['sync']

export const readerDatasource = markFixture({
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
  accessMode: 'ALL_EDITORS',
  sync: NEVER_SYNCED,
  ownerId: 1,
  ownerName: '管理员',
  version: 0,
  createdAt: '2026-11-30T08:10:00Z',
  updatedAt: '2026-11-30T08:10:00Z',
} satisfies Datasource, FIXTURE_MARKER)

export const writerDatasource = markFixture({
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
  accessMode: 'ALL_EDITORS',
  sync: NEVER_SYNCED,
  ownerId: 1,
  ownerName: '管理员',
  version: 2,
  createdAt: '2026-11-30T09:00:00Z',
  updatedAt: '2026-11-30T09:30:00Z',
} satisfies Datasource, FIXTURE_MARKER)

export const datasourcePage = markFixture({
  items: [writerDatasource, readerDatasource],
  page: 1,
  size: 20,
  total: 2,
} satisfies DatasourcePage, FIXTURE_MARKER)

/** Open to all editors; the list is kept: one EDITOR, and one who is a VIEWER by now (US-95). */
export const allEditorsAccess = markFixture({
  accessMode: 'ALL_EDITORS',
  grants: [
    {
      userId: 2,
      username: 'editor',
      displayName: '编辑者',
      role: 'EDITOR',
      enabled: true,
      grantedById: 1,
      grantedByName: 'admin',
      grantedAt: '2026-12-20T08:00:00Z',
    },
    {
      userId: 3,
      username: 'viewer',
      displayName: '查看者',
      role: 'VIEWER',
      enabled: true,
      grantedById: 1,
      grantedByName: 'admin',
      grantedAt: '2026-12-20T08:00:00Z',
    },
  ],
  version: 3,
} satisfies DatasourceAccessSettings, FIXTURE_MARKER)

export const readOnlyResult = markFixture({
  success: true,
  serverVersion: 'PostgreSQL 17.2',
  privilege: { level: 'READ_ONLY', findings: [] },
} satisfies ConnectionTestResult, FIXTURE_MARKER)

export const writableResult = markFixture({
  success: true,
  serverVersion: 'PostgreSQL 17.2',
  privilege: { level: 'WRITABLE', findings: writerFindings },
} satisfies ConnectionTestResult, FIXTURE_MARKER)

export const unknownResult = markFixture({
  success: true,
  serverVersion: 'PostgreSQL 17.2',
  privilege: { level: 'UNKNOWN', findings: unknownFindings },
} satisfies ConnectionTestResult, FIXTURE_MARKER)

export const superuserResult = markFixture({
  success: true,
  serverVersion: 'PostgreSQL 17.2',
  privilege: { level: 'SUPERUSER', findings: superuserFindings },
} satisfies ConnectionTestResult, FIXTURE_MARKER)

export const authFailedResult = markFixture({
  success: false,
  failure: { reason: 'AUTH_FAILED', message: '用户名或密码错误' },
} satisfies ConnectionTestResult, FIXTURE_MARKER)
