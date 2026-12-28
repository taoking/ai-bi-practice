// Unit tests for DashboardChartCard.vue (PRD US-60, US-47, US-63):
// independent fetch, AbortController cancellation, data-render-state, data-no-drag,
// ignoredFilterIds and stale-filterId 400 detection, unsaved chart preview fallback.
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { flushPromises, mount, type VueWrapper } from '@vue/test-utils'
import { ApiError } from '../../../api/errors'
import type { QueryResult } from '../../../api/types'
import { savedBarChart } from '../../../test/fixtures/charts'
import { savedCustomersKpiChart } from '../../../test/fixtures/dashboards'
import { barRegionAmount, kpiTarget } from '../../../test/fixtures/queryResults'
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

function kpiChart(target: number) {
  return { ...savedCustomersKpiChart, spec: { ...savedCustomersKpiChart.spec, options: { target } } }
}

function kpiResult(value: number): QueryResult {
  return { ...kpiTarget, rows: [[value]] }
}

function deferred<T>() {
  let resolve!: (value: T) => void
  const promise = new Promise<T>((finish) => { resolve = finish })
  return { promise, resolve }
}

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
  it('publishes an independent snapshot of nested filter values and selections', async () => {
    const values = ['华北']
    const selections = [{ fieldId: 101, value: '华北' }]
    wrapper = mount(DashboardChartCard, {
      props: {
        dashboardId: 10, chartId: 7,
        filterValues: [{ filterId: 'f_region', values }],
        crossFilters: [{ sourceChartId: 8, selections }],
      },
    })
    await flushPromises()
    values[0] = selections[0].value = '华东'
    expect(wrapper.emitted('frame')![0][0]).toMatchObject({
      request: {
        filterValues: [{ filterId: 'f_region', values: ['华北'] }],
        crossFilters: [{ sourceChartId: 8, selections: [{ fieldId: 101, value: '华北' }] }],
      },
    })
  })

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

  it('refreshes a changed KPI target and publishes it with data from the same refresh', async () => {
    const refreshed = deferred<QueryResult>()
    api.getChart.mockResolvedValueOnce(kpiChart(100)).mockResolvedValueOnce(kpiChart(200))
    api.getDashboardChartData.mockResolvedValueOnce(kpiResult(50)).mockReturnValueOnce(refreshed.promise)

    wrapper = mount(DashboardChartCard, {
      props: { dashboardId: 10, chartId: savedCustomersKpiChart.id, filterValues: [] },
      attachTo: document.body,
    })
    await flushPromises()
    expect(wrapper.get('[data-testid="kpi-target"]').text()).toBe('100')

    await wrapper.setProps({ refreshKey: 1 })
    await flushPromises()
    expect(api.getChart).toHaveBeenCalledTimes(2)
    expect(wrapper.get('[data-testid="chart-container"]').attributes('data-render-state')).toBe('loading')
    expect(wrapper.get('[data-testid="kpi-target"]').text()).toBe('100')
    expect(wrapper.get('[data-testid="kpi-value"]').text()).toBe('50')

    refreshed.resolve(kpiResult(180))
    await flushPromises()
    expect(wrapper.get('[data-testid="chart-container"]').attributes('data-render-state')).toBe('ready')
    expect(wrapper.get('[data-testid="kpi-target"]').text()).toBe('200')
    expect(wrapper.get('[data-testid="kpi-value"]').text()).toBe('180')
    expect(wrapper.get('[data-testid="kpi-rate"]').text()).toBe('90.0%')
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
    expect(api.getChart).toHaveBeenCalledTimes(1)

    // Resolving the aborted first request must not overwrite state
    resolveFirst({ ...barRegionAmount, rows: [], rowCount: 0 })
    await flushPromises()
    expect(wrapper.get('[data-testid="chart-container"]').attributes('data-render-state')).not.toBe('empty')
  })

  it('keeps the newest manual refresh when both responses from an earlier refresh arrive late', async () => {
    const priorSpec = deferred<ReturnType<typeof kpiChart>>()
    const priorData = deferred<QueryResult>()
    const latestSpec = deferred<ReturnType<typeof kpiChart>>()
    api.getChart.mockResolvedValueOnce(kpiChart(100))
      .mockReturnValueOnce(priorSpec.promise)
      .mockReturnValueOnce(latestSpec.promise)
    api.getDashboardChartData.mockResolvedValueOnce(kpiResult(50))
      .mockReturnValueOnce(priorData.promise)
      .mockResolvedValueOnce(kpiResult(270))

    wrapper = mount(DashboardChartCard, {
      props: { dashboardId: 10, chartId: savedCustomersKpiChart.id, filterValues: [] },
    })
    await flushPromises()
    await wrapper.setProps({ refreshKey: 1 })
    await wrapper.setProps({ refreshKey: 2 })
    await flushPromises()

    expect(api.getChart.mock.calls[1][1].aborted).toBe(true)
    expect(api.getDashboardChartData.mock.calls[1][3].aborted).toBe(true)
    expect(wrapper.get('[data-testid="kpi-value"]').text()).toBe('50')
    latestSpec.resolve(kpiChart(300))
    await flushPromises()
    expect(wrapper.get('[data-testid="kpi-target"]').text()).toBe('300')
    expect(wrapper.get('[data-testid="kpi-value"]').text()).toBe('270')

    priorData.resolve({ ...kpiResult(120), ignoredFilterIds: ['f_region'] })
    priorSpec.resolve(kpiChart(200))
    await flushPromises()
    expect(wrapper.get('[data-testid="kpi-target"]').text()).toBe('300')
    expect(wrapper.get('[data-testid="kpi-value"]').text()).toBe('270')
    expect(wrapper.emitted('stale-filters')).toBeUndefined()
  })

  it('reuses a pending spec read when changing filters replaces refresh data', async () => {
    const refreshed = deferred<ReturnType<typeof kpiChart>>()
    const unfiltered = deferred<QueryResult>()
    api.getChart.mockResolvedValueOnce(kpiChart(100)).mockReturnValueOnce(refreshed.promise)
    api.getDashboardChartData.mockResolvedValueOnce(kpiResult(50))
      .mockReturnValueOnce(unfiltered.promise)
      .mockResolvedValueOnce(kpiResult(160))

    wrapper = mount(DashboardChartCard, {
      props: { dashboardId: 10, chartId: savedCustomersKpiChart.id, filterValues: [] },
    })
    await flushPromises()
    await wrapper.setProps({ refreshKey: 1 })
    const filterValues = [{ filterId: 'f_region', values: ['华东'] }]
    await wrapper.setProps({ filterValues })
    await flushPromises()

    expect(api.getChart).toHaveBeenCalledTimes(2)
    expect(api.getChart.mock.calls[1][1].aborted).toBe(false)
    expect(api.getDashboardChartData.mock.calls[1][3].aborted).toBe(true)
    expect(api.getDashboardChartData).toHaveBeenLastCalledWith(
      10, savedCustomersKpiChart.id, { filterValues }, expect.any(AbortSignal),
    )
    expect(wrapper.get('[data-testid="kpi-target"]').text()).toBe('100')
    expect(wrapper.get('[data-testid="kpi-value"]').text()).toBe('50')

    refreshed.resolve(kpiChart(200))
    unfiltered.resolve(kpiResult(180))
    await flushPromises()
    expect(wrapper.get('[data-testid="kpi-target"]').text()).toBe('200')
    expect(wrapper.get('[data-testid="kpi-value"]').text()).toBe('160')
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

  describe('cross filters (US-64)', () => {
    const crossFilters = [
      { sourceChartId: 8, selections: [{ fieldId: 101, value: '华东' }] },
      { sourceChartId: 12, selections: [{ fieldId: 102, timeGrain: 'MONTH' as const, value: '2026-03-01' }] },
    ]
    const mountCard = async (props: Record<string, unknown> = {}) => {
      wrapper = mount(DashboardChartCard, {
        props: { dashboardId: 10, chartId: 7, filterValues: [], crossFilters, ...props },
        attachTo: document.body,
      })
      await flushPromises()
    }
    const badRequest = (field: string) =>
      new ApiError(400, { code: 'VALIDATION_FAILED', message: '参数错误', fieldErrors: [{ field, code: 'NOT_FOUND', message: '' }] })

    it('sends them, and fetches again only when they change', async () => {
      await mountCard()
      expect(api.getDashboardChartData).toHaveBeenCalledWith(10, 7, { filterValues: [], crossFilters }, expect.any(AbortSignal))
      await wrapper.setProps({ crossFilters: structuredClone(crossFilters) })
      expect(api.getDashboardChartData).toHaveBeenCalledTimes(1)
      await wrapper.setProps({ crossFilters: [] })
      await flushPromises()
      expect(api.getDashboardChartData).toHaveBeenCalledTimes(2)
      expect(api.getDashboardChartData.mock.calls[1][2]).toStrictEqual({ filterValues: [] })
      expect(api.getChart).toHaveBeenCalledTimes(1)
    })

    it('reports ignored sources, not as stale filters', async () => {
      api.getDashboardChartData.mockResolvedValueOnce({ ...barRegionAmount, ignoredFilterIds: [], ignoredCrossFilterChartIds: [12] })
      await mountCard()
      expect(wrapper.emitted('stale-cross-filters')).toEqual([[[12]]])
      expect(wrapper.emitted('stale-filters')).toBeUndefined()
    })

    it.each([
      ['crossFilters[1].sourceChartId', [12]],
      ['crossFilters[0].selections[0].fieldId', [8]],
      ['crossFilters[1].selections[0].value', [12]],
    ])('reports the source of a 400 on %s', async (field, sources) => {
      api.getDashboardChartData.mockRejectedValueOnce(badRequest(field))
      await mountCard()
      expect(wrapper.emitted('stale-cross-filters')).toEqual([[sources]])
    })

    it('does not take other errors for a changed configuration', async () => {
      api.getDashboardChartData.mockRejectedValueOnce(badRequest('filterValues[0].values[0]'))
      await mountCard()
      expect(wrapper.emitted('stale-cross-filters')).toBeUndefined()
    })

    it('reports what it shows, and nothing once it is gone', async () => {
      const onFrame = vi.fn()
      await mountCard({ onFrame })
      expect(onFrame.mock.calls).toEqual([[{ spec: savedBarChart.spec, result: barRegionAmount, request: { filterValues: [], crossFilters } }]])
      wrapper.unmount()
      expect(onFrame.mock.lastCall).toEqual([null])
    })

    it('says when cross filtering was stopped', async () => {
      await mountCard()
      expect(wrapper.find('[data-test="card-cross-filter-stale-7"]').exists()).toBe(false)
      await wrapper.setProps({ crossFilterStale: true })
      expect(wrapper.get('[data-test="card-cross-filter-stale-7"]').text()).toBe('联动已停用，图表的维度有改动')
    })
  })

  describe('retries while the data source is busy (#475)', () => {
    const busy = () => new ApiError(503, { code: 'QUERY_BUSY', message: '数据源繁忙，请稍后再试', requestId: 'req-503' })
    const mountKpi = async (props: Record<string, unknown> = {}) => {
      wrapper = mount(DashboardChartCard, {
        props: { dashboardId: 10, chartId: savedCustomersKpiChart.id, filterValues: [], ...props },
      })
      await flushPromises()
    }
    const pass = async (ms: number) => {
      await vi.advanceTimersByTimeAsync(ms)
      await flushPromises()
    }
    const state = () => wrapper.get('[data-testid="chart-container"]').attributes('data-render-state')
    const kpiValue = () => wrapper.get('[data-testid="kpi-value"]').text()
    const filterValues = [{ filterId: 'f_region', values: ['华东'] }]

    beforeEach(() => {
      vi.useFakeTimers({ toFake: ['setTimeout', 'clearTimeout'] })
      vi.spyOn(Math, 'random').mockReturnValue(0)
      api.getChart.mockResolvedValue(kpiChart(100))
    })
    afterEach(() => {
      vi.useRealTimers()
      vi.restoreAllMocks()
      // Also drops responses a failed test left in the queue.
      Object.values(api).forEach((fn) => fn.mockReset())
    })

    it('keeps loading, waits longer each time, and shows the result with the same request', async () => {
      api.getDashboardChartData
        .mockRejectedValueOnce(busy())
        .mockRejectedValueOnce(busy())
        .mockResolvedValueOnce(kpiResult(80))
      await mountKpi({ filterValues })
      expect(state()).toBe('loading')
      await pass(999)
      expect(api.getDashboardChartData).toHaveBeenCalledTimes(1)
      await pass(1)
      expect(api.getDashboardChartData).toHaveBeenCalledTimes(2)
      expect(state()).toBe('loading')
      await pass(2999)
      expect(api.getDashboardChartData).toHaveBeenCalledTimes(2)
      await pass(1)
      expect(state()).toBe('ready')
      expect(kpiValue()).toBe('80')
      expect(api.getDashboardChartData.mock.calls.map((call) => call[2])).toEqual(Array(3).fill({ filterValues }))
      expect(api.getChart).toHaveBeenCalledTimes(1)
    })

    it('spreads the retries of several cards', async () => {
      vi.mocked(Math.random).mockReturnValue(0.5)
      api.getDashboardChartData.mockRejectedValueOnce(busy()).mockResolvedValueOnce(kpiResult(80))
      await mountKpi()
      await pass(1249)
      expect(api.getDashboardChartData).toHaveBeenCalledTimes(1)
      await pass(1)
      expect(api.getDashboardChartData).toHaveBeenCalledTimes(2)
    })

    it('shows the error after two retries, and starts over with the next refresh', async () => {
      api.getDashboardChartData.mockRejectedValue(busy())
      await mountKpi()
      await pass(1000)
      expect(state()).toBe('loading')
      await pass(3000)
      expect(state()).toBe('error')
      expect(wrapper.text()).toContain('数据源繁忙，请稍后再试')
      expect(wrapper.text()).toContain('req-503')
      await pass(60_000)
      expect(api.getDashboardChartData).toHaveBeenCalledTimes(3)

      await wrapper.setProps({ refreshKey: 1 })
      await flushPromises()
      expect(state()).toBe('loading')
      api.getDashboardChartData.mockResolvedValue(kpiResult(80))
      await pass(1000)
      expect(kpiValue()).toBe('80')
    })

    it('keeps the previous chart while retrying a refresh', async () => {
      api.getDashboardChartData.mockResolvedValueOnce(kpiResult(50)).mockRejectedValueOnce(busy()).mockResolvedValueOnce(kpiResult(80))
      await mountKpi()
      await wrapper.setProps({ refreshKey: 1 })
      await flushPromises()
      expect(state()).toBe('loading')
      expect(kpiValue()).toBe('50')
      await pass(1000)
      expect(kpiValue()).toBe('80')
    })

    it('drops a waiting retry when a newer request replaces it', async () => {
      const latest = deferred<QueryResult>()
      api.getDashboardChartData.mockRejectedValueOnce(busy()).mockReturnValueOnce(latest.promise)
      await mountKpi()
      await pass(500)
      await wrapper.setProps({ filterValues })
      expect(vi.getTimerCount()).toBe(0)
      await pass(60_000)
      expect(api.getDashboardChartData).toHaveBeenCalledTimes(2)
      expect(state()).toBe('loading')
      latest.resolve(kpiResult(80))
      await flushPromises()
      expect(state()).toBe('ready')
      expect(kpiValue()).toBe('80')
      expect(wrapper.emitted('frame')).toHaveLength(1)
    })

    it('ignores the late answer of a retry that was replaced', async () => {
      const retried = deferred<QueryResult>()
      api.getDashboardChartData
        .mockRejectedValueOnce(busy())
        .mockReturnValueOnce(retried.promise)
        .mockResolvedValueOnce(kpiResult(80))
      await mountKpi()
      await pass(1000)
      await wrapper.setProps({ filterValues })
      await flushPromises()
      expect(api.getDashboardChartData.mock.calls[1][3].aborted).toBe(true)
      retried.resolve({ ...kpiResult(50), ignoredFilterIds: ['f_region'], ignoredCrossFilterChartIds: [8] })
      await flushPromises()
      expect(kpiValue()).toBe('80')
      expect(wrapper.emitted('stale-filters')).toBeUndefined()
      expect(wrapper.emitted('stale-cross-filters')).toBeUndefined()
    })

    it('does not start waiting when the replaced request reports busy late', async () => {
      let rejectFirst!: (e: unknown) => void
      api.getDashboardChartData
        .mockReturnValueOnce(new Promise((_, reject) => (rejectFirst = reject)))
        .mockResolvedValueOnce(kpiResult(80))
      await mountKpi()
      await wrapper.setProps({ filterValues })
      await flushPromises()
      rejectFirst(busy())
      await flushPromises()
      expect(vi.getTimerCount()).toBe(0)
      expect(kpiValue()).toBe('80')
    })

    it('stops when unmounted', async () => {
      api.getDashboardChartData.mockRejectedValue(busy())
      await mountKpi()
      wrapper.unmount()
      expect(vi.getTimerCount()).toBe(0)
      await pass(60_000)
      expect(api.getDashboardChartData).toHaveBeenCalledTimes(1)
    })

    it.each(['QUERY_TIMEOUT', 'DATASOURCE_UNAVAILABLE', 'QUERY_FAILED'] as const)('does not retry %s', async (code) => {
      api.getDashboardChartData.mockRejectedValue(new ApiError(503, { code, message: '取数失败' }))
      await mountKpi()
      expect(state()).toBe('error')
      await pass(60_000)
      expect(api.getDashboardChartData).toHaveBeenCalledTimes(1)
    })

    it('stops when a retry fails with another error, and still reports a changed configuration', async () => {
      const crossFilters = [{ sourceChartId: 8, selections: [{ fieldId: 101, value: '华东' }] }]
      api.getDashboardChartData.mockRejectedValueOnce(busy()).mockRejectedValue(
        new ApiError(400, {
          code: 'VALIDATION_FAILED',
          message: '参数错误',
          fieldErrors: [{ field: 'crossFilters[0].sourceChartId', code: 'NOT_FOUND', message: '' }],
        }),
      )
      await mountKpi({ crossFilters })
      expect(wrapper.emitted('stale-cross-filters')).toBeUndefined()
      await pass(1000)
      expect(state()).toBe('error')
      expect(wrapper.emitted('stale-cross-filters')).toEqual([[[8]]])
      await pass(60_000)
      expect(api.getDashboardChartData).toHaveBeenCalledTimes(2)
    })

    it('shows a spec error at once instead of retrying the data', async () => {
      api.getChart.mockRejectedValue(new ApiError(404, { code: 'NOT_FOUND', message: '图表不存在' }))
      let rejectData!: (e: unknown) => void
      api.getDashboardChartData.mockReturnValueOnce(new Promise((_, reject) => (rejectData = reject)))
      await mountKpi()
      rejectData(busy())
      await flushPromises()
      expect(state()).toBe('error')
      expect(wrapper.text()).toContain('图表不存在')
      expect(vi.getTimerCount()).toBe(0)
    })

    it.each([
      { waiting: 'first', elapsed: 0, requests: 1 },
      { waiting: 'second', elapsed: 1000, requests: 2 },
    ])('ends the $waiting wait at once when the spec fails meanwhile', async ({ elapsed, requests }) => {
      let rejectSpec!: (e: unknown) => void
      api.getChart.mockReturnValueOnce(new Promise((_, reject) => (rejectSpec = reject)))
      api.getDashboardChartData.mockRejectedValue(busy())
      await mountKpi()
      await pass(elapsed)
      expect(state()).toBe('loading')
      expect(vi.getTimerCount()).toBe(1)

      rejectSpec(new ApiError(404, { code: 'NOT_FOUND', message: '图表不存在' }))
      await flushPromises()
      expect(state()).toBe('error')
      expect(wrapper.text()).toContain('图表不存在')
      expect(vi.getTimerCount()).toBe(0)
      await pass(60_000)
      expect(api.getDashboardChartData).toHaveBeenCalledTimes(requests)
    })

    it('also covers cards that are not saved yet', async () => {
      api.getChartData.mockRejectedValueOnce(busy()).mockResolvedValueOnce(kpiResult(80))
      await mountKpi({ persisted: false })
      await pass(1000)
      expect(kpiValue()).toBe('80')
    })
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

describe('DashboardChartCard: not visible any more (#644, US-98)', () => {
  const refused = new ApiError(403, { code: 'RESOURCE_NOT_VISIBLE', message: '你没有权限查看这张图表' })
  const mountCard = async (persisted = true) => {
    wrapper = mount(DashboardChartCard, { props: { dashboardId: 10, chartId: 7, filterValues: [], persisted } })
    await flushPromises()
  }

  it.each([
    ['the data', true, () => api.getDashboardChartData.mockRejectedValue(refused)],
    ['the configuration', true, () => api.getChart.mockRejectedValue(refused)],
    ['the data of a card not saved yet', false, () => api.getChartData.mockRejectedValue(refused)],
  ])('%s refused: tells the page once', async (_name, persisted, refuse) => {
    refuse()
    await mountCard(persisted)
    expect(wrapper.emitted('not-visible')).toHaveLength(1)
  })

  it('on a refresh: tells the page and drops what it showed', async () => {
    await mountCard()
    api.getDashboardChartData.mockRejectedValue(refused)
    await wrapper.setProps({ refreshKey: 1 })
    await flushPromises()
    expect(wrapper.emitted('not-visible')).toHaveLength(1)
    expect(wrapper.emitted('frame')!.at(-1)).toEqual([null])
  })

  it('other errors are its own affair', async () => {
    api.getDashboardChartData.mockRejectedValue(new ApiError(403, { code: 'FORBIDDEN', message: 'x' }))
    await mountCard()
    expect(wrapper.emitted('not-visible')).toBeUndefined()
  })
})
