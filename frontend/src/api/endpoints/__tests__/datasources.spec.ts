import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import {
  createDatasource,
  deleteDatasource,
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
