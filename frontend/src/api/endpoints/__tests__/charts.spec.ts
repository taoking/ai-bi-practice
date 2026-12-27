import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import {
  createChart,
  deleteChart,
  exportChart,
  getChart,
  getChartData,
  getChartSql,
  listCharts,
  previewChart,
  previewChartSql,
  updateChart,
} from '../charts'
import { chartPage, savedBarChart } from '../../../test/fixtures/charts'
import { generatedSql } from '../../../test/fixtures/generatedSql'
import { barRegionAmount } from '../../../test/fixtures/queryResults'

const fetchMock = vi.fn<(input: RequestInfo | URL, init?: RequestInit) => Promise<Response>>()

beforeEach(() => {
  fetchMock.mockReset()
  vi.stubGlobal('fetch', fetchMock)
})

afterEach(() => {
  vi.unstubAllGlobals()
})

describe('chart endpoints (#146, #147, #148)', () => {
  it('listCharts GETs /charts with query params and signal', async () => {
    fetchMock.mockResolvedValue(
      new Response(JSON.stringify(chartPage), { status: 200, headers: { 'Content-Type': 'application/json' } }),
    )
    const controller = new AbortController()

    expect(
      await listCharts({ page: 2, size: 10, sort: 'name,asc', q: '销售', chartType: 'BAR' }, controller.signal),
    ).toEqual(chartPage)
    const [url, init] = fetchMock.mock.calls[0]
    expect(String(url)).toBe('/api/charts?page=2&size=10&sort=name%2Casc&q=%E9%94%80%E5%94%AE&chartType=BAR')
    expect(init?.method).toBe('GET')
    expect(init?.signal).toBe(controller.signal)
  })

  it('createChart POSTs /charts with name, description and spec', async () => {
    document.cookie = 'XSRF-TOKEN=tok-create; path=/'
    fetchMock.mockResolvedValue(
      new Response(JSON.stringify(savedBarChart), { status: 201, headers: { 'Content-Type': 'application/json' } }),
    )
    const body = { name: savedBarChart.name, description: '按区域统计', spec: savedBarChart.spec }

    expect(await createChart(body)).toEqual(savedBarChart)
    const [url, init] = fetchMock.mock.calls[0]
    expect(String(url)).toBe('/api/charts')
    expect(init?.method).toBe('POST')
    expect(JSON.parse(String(init?.body))).toEqual(body)
  })

  it('exports a saved chart without a body, carrying the CSRF token and reading the preferred filename', async () => {
    document.cookie = 'XSRF-TOKEN=tok-export; path=/'
    fetchMock.mockResolvedValue(new Response('xlsx', {
      headers: {
        'Content-Type': 'application/vnd.openxmlformats-officedocument.spreadsheetml.sheet',
        'Content-Disposition': "attachment; filename=chart.xlsx; filename*=UTF-8''%E5%9B%BE.xlsx",
      },
    }))
    const signal = new AbortController().signal
    expect((await exportChart(7, signal)).filename).toBe('图.xlsx')
    const [url, init] = fetchMock.mock.calls[0]
    expect(url).toBe('/api/charts/7/export')
    expect(init?.method).toBe('POST')
    expect(init?.signal).toBe(signal)
    expect(init?.body).toBeUndefined()
    expect(new Headers(init?.headers).get('X-XSRF-TOKEN')).toBe('tok-export')
  })

  it('getChart GETs /charts/{id} with the signal', async () => {
    fetchMock.mockResolvedValue(
      new Response(JSON.stringify(savedBarChart), { status: 200, headers: { 'Content-Type': 'application/json' } }),
    )
    const controller = new AbortController()

    expect(await getChart(7, controller.signal)).toEqual(savedBarChart)
    const [url, init] = fetchMock.mock.calls[0]
    expect(String(url)).toBe('/api/charts/7')
    expect(init?.method).toBe('GET')
    expect(init?.signal).toBe(controller.signal)
  })

  it('updateChart PUTs /charts/{id} with name, description, spec and version', async () => {
    document.cookie = 'XSRF-TOKEN=tok-update; path=/'
    const updated = { ...savedBarChart, version: 4 }
    fetchMock.mockResolvedValue(
      new Response(JSON.stringify(updated), { status: 200, headers: { 'Content-Type': 'application/json' } }),
    )
    const body = { name: savedBarChart.name, description: null, spec: savedBarChart.spec, version: 3 }

    expect(await updateChart(7, body)).toEqual(updated)
    const [url, init] = fetchMock.mock.calls[0]
    expect(String(url)).toBe('/api/charts/7')
    expect(init?.method).toBe('PUT')
    expect(JSON.parse(String(init?.body))).toEqual(body)
  })

  it('deleteChart DELETEs /charts/{id}', async () => {
    document.cookie = 'XSRF-TOKEN=tok-delete; path=/'
    fetchMock.mockResolvedValue(new Response(null, { status: 204 }))

    expect(await deleteChart(7)).toBeUndefined()
    const [url, init] = fetchMock.mock.calls[0]
    expect(String(url)).toBe('/api/charts/7')
    expect(init?.method).toBe('DELETE')
  })

  it('previewChart POSTs /charts/preview with { spec } and the signal (#147)', async () => {
    document.cookie = 'XSRF-TOKEN=tok-preview; path=/'
    fetchMock.mockResolvedValue(
      new Response(JSON.stringify(barRegionAmount), { status: 200, headers: { 'Content-Type': 'application/json' } }),
    )
    const controller = new AbortController()

    expect(await previewChart({ spec: savedBarChart.spec }, controller.signal)).toEqual(barRegionAmount)
    const [url, init] = fetchMock.mock.calls[0]
    expect(String(url)).toBe('/api/charts/preview')
    expect(init?.method).toBe('POST')
    expect(JSON.parse(String(init?.body))).toEqual({ spec: savedBarChart.spec })
    expect(init?.signal).toBe(controller.signal)
  })

  it('getChartData GETs /charts/{id}/data with the signal', async () => {
    fetchMock.mockResolvedValue(
      new Response(JSON.stringify(barRegionAmount), { status: 200, headers: { 'Content-Type': 'application/json' } }),
    )
    const controller = new AbortController()

    expect(await getChartData(7, controller.signal)).toEqual(barRegionAmount)
    const [url, init] = fetchMock.mock.calls[0]
    expect(String(url)).toBe('/api/charts/7/data')
    expect(init?.method).toBe('GET')
    expect(init?.signal).toBe(controller.signal)
  })

  it('previewChartSql POSTs /charts/preview/sql with { spec } and the signal (#374)', async () => {
    document.cookie = 'XSRF-TOKEN=tok-sql; path=/'
    fetchMock.mockResolvedValue(
      new Response(JSON.stringify(generatedSql), { status: 200, headers: { 'Content-Type': 'application/json' } }),
    )
    const controller = new AbortController()

    expect(await previewChartSql({ spec: savedBarChart.spec }, controller.signal)).toEqual(generatedSql)
    const [url, init] = fetchMock.mock.calls[0]
    expect(String(url)).toBe('/api/charts/preview/sql')
    expect(init?.method).toBe('POST')
    expect(JSON.parse(String(init?.body))).toEqual({ spec: savedBarChart.spec })
    expect(init?.signal).toBe(controller.signal)
  })

  it('getChartSql GETs /charts/{id}/sql with the signal (#374)', async () => {
    fetchMock.mockResolvedValue(
      new Response(JSON.stringify(generatedSql), { status: 200, headers: { 'Content-Type': 'application/json' } }),
    )
    const controller = new AbortController()

    expect(await getChartSql(7, controller.signal)).toEqual(generatedSql)
    const [url, init] = fetchMock.mock.calls[0]
    expect(String(url)).toBe('/api/charts/7/sql')
    expect(init?.method).toBe('GET')
    expect(init?.signal).toBe(controller.signal)
  })
})
