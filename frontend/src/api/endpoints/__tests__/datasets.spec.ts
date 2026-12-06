import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import {
  createSqlDataset,
  createTableDataset,
  deleteDataset,
  dryRunSqlDataset,
  getDataset,
  listDatasetFieldValues,
  listDatasets,
  previewDataset,
  updateDataset,
  updateSqlDatasetSql,
} from '../datasets'
import { ApiError } from '../../errors'
import type { RequestBody } from '../../types'
import {
  datasetPage,
  ordersPreview,
  productsDataset,
  sqlDryRunResult,
  sqlOrdersDataset,
} from '../../../test/fixtures/datasets'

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

describe('dataset endpoints (US-30～32)', () => {
  it('listDatasets GETs /datasets with paging, sort, search and the signal', async () => {
    fetchMock.mockResolvedValue(json(200, datasetPage))
    const controller = new AbortController()

    expect(await listDatasets({ page: 2, size: 10, sort: 'name,asc', q: '订单' }, controller.signal)).toEqual(datasetPage)
    expect(call()).toMatchObject({
      url: '/api/datasets?page=2&size=10&sort=name%2Casc&q=%E8%AE%A2%E5%8D%95',
      method: 'GET',
    })
    expect(fetchMock.mock.calls[0][1]?.signal).toBe(controller.signal)
  })

  it('createTableDataset POSTs the body with the CSRF header', async () => {
    fetchMock.mockResolvedValue(json(201, productsDataset))
    const body: RequestBody<'createTableDataset'> = { name: 'products', datasourceId: 1, schema: 'sample', table: 'products' }

    expect(await createTableDataset(body)).toEqual(productsDataset)
    expect(call()).toEqual({ url: '/api/datasets', method: 'POST', body })
    expect((fetchMock.mock.calls[0][1]?.headers as Record<string, string>)['X-XSRF-TOKEN']).toBe('t1')
  })

  it('getDataset, updateDataset and deleteDataset use /datasets/{id}', async () => {
    fetchMock
      .mockResolvedValueOnce(json(200, productsDataset))
      .mockResolvedValueOnce(json(200, productsDataset))
      .mockResolvedValueOnce(new Response(null, { status: 204 }))
    const update: RequestBody<'updateDataset'> = { name: '商品', version: 3 }

    await getDataset(2)
    await updateDataset(2, update)
    expect(await deleteDataset(2)).toBeUndefined()

    expect(call(0)).toMatchObject({ url: '/api/datasets/2', method: 'GET' })
    expect(call(1)).toEqual({ url: '/api/datasets/2', method: 'PUT', body: update })
    expect(call(2)).toMatchObject({ url: '/api/datasets/2', method: 'DELETE' })
  })

  it('previewDataset GETs /datasets/{id}/preview with the signal', async () => {
    fetchMock.mockResolvedValue(json(200, ordersPreview))
    const controller = new AbortController()

    expect(await previewDataset(1, controller.signal)).toEqual(ordersPreview)
    expect(call()).toMatchObject({ url: '/api/datasets/1/preview', method: 'GET' })
    expect(fetchMock.mock.calls[0][1]?.signal).toBe(controller.signal)
  })

  it('listDatasetFieldValues GETs /datasets/{id}/fields/{fieldId}/values with q and signal (US-35)', async () => {
    const body = { values: ['华东', '华北'], truncated: false }
    fetchMock.mockResolvedValue(json(200, body))
    const controller = new AbortController()

    expect(await listDatasetFieldValues(1, 101, { q: '华' }, controller.signal)).toEqual(body)
    expect(call()).toMatchObject({
      url: '/api/datasets/1/fields/101/values?q=%E5%8D%8E',
      method: 'GET',
    })
    expect(fetchMock.mock.calls[0][1]?.signal).toBe(controller.signal)
  })

  it('409 RESOURCE_IN_USE on delete comes through as ApiError', async () => {
    fetchMock.mockResolvedValue(json(409, { code: 'RESOURCE_IN_USE', message: '被引用', requestId: 'r', details: { total: 0 } }))
    const err = await deleteDataset(2).catch((e: unknown) => e)
    expect(err).toBeInstanceOf(ApiError)
    expect((err as ApiError).code).toBe('RESOURCE_IN_USE')
  })

  it('createSqlDataset POSTs /datasets/sql with CSRF header (US-33)', async () => {
    fetchMock.mockResolvedValue(json(201, sqlOrdersDataset))
    const body: RequestBody<'createSqlDataset'> = {
      name: sqlOrdersDataset.name,
      description: sqlOrdersDataset.description,
      datasourceId: sqlOrdersDataset.datasourceId,
      sql: sqlOrdersDataset.sql!,
    }

    expect(await createSqlDataset(body)).toEqual(sqlOrdersDataset)
    expect(call()).toEqual({ url: '/api/datasets/sql', method: 'POST', body })
    expect((fetchMock.mock.calls[0][1]?.headers as Record<string, string>)['X-XSRF-TOKEN']).toBe('t1')
  })

  it('dryRunSqlDataset POSTs /datasets/sql/dry-run with CSRF header and signal (US-33, US-34)', async () => {
    fetchMock.mockResolvedValue(json(200, sqlDryRunResult))
    const controller = new AbortController()
    const body: RequestBody<'dryRunSql'> = {
      datasourceId: sqlOrdersDataset.datasourceId,
      sql: sqlOrdersDataset.sql!,
    }

    expect(await dryRunSqlDataset(body, controller.signal)).toEqual(sqlDryRunResult)
    expect(call()).toEqual({ url: '/api/datasets/sql/dry-run', method: 'POST', body })
    expect((fetchMock.mock.calls[0][1]?.headers as Record<string, string>)['X-XSRF-TOKEN']).toBe('t1')
    expect(fetchMock.mock.calls[0][1]?.signal).toBe(controller.signal)
  })

  it('updateSqlDatasetSql PUTs /datasets/{id}/sql with sql, version and CSRF header (US-33)', async () => {
    const updated = { ...sqlOrdersDataset, version: 3 }
    fetchMock.mockResolvedValue(json(200, updated))
    const body: RequestBody<'updateDatasetSql'> = {
      sql: 'SELECT region FROM sample.orders',
      version: 2,
    }

    expect(await updateSqlDatasetSql(3, body)).toEqual(updated)
    expect(call()).toEqual({ url: '/api/datasets/3/sql', method: 'PUT', body })
    expect((fetchMock.mock.calls[0][1]?.headers as Record<string, string>)['X-XSRF-TOKEN']).toBe('t1')
  })

  it('422 DATASET_FIELD_IN_USE on updateSqlDatasetSql comes through as ApiError with details', async () => {
    const details = {
      fields: [{ fieldId: 302, columnName: 'total_amount' }],
      references: [{ type: 'CHART', id: 9, name: '区域销售图', ownerId: 2, ownerName: '编辑者' }],
      total: 1,
    }
    fetchMock.mockResolvedValue(
      json(422, { code: 'DATASET_FIELD_IN_USE', message: '字段被引用', requestId: 'r-in-use', details }),
    )
    const err = await updateSqlDatasetSql(3, { sql: 'SELECT region FROM sample.orders', version: 2 }).catch(
      (e: unknown) => e,
    )
    expect(err).toBeInstanceOf(ApiError)
    expect((err as ApiError).code).toBe('DATASET_FIELD_IN_USE')
    expect((err as ApiError).details).toEqual(details)
  })
})
