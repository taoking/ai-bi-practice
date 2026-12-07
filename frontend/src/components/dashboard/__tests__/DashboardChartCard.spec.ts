// Unit tests for DashboardChartCard.vue (PRD US-60, US-47, US-63):
// independent fetch, AbortController cancellation, data-render-state, data-no-drag,
// ignoredFilterIds and stale-filterId 400 detection, unsaved chart preview fallback.
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { flushPromises, mount, type VueWrapper } from '@vue/test-utils'
import { ApiError } from '../../../api/errors'
import type { QueryResult } from '../../../api/types'
import { savedBarChart } from '../../../test/fixtures/charts'
import { barRegionAmount } from '../../../test/fixtures/queryResults'
import DashboardChartCard from '../DashboardChartCard.vue'

interface FakeChart {
  setOption: ReturnType<typeof vi.fn>
  resize: ReturnType<typeof vi.fn>
  dispose: ReturnType<typeof vi.fn>
  finish(): void
}
const fakeCharts: FakeChart[] = []
vi.mock('../../chart/echarts', () => ({
  init: () => {
    const handlers: Record<string, (() => void)[]> = {}
    const chart: FakeChart & { on(event: string, fn: () => void): void } = {
      setOption: vi.fn(),
      resize: vi.fn(),
      dispose: vi.fn(),
      on: (event, fn) => {
        ;(handlers[event] ??= []).push(fn)
      },
      finish: () => handlers.finished?.forEach((fn) => fn()),
    }
    fakeCharts.push(chart)
    return chart
  },
}))

const api = vi.hoisted(() => ({
  getChart: vi.fn(),
  getChartData: vi.fn(),
  getDashboardChartData: vi.fn(),
}))
vi.mock('../../../api/endpoints/charts', () => ({
  getChart: api.getChart,
  getChartData: api.getChartData,
}))
vi.mock('../../../api/endpoints/dashboards', () => ({
  getDashboardChartData: api.getDashboardChartData,
}))

let wrapper: VueWrapper

beforeEach(() => {
  vi.clearAllMocks()
  fakeCharts.length = 0
  api.getChart.mockResolvedValue(savedBarChart)
  api.getChartData.mockResolvedValue(barRegionAmount)
  api.getDashboardChartData.mockResolvedValue(barRegionAmount)
})

afterEach(() => {
  wrapper?.unmount()
  document.body.innerHTML = ''
})

describe('DashboardChartCard', () => {
  it('fetches spec + dashboard chart data, marks data-no-drag, and reaches data-render-state=ready', async () => {
    wrapper = mount(DashboardChartCard, {
      props: {
        dashboardId: 10,
        chartId: 7,
        filterValues: [{ filterId: 'f_region', values: ['华东'] }],
      },
      attachTo: document.body,
    })

    expect(wrapper.get('[data-test="dashboard-chart-card-7"]').attributes('data-no-drag')).toBeDefined()
    expect(wrapper.get('[data-testid="chart-container"]').attributes('data-render-state')).toBe('loading')

    await flushPromises()
    expect(api.getChart).toHaveBeenCalledWith(7, expect.any(AbortSignal))
    expect(api.getDashboardChartData).toHaveBeenCalledWith(
      10,
      7,
      { filterValues: [{ filterId: 'f_region', values: ['华东'] }] },
      expect.any(AbortSignal),
    )

    fakeCharts[0]?.finish()
    await flushPromises()
    expect(wrapper.get('[data-testid="chart-container"]').attributes('data-render-state')).toBe('ready')
  })

  it('aborts in-flight data request when filterValues change', async () => {
    const signals: AbortSignal[] = []
    let resolveFirst!: (val: QueryResult) => void
    api.getDashboardChartData
      .mockImplementationOnce((_id: number, _cid: number, _body: unknown, signal?: AbortSignal) => {
        if (signal) signals.push(signal)
        return new Promise<QueryResult>((resolve) => {
          resolveFirst = resolve
        })
      })
      .mockImplementationOnce((_id: number, _cid: number, _body: unknown, signal?: AbortSignal) => {
        if (signal) signals.push(signal)
        return Promise.resolve(barRegionAmount)
      })

    wrapper = mount(DashboardChartCard, {
      props: {
        dashboardId: 10,
        chartId: 7,
        filterValues: [{ filterId: 'f_region', values: ['华东'] }],
      },
      attachTo: document.body,
    })
    await flushPromises()
    expect(signals[0]?.aborted).toBe(false)

    await wrapper.setProps({ filterValues: [{ filterId: 'f_region', values: ['华北'] }] })
    await flushPromises()
    expect(signals[0]?.aborted).toBe(true)

    // Resolving the aborted first request must not overwrite state
    resolveFirst({ ...barRegionAmount, rows: [], rowCount: 0 })
    await flushPromises()
    expect(wrapper.get('[data-testid="chart-container"]').attributes('data-render-state')).not.toBe('empty')
  })

  it('emits stale-filters on non-empty ignoredFilterIds and on 400 stale filterId', async () => {
    api.getDashboardChartData.mockResolvedValueOnce({
      ...barRegionAmount,
      ignoredFilterIds: ['f_region'],
    })

    wrapper = mount(DashboardChartCard, {
      props: {
        dashboardId: 10,
        chartId: 7,
        filterValues: [{ filterId: 'f_region', values: ['华东'] }],
      },
      attachTo: document.body,
    })
    await flushPromises()
    expect(wrapper.emitted('stale-filters')?.[0]?.[0]).toEqual({
      reason: 'ignored',
      filterIds: ['f_region'],
    })

    api.getDashboardChartData.mockRejectedValueOnce(
      new ApiError(400, {
        code: 'VALIDATION_FAILED',
        message: '筛选器不存在',
        requestId: 'req-400',
        fieldErrors: [{ field: 'filterValues[0].filterId', code: 'NOT_FOUND', message: '不存在' }],
      }),
    )
    await wrapper.setProps({ refreshKey: 1 })
    await flushPromises()
    expect(wrapper.emitted('stale-filters')?.[1]?.[0]).toEqual({ reason: 'deleted' })
  })

  it('uses getChartData preview endpoint for unsaved cards (persisted=false)', async () => {
    wrapper = mount(DashboardChartCard, {
      props: {
        dashboardId: 10,
        chartId: 7,
        filterValues: [],
        persisted: false,
      },
      attachTo: document.body,
    })
    await flushPromises()
    expect(api.getChartData).toHaveBeenCalledWith(7, expect.any(AbortSignal))
    expect(api.getDashboardChartData).not.toHaveBeenCalled()
  })
})
