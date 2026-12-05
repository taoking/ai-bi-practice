import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { getChart, previewChart } from '../charts'
import { savedBarChart } from '../../../test/fixtures/charts'
import { barRegionAmount } from '../../../test/fixtures/queryResults'

const fetchMock = vi.fn<(input: RequestInfo | URL, init?: RequestInit) => Promise<Response>>()

beforeEach(() => {
  fetchMock.mockReset()
  vi.stubGlobal('fetch', fetchMock)
})

afterEach(() => {
  vi.unstubAllGlobals()
})

describe('chart endpoints (#146)', () => {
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
})
