import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { getChart } from '../charts'
import { savedBarChart } from '../../../test/fixtures/charts'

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
})
