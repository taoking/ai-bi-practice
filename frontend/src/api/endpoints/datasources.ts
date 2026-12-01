// /api/datasources/* (openapi.yaml tag `datasources`, PRD US-10～12). One function per operation.
// Writes and the connection test are ADMIN only; list and detail are also open to EDITOR.
// Metadata sync, schema tree and table preview (US-16, US-17) come with Sprint 3.
import { request } from '../http'
import { ApiError } from '../errors'
import { USE_FIXTURES } from '../fixtureMode'
import type {
  ConnectionFailureReason,
  ConnectionTestResult,
  Datasource,
  Id,
  PathParams,
  PrivilegeReport,
  QueryParams,
  RequestBody,
  SuccessResponse,
} from '../types'
import {
  datasourcePage,
  superuserFindings,
  unknownFindings,
  writerFindings,
} from '../../test/fixtures/datasources'
import { fixtureSessionUsername } from './auth'

type DatasourceId = PathParams<'getDatasource'>['id']

/** GET /api/datasources (operationId `listDatasources`). `q` matches the name. */
export function listDatasources(
  query: QueryParams<'listDatasources'> = {},
  signal?: AbortSignal,
): Promise<SuccessResponse<'listDatasources'>> {
  if (USE_FIXTURES) return fixtures.list(query)
  return request<SuccessResponse<'listDatasources'>>('GET', '/datasources', { query, signal })
}

/** POST /api/datasources (operationId `createDatasource`). The backend tests the connection again. */
export function createDatasource(
  body: RequestBody<'createDatasource'>,
): Promise<SuccessResponse<'createDatasource'>> {
  if (USE_FIXTURES) return fixtures.create(body)
  return request<SuccessResponse<'createDatasource'>>('POST', '/datasources', { body })
}

/** POST /api/datasources/connection-test (operationId `testDatasourceConnection`); 200 even when it fails. */
export function testDatasourceConnection(
  body: RequestBody<'testDatasourceConnection'>,
  signal?: AbortSignal,
): Promise<SuccessResponse<'testDatasourceConnection'>> {
  if (USE_FIXTURES) return fixtures.test(body)
  return request<SuccessResponse<'testDatasourceConnection'>>('POST', '/datasources/connection-test', {
    body,
    signal,
  })
}

/** GET /api/datasources/{id} (operationId `getDatasource`). No password, only `passwordSet`. */
export function getDatasource(id: DatasourceId, signal?: AbortSignal): Promise<SuccessResponse<'getDatasource'>> {
  if (USE_FIXTURES) return fixtures.get(id)
  return request<SuccessResponse<'getDatasource'>>('GET', `/datasources/${id}`, { signal })
}

/** PUT /api/datasources/{id} (operationId `updateDatasource`); `version` must be the one read. */
export function updateDatasource(
  id: DatasourceId,
  body: RequestBody<'updateDatasource'>,
): Promise<SuccessResponse<'updateDatasource'>> {
  if (USE_FIXTURES) return fixtures.update(id, body)
  return request<SuccessResponse<'updateDatasource'>>('PUT', `/datasources/${id}`, { body })
}

/** DELETE /api/datasources/{id} (operationId `deleteDatasource`); resolves with undefined (204). */
export function deleteDatasource(id: DatasourceId): Promise<SuccessResponse<'deleteDatasource'>> {
  if (USE_FIXTURES) return fixtures.remove(id)
  return request<SuccessResponse<'deleteDatasource'>>('DELETE', `/datasources/${id}`)
}

