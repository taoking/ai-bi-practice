import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import {
  createDatasource,
  deleteDatasource,
  fixtures,
  getDatasource,
  listDatasources,
  testDatasourceConnection,
  updateDatasource,
} from '../datasources'
import { ApiError } from '../../errors'
import type { DatasourceType, RequestBody } from '../../types'
import { datasourcePage, readerDatasource, writerDatasource } from '../../../test/fixtures/datasources'

const fetchMock = vi.fn<(input: RequestInfo | URL, init?: RequestInit) => Promise<Response>>()

function json(status: number, body: unknown): Response {
  return new Response(JSON.stringify(body), {
    status,
    headers: { 'Content-Type': 'application/json' },
  })
}

beforeEach(() => {
  fetchMock.mockReset()
  vi.stubGlobal('fetch', fetchMock)
  document.cookie = 'XSRF-TOKEN=t1; path=/'
})

afterEach(() => {
  vi.unstubAllGlobals()
})

function call(i = 0): { url: string; method: string; body: unknown } {
  const [url, init] = fetchMock.mock.calls[i]
  return {
    url: String(url),
    method: String(init?.method),
    body: init?.body === undefined ? undefined : JSON.parse(String(init.body)),
  }
}

const createBody = {
  name: '新库',
  type: 'POSTGRESQL' as DatasourceType,
  host: 'sample-pg',
  port: 5432,
  database: 'sample',
  username: 'bi_reader',
  password: 'secret',
  timezone: 'UTC',
} satisfies RequestBody<'createDatasource'>

describe('datasources endpoints (contract paths)', () => {
  it('listDatasources sends the list parameters with the signal', async () => {
    fetchMock.mockResolvedValue(json(200, datasourcePage))
    const controller = new AbortController()

    const page = await listDatasources({ page: 1, size: 20, sort: 'name,asc', q: '示例' }, controller.signal)

    expect(page).toEqual(datasourcePage)
    expect(call().url).toBe('/api/datasources?page=1&size=20&sort=name%2Casc&q=%E7%A4%BA%E4%BE%8B')
    expect(call().method).toBe('GET')
    expect(fetchMock.mock.calls[0][1]?.signal).toBe(controller.signal)
  })

  it('createDatasource POSTs the body', async () => {
    fetchMock.mockResolvedValue(json(201, readerDatasource))
    await createDatasource(createBody)
    expect(call()).toEqual({ url: '/api/datasources', method: 'POST', body: createBody })
  })

  it('testDatasourceConnection POSTs to /connection-test and returns the result even when it failed', async () => {
    const failed = { success: false, failure: { reason: 'AUTH_FAILED', message: '认证失败' } }
    fetchMock.mockResolvedValue(json(200, failed))
    const body = { datasourceId: 2, type: 'POSTGRESQL' as const, host: 'h', database: 'd', username: 'u' }

    expect(await testDatasourceConnection(body)).toEqual(failed)
    expect(call()).toEqual({ url: '/api/datasources/connection-test', method: 'POST', body })
  })

  it('getDatasource, updateDatasource and deleteDatasource use /datasources/{id}', async () => {
    fetchMock
      .mockResolvedValueOnce(json(200, writerDatasource))
      .mockResolvedValueOnce(json(200, writerDatasource))
      .mockResolvedValueOnce(new Response(null, { status: 204 }))
    const update = { ...createBody, version: 2 }

    await getDatasource(2)
    await updateDatasource(2, update)
    expect(await deleteDatasource(2)).toBeUndefined()

    expect(call(0)).toMatchObject({ url: '/api/datasources/2', method: 'GET' })
    expect(call(1)).toEqual({ url: '/api/datasources/2', method: 'PUT', body: update })
    expect(call(2)).toMatchObject({ url: '/api/datasources/2', method: 'DELETE' })
  })

  it('passes 422 DATASOURCE_* errors through as ApiError with details', async () => {
    fetchMock.mockResolvedValue(
      json(422, {
        code: 'DATASOURCE_WRITE_RISK_UNACKNOWLEDGED',
        message: '需确认风险',
        requestId: 'r1',
        details: { level: 'WRITABLE', findings: [{ code: 'TABLE_WRITE', message: 'x' }] },
      }),
    )
    const err = await createDatasource(createBody).catch((e: unknown) => e)
    expect(err).toBeInstanceOf(ApiError)
    expect((err as ApiError).details).toEqual({ level: 'WRITABLE', findings: [{ code: 'TABLE_WRITE', message: 'x' }] })
  })
})

