import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import {
  createDatasource,
  deleteDatasource,
  getDatasource,
  getDatasourceAccess,
  listDatasources,
  listSourceColumns,
  listSourceTables,
  previewSourceTable,
  syncDatasourceMetadata,
  testDatasourceConnection,
  updateDatasource,
  updateDatasourceAccess,
} from '../datasources'
import { ApiError } from '../../errors'
import type { DatasourceType, RequestBody } from '../../types'
import { allEditorsAccess, datasourcePage, readerDatasource, writerDatasource } from '../../../test/fixtures/datasources'
import { failedSync, productColumns, productsPreview, sampleTables } from '../../../test/fixtures/metadata'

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

  it('getDatasourceAccess and updateDatasourceAccess use /datasources/{id}/access (US-95)', async () => {
    fetchMock.mockResolvedValueOnce(json(200, allEditorsAccess)).mockResolvedValueOnce(json(200, allEditorsAccess))
    const body = { accessMode: 'GRANTED' as const, userIds: [2, 5], version: 3 }

    expect(await getDatasourceAccess(2)).toEqual(allEditorsAccess)
    await updateDatasourceAccess(2, body)

    expect(call(0)).toMatchObject({ url: '/api/datasources/2/access', method: 'GET' })
    expect(call(1)).toEqual({ url: '/api/datasources/2/access', method: 'PUT', body })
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

describe('metadata endpoints (US-16, US-17)', () => {
  it('syncDatasourceMetadata POSTs to /sync without a body and returns the status, also when it failed', async () => {
    fetchMock.mockResolvedValue(json(200, failedSync))

    expect(await syncDatasourceMetadata(1)).toEqual(failedSync)
    expect(call()).toEqual({ url: '/api/datasources/1/sync', method: 'POST', body: undefined })
    expect((fetchMock.mock.calls[0][1]?.headers as Record<string, string>)['X-XSRF-TOKEN']).toBe('t1')
  })

  it('listSourceTables GETs /tables with the optional filters and the signal', async () => {
    fetchMock.mockImplementation(() => Promise.resolve(json(200, sampleTables)))
    const controller = new AbortController()

    expect(await listSourceTables(1, {}, controller.signal)).toEqual(sampleTables)
    await listSourceTables(1, { q: 'order', schema: 'sample' })

    expect(call(0)).toMatchObject({ url: '/api/datasources/1/tables', method: 'GET' })
    expect(fetchMock.mock.calls[0][1]?.signal).toBe(controller.signal)
    expect(call(1).url).toBe('/api/datasources/1/tables?q=order&schema=sample')
  })

  it('listSourceColumns and previewSourceTable pass schema and table as query parameters', async () => {
    fetchMock.mockResolvedValueOnce(json(200, productColumns)).mockResolvedValueOnce(json(200, productsPreview))

    expect(await listSourceColumns(1, { schema: 'sample', table: '备注 表' })).toEqual(productColumns)
    expect(await previewSourceTable(1, { schema: 'sample', table: 'products' })).toEqual(productsPreview)

    expect(call(0)).toMatchObject({
      url: '/api/datasources/1/columns?schema=sample&table=%E5%A4%87%E6%B3%A8+%E8%A1%A8',
      method: 'GET',
    })
    expect(call(1)).toMatchObject({ url: '/api/datasources/1/table-preview?schema=sample&table=products', method: 'GET' })
  })

  it('previewSourceTable rejects with 502 QUERY_FAILED as an ApiError', async () => {
    fetchMock.mockResolvedValue(json(502, { code: 'QUERY_FAILED', message: '数据源执行查询出错', requestId: 'r2' }))
    const err = await previewSourceTable(1, { schema: 'sample', table: 'gone' }).catch((e: unknown) => e)
    expect(err).toBeInstanceOf(ApiError)
    expect((err as ApiError).code).toBe('QUERY_FAILED')
  })
})