// ---- `npm run dev:fixtures` only (架构 §3.1). Remove once the backend (#33, #34) is in use. ----
// An in-memory copy of src/test/fixtures/datasources.ts, lost on page reload. The fake
// "server" behind it:
// - host `metadb` → TARGET_FORBIDDEN; host containing `slow` → TIMEOUT; hosts other than
//   `sample-pg`, `localhost`, `127.0.0.1` → HOST_UNREACHABLE; database other than `sample`
//   → DATABASE_NOT_FOUND; password `wrong` → AUTH_FAILED;
// - an empty password with a changed target (type, host, port, database, username) → 400
//   REENTRY_REQUIRED, like the backend (US-10, US-11, #73);
// - user `bi_reader` → READ_ONLY, `bi_writer` → WRITABLE, `postgres` → SUPERUSER, others → UNKNOWN;
// - deleting datasource 1 → RESOURCE_IN_USE. Field formats are not re-checked here.

interface FixtureDb {
  items: Datasource[]
  /** Stored passwords by datasource ID; never part of a response. */
  passwords: Map<Id, string>
  nextId: number
}

// Built on first use so the bundler can drop it from production builds (PR #61 review).
let db: FixtureDb | null = null

function data(): FixtureDb {
  if (!db) {
    const items = datasourcePage.items.map(copy)
    db = {
      items,
      passwords: new Map(items.map((d) => [d.id, 'fixture-password'])),
      nextId: Math.max(...items.map((d) => d.id)) + 1,
    }
  }
  return db
}

function copy(d: Datasource): Datasource {
  return { ...d, privilege: { ...d.privilege, findings: [...d.privilege.findings] }, sync: { ...d.sync } }
}

function now(): string {
  return new Date().toISOString()
}

function find(id: Id): Datasource {
  const ds = data().items.find((d) => d.id === id)
  if (!ds) {
    throw new ApiError(404, {
      code: 'NOT_FOUND',
      message: '数据源不存在',
      details: { resourceType: 'DATASOURCE' },
    })
  }
  return ds
}

const FAILURE_MESSAGES: Record<ConnectionFailureReason, string> = {
  HOST_UNREACHABLE: '无法连接到主机，请检查主机名和端口',
  AUTH_FAILED: '用户名或密码错误',
  DATABASE_NOT_FOUND: '数据库不存在',
  TIMEOUT: '连接超时（10 秒）',
  TARGET_FORBIDDEN: '不能把系统元数据库接为数据源',
  TIMEZONE_UNSUPPORTED: '数据库服务器没有安装时区表',
  OTHER: '连接失败',
}

const REACHABLE_HOSTS = new Set(['sample-pg', 'localhost', '127.0.0.1'])

type Probe =
  | { ok: true; serverVersion: string; privilege: PrivilegeReport }
  | { ok: false; reason: ConnectionFailureReason }

interface ConnectionInput {
  type: Datasource['type']
  host: string
  database: string
  username: string
}

function probe(input: ConnectionInput, password: string): Probe {
  if (input.type !== 'POSTGRESQL') {
    throw new ApiError(400, {
      code: 'VALIDATION_FAILED',
      message: '请求参数不合法',
      fieldErrors: [{ field: 'type', code: 'NOT_SUPPORTED', message: 'MySQL 从 Sprint 2 起可用' }],
    })
  }
  if (input.host === 'metadb') return { ok: false, reason: 'TARGET_FORBIDDEN' }
  if (input.host.includes('slow')) return { ok: false, reason: 'TIMEOUT' }
  if (!REACHABLE_HOSTS.has(input.host)) return { ok: false, reason: 'HOST_UNREACHABLE' }
  if (password === 'wrong') return { ok: false, reason: 'AUTH_FAILED' }
  if (input.database !== 'sample') return { ok: false, reason: 'DATABASE_NOT_FOUND' }
  const privilege: PrivilegeReport =
    input.username === 'bi_reader'
      ? { level: 'READ_ONLY', findings: [] }
      : input.username === 'bi_writer'
        ? { level: 'WRITABLE', findings: [...writerFindings] }
        : input.username === 'postgres'
          ? { level: 'SUPERUSER', findings: [...superuserFindings] }
          : { level: 'UNKNOWN', findings: [...unknownFindings] }
  return { ok: true, serverVersion: 'PostgreSQL 17.2', privilege }
}