// The fake server used by `npm run dev:fixtures` (no fetch involved).
describe('datasources fixtures', () => {
  beforeEach(() => fixtures.reset())

  async function rejection(p: Promise<unknown>): Promise<ApiError> {
    const e = await p.catch((err: unknown) => err)
    expect(e).toBeInstanceOf(ApiError)
    return e as ApiError
  }

  it('lists, searches by name and sorts', async () => {
    const all = await fixtures.list({ sort: 'name,asc' })
    expect(all.total).toBe(2)
    expect(all.items.map((d) => d.name)).toEqual(['示例库（写账号）', '示例库（只读）'].sort())
    const found = await fixtures.list({ q: '只读' })
    expect(found.items.map((d) => d.id)).toEqual([1])
  })

  it.each([
    ['bi_reader', 'READ_ONLY'],
    ['bi_writer', 'WRITABLE'],
    ['postgres', 'SUPERUSER'],
    ['someone', 'UNKNOWN'],
  ])('connection test: %s → %s', async (username, level) => {
    const result = await fixtures.test({ ...createBody, username })
    expect(result.success).toBe(true)
    expect(result.privilege?.level).toBe(level)
  })

  it.each([
    [{ host: 'nowhere' }, 'HOST_UNREACHABLE'],
    [{ host: 'slow-db' }, 'TIMEOUT'],
    [{ host: 'metadb' }, 'TARGET_FORBIDDEN'],
    [{ password: 'wrong' }, 'AUTH_FAILED'],
    [{ database: 'nope' }, 'DATABASE_NOT_FOUND'],
  ])('connection test %j fails with %s', async (change, reason) => {
    const result = await fixtures.test({ ...createBody, ...change })
    expect(result).toMatchObject({ success: false, failure: { reason } })
  })

  it('connection test of a saved datasource with an empty password uses the stored one', async () => {
    const result = await fixtures.test({ ...createBody, password: undefined, datasourceId: 1 })
    expect(result.success).toBe(true)
    const err = await rejection(fixtures.test({ ...createBody, password: undefined }))
    expect(err.code).toBe('VALIDATION_FAILED')
  })

  it.each([
    [{ host: 'localhost' }],
    [{ host: 'SAMPLE-PG' }],
    [{ port: 5433 }],
    [{ database: 'other' }],
    [{ username: 'bi_reader' }],
    [{ type: 'MYSQL' as DatasourceType }],
  ])('connection test with the stored password and a changed target %j → REENTRY_REQUIRED', async (change) => {
    const body = { ...createBody, username: 'bi_writer', password: undefined, datasourceId: 2, ...change }
    const err = await rejection(fixtures.test(body))
    expect(err.status).toBe(400)
    expect(err.fieldErrors).toEqual([expect.objectContaining({ field: 'password', code: 'REENTRY_REQUIRED' })])
    // A typed password is used as is, whatever the target.
    await expect(fixtures.test({ ...body, password: 'secret', type: 'POSTGRESQL' })).resolves.toHaveProperty('success')
  })

  it('create follows the US-12 rules', async () => {
    expect((await rejection(fixtures.create({ ...createBody, username: 'postgres' }))).code).toBe(
      'DATASOURCE_SUPERUSER_FORBIDDEN',
    )
    const risk = await rejection(fixtures.create({ ...createBody, username: 'bi_writer' }))
    expect(risk.code).toBe('DATASOURCE_WRITE_RISK_UNACKNOWLEDGED')
    expect(risk.details).toMatchObject({ level: 'WRITABLE' })
    expect((await rejection(fixtures.create({ ...createBody, host: 'metadb' }))).code).toBe(
      'DATASOURCE_TARGET_FORBIDDEN',
    )
    expect((await rejection(fixtures.create({ ...createBody, password: 'wrong' }))).details).toEqual({
      reason: 'AUTH_FAILED',
    })
    expect((await rejection(fixtures.create({ ...createBody, name: '示例库（只读）' }))).code).toBe('DUPLICATE_NAME')

    const saved = await fixtures.create({ ...createBody, username: 'bi_writer', acknowledgeWriteRisk: true })
    expect(saved.privilege.level).toBe('WRITABLE')
    expect(saved.writeRiskAcknowledgement).not.toBeNull()
    expect(saved).not.toHaveProperty('password')
  })

  it('update checks version and type, and re-checks only when the connection changed', async () => {
    const base = { ...createBody, name: writerDatasource.name, username: 'bi_writer', password: undefined }
    expect((await rejection(fixtures.update(2, { ...base, version: 0 }))).code).toBe('VERSION_CONFLICT')
    expect((await rejection(fixtures.update(2, { ...base, type: 'MYSQL', version: 2 }))).fieldErrors[0].code).toBe(
      'IMMUTABLE',
    )
    // Name only: no re-check, so no acknowledgement needed.
    const renamed = await fixtures.update(2, { ...base, name: '改名', timezone: 'Asia/Shanghai', version: 2 })
    expect(renamed.version).toBe(3)
    // Changed target without a password: re-entry required, checked before the name.
    const reentry = await rejection(fixtures.update(2, { ...base, name: '示例库（只读）', host: 'localhost', version: 3 }))
    expect(reentry.fieldErrors).toEqual([expect.objectContaining({ field: 'password', code: 'REENTRY_REQUIRED' })])
    // New password: re-check, acknowledgement needed again.
    expect((await rejection(fixtures.update(2, { ...base, name: '改名', password: 'p2', version: 3 }))).code).toBe(
      'DATASOURCE_WRITE_RISK_UNACKNOWLEDGED',
    )
  })

  it('delete: datasource 1 is in use, others go away', async () => {
    const err = await rejection(fixtures.remove(1))
    expect(err.code).toBe('RESOURCE_IN_USE')
    await fixtures.remove(2)
    expect((await rejection(fixtures.get(2))).code).toBe('NOT_FOUND')
  })
})