/** createDatasource steps 3～6, as 422 errors; returns what is stored on success. */
function checkForSave(
  input: ConnectionInput,
  password: string,
  acknowledged: boolean,
): { serverVersion: string; privilege: Datasource['privilege']; acknowledged: boolean } {
  const result = probe(input, password)
  if (!result.ok) {
    if (result.reason === 'TARGET_FORBIDDEN') {
      throw new ApiError(422, { code: 'DATASOURCE_TARGET_FORBIDDEN', message: FAILURE_MESSAGES.TARGET_FORBIDDEN })
    }
    throw new ApiError(422, {
      code: 'DATASOURCE_CONNECTION_FAILED',
      message: FAILURE_MESSAGES[result.reason],
      details: { reason: result.reason },
    })
  }
  const { level, findings } = result.privilege
  if (level === 'SUPERUSER') {
    throw new ApiError(422, {
      code: 'DATASOURCE_SUPERUSER_FORBIDDEN',
      message: '该账号是超级用户或有同等权限，不能接入',
      details: { level, findings },
    })
  }
  if (level !== 'READ_ONLY' && !acknowledged) {
    throw new ApiError(422, {
      code: 'DATASOURCE_WRITE_RISK_UNACKNOWLEDGED',
      message: '该账号有写权限，需确认风险后才能保存',
      details: { level, findings },
    })
  }
  return {
    serverVersion: result.serverVersion,
    privilege: { level, findings, checkedAt: now() },
    acknowledged: level !== 'READ_ONLY',
  }
}

interface ConnectionTarget extends ConnectionInput {
  port?: number
}

/** 架构 §2.7.6: the stored password only goes to the stored target. Compared as is. */
function requireSameTarget(stored: Datasource, requested: ConnectionTarget): void {
  const changed =
    requested.type !== stored.type ||
    requested.host !== stored.host ||
    (requested.port ?? 5432) !== stored.port ||
    requested.database !== stored.database ||
    requested.username !== stored.username
  if (changed) {
    throw new ApiError(400, {
      code: 'VALIDATION_FAILED',
      message: '请求参数不合法',
      fieldErrors: [
        { field: 'password', code: 'REENTRY_REQUIRED', message: '主机、端口、库名或用户名已改变，请重新输入密码' },
      ],
    })
  }
}

function duplicateName(name: string, exceptId?: Id): void {
  const key = name.trim().toLowerCase()
  if (data().items.some((d) => d.id !== exceptId && d.name.toLowerCase() === key)) {
    throw new ApiError(409, { code: 'DUPLICATE_NAME', message: '数据源名称已存在', details: { field: 'name' } })
  }
}

function acknowledgement(): Datasource['writeRiskAcknowledgement'] {
  const username = fixtureSessionUsername() ?? 'admin'
  return { userId: 1, userName: username === 'admin' ? '管理员' : username, acknowledgedAt: now() }
}

export const fixtures = {
  /** Back to the initial fixture data (tests). */
  reset(): void {
    db = null
  },

  async list(query: QueryParams<'listDatasources'>): Promise<SuccessResponse<'listDatasources'>> {
    const page = query.page ?? 1
    const size = query.size ?? 20
    const [field, dir] = (query.sort ?? 'updatedAt,desc').split(',') as [keyof Datasource, string]
    const q = (query.q ?? '').trim().toLowerCase()
    const matched = data()
      .items.filter((d) => q === '' || d.name.toLowerCase().includes(q))
      .sort((a, b) => {
        const av = String(a[field])
        const bv = String(b[field])
        const c = av < bv ? -1 : av > bv ? 1 : 0
        return (dir === 'desc' ? -c : c) || a.id - b.id
      })
    return {
      items: matched.slice((page - 1) * size, page * size).map(copy),
      page,
      size,
      total: matched.length,
    }
  },

  async get(id: Id): Promise<Datasource> {
    return copy(find(id))
  },

  async test(body: RequestBody<'testDatasourceConnection'>): Promise<ConnectionTestResult> {
    let password = body.password ?? ''
    if (password === '' && body.datasourceId !== undefined) {
      requireSameTarget(find(body.datasourceId), body)
      password = data().passwords.get(body.datasourceId) ?? ''
    }
    if (password === '') {
      throw new ApiError(400, {
        code: 'VALIDATION_FAILED',
        message: '请求参数不合法',
        fieldErrors: [{ field: 'password', code: 'REQUIRED', message: '请输入密码' }],
      })
    }
    const result = probe(body, password)
    if (!result.ok) {
      return { success: false, failure: { reason: result.reason, message: FAILURE_MESSAGES[result.reason] } }
    }
    return { success: true, serverVersion: result.serverVersion, privilege: result.privilege }
  },

  async create(body: RequestBody<'createDatasource'>): Promise<Datasource> {
    duplicateName(body.name)
    const checked = checkForSave(body, body.password, body.acknowledgeWriteRisk === true)
    const at = now()
    const store = data()
    const ds: Datasource = {
      id: store.nextId++,
      name: body.name.trim(),
      type: body.type,
      host: body.host,
      port: body.port ?? 5432,
      database: body.database,
      username: body.username,
      passwordSet: true,
      timezone: body.timezone ?? 'UTC',
      description: body.description ?? undefined,
      serverVersion: checked.serverVersion,
      privilege: checked.privilege,
      writeRiskAcknowledgement: checked.acknowledged ? acknowledgement() : null,
      sync: { status: 'NEVER', truncated: false },
      ownerId: 1,
      ownerName: '管理员',
      version: 0,
      createdAt: at,
      updatedAt: at,
    }
    store.items.push(ds)
    store.passwords.set(ds.id, body.password)
    return copy(ds)
  },

  async update(id: Id, body: RequestBody<'updateDatasource'>): Promise<Datasource> {
    const ds = find(id)
    if (body.type !== ds.type) {
      throw new ApiError(400, {
        code: 'VALIDATION_FAILED',
        message: '请求参数不合法',
        fieldErrors: [{ field: 'type', code: 'IMMUTABLE', message: '类型创建后不能修改' }],
      })
    }
    if (body.version !== ds.version) {
      throw new ApiError(409, {
        code: 'VERSION_CONFLICT',
        message: '该内容已被其他人修改',
        details: { currentVersion: ds.version },
      })
    }
    const newPassword = body.password ?? ''
    if (newPassword === '') requireSameTarget(ds, body)
    duplicateName(body.name, id)
    const store = data()
    const connectionChanged =
      body.host !== ds.host ||
      body.port !== ds.port ||
      body.database !== ds.database ||
      body.username !== ds.username ||
      newPassword !== ''
    if (connectionChanged) {
      const password = newPassword !== '' ? newPassword : (store.passwords.get(id) ?? '')
      const checked = checkForSave(body, password, body.acknowledgeWriteRisk === true)
      ds.serverVersion = checked.serverVersion
      ds.privilege = checked.privilege
      ds.writeRiskAcknowledgement = checked.acknowledged ? acknowledgement() : null
      if (newPassword !== '') store.passwords.set(id, newPassword)
    }
    Object.assign(ds, {
      name: body.name.trim(),
      host: body.host,
      port: body.port,
      database: body.database,
      username: body.username,
      timezone: body.timezone,
      description: body.description ?? undefined,
      version: ds.version + 1,
      updatedAt: now(),
    })
    return copy(ds)
  },

  async remove(id: Id): Promise<undefined> {
    const ds = find(id)
    if (ds.id === 1) {
      throw new ApiError(409, {
        code: 'RESOURCE_IN_USE',
        message: '该数据源被数据集引用，不能删除',
        details: {
          total: 1,
          references: [{ type: 'DATASET', id: 11, name: '订单明细', ownerId: 2, ownerName: '编辑者' }],
        },
      })
    }
    const store = data()
    store.items = store.items.filter((d) => d.id !== id)
    store.passwords.delete(id)
    return undefined
  },
}
