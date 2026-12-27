// Cross filtering on the dashboard page (PRD US-64, US-94, 架构 §3.4): selecting, the tags, which
// charts fetch again, recovery from a changed configuration, view SQL, and the owner's settings.
import { createPinia, setActivePinia } from 'pinia'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { reactive } from 'vue'
import { flushPromises, mount, type VueWrapper } from '@vue/test-utils'
import { ElSelect, ElSwitch } from 'element-plus'
import { ApiError } from '../../../api/errors'
import type { Chart, CrossFilterInput, CurrentUser, Dashboard, DashboardLayoutItem, QueryResult } from '../../../api/types'
import { AddChartDialog, DashboardChartCard, DashboardGrid } from '../../../components/dashboard'
import { useAuthStore } from '../../../stores/auth'
import { savedBarChart, savedTableChart } from '../../../test/fixtures/charts'
import { chartSamples } from '../../../test/fixtures/chartSamples'
import { regionFilter, regionFilterValues, salesDashboard, savedCustomersKpiChart } from '../../../test/fixtures/dashboards'
import { generatedSql } from '../../../test/fixtures/generatedSql'
import { barRegionAmount, kpiTarget, tableAggregate } from '../../../test/fixtures/queryResults'
import { currentUsers } from '../../../test/fixtures/users'
import DashboardView from '../DashboardView.vue'

vi.mock('../../../components/chart/echarts', () => ({
  init: () => {
    const handlers: Record<string, (() => void)[]> = {}
    return {
      setOption: () => handlers.finished?.forEach((fn) => fn()),
      resize: vi.fn(),
      dispose: vi.fn(),
      getZr: () => ({ on: vi.fn(), setCursorStyle: vi.fn() }),
      on: (event: string, ...args: unknown[]) => {
        ;(handlers[event] ??= []).push(args.at(-1) as () => void)
      },
    }
  },
}))
vi.mock('gridstack', () => ({
  GridStack: {
    init: () =>
      new Proxy({}, { get: (_t, key) => (key === 'isIgnoreChangeCB' ? () => false : vi.fn()) }),
  },
}))

const api = vi.hoisted(() => ({
  getDashboard: vi.fn(),
  updateDashboard: vi.fn(),
  deleteDashboard: vi.fn(),
  exportDashboardChart: vi.fn(),
  getDashboardChartData: vi.fn(),
  getDashboardChartSql: vi.fn(),
  listDashboardFilterValues: vi.fn(),
  getChart: vi.fn(),
  getChartData: vi.fn(),
  getChartSql: vi.fn(),
  listCharts: vi.fn(),
}))
vi.mock('../../../api/endpoints/dashboards', () => api)
vi.mock('../../../api/endpoints/charts', () => api)

const routeState = reactive<{ params: Record<string, string>; query: Record<string, string> }>({ params: {}, query: {} })
const ui = vi.hoisted(() => ({
  info: vi.fn(),
  success: vi.fn(),
  warning: vi.fn(),
  confirm: vi.fn(),
  handleApiError: vi.fn(),
  push: vi.fn(),
  replace: vi.fn(),
}))
vi.mock('element-plus', async (importOriginal) => ({
  ...(await importOriginal<typeof import('element-plus')>()),
  ElMessage: { info: ui.info, success: ui.success, warning: ui.warning },
  ElMessageBox: { confirm: ui.confirm },
}))
vi.mock('../../../utils/handleError', () => ({ handleApiError: ui.handleApiError }))
vi.mock('vue-router', async (importOriginal) => ({
  ...(await importOriginal<typeof import('vue-router')>()),
  useRoute: () => routeState,
  useRouter: () => ({ push: ui.push, replace: ui.replace }),
}))

/** `stale` is always there, and no key for "no grain", as the backend sends them. */
const crossFilter = (excludedChartIds: number[] = [], stale = false): DashboardLayoutItem['crossFilter'] => ({
  fields: [{ fieldId: 101 }],
  excludedChartIds,
  stale,
})

const onDashboard = (result: QueryResult): QueryResult => ({
  ...result,
  ignoredFilterIds: [],
  ignoredCrossFilterChartIds: [],
})
const tableResult = onDashboard(tableAggregate)
const barResult = onDashboard(barRegionAmount)
const kpiResult = onDashboard(kpiTarget)

const summaryTable: Chart = {
  ...savedTableChart,
  name: '区域汇总',
  spec: chartSamples.find((s) => s.sample === 'table-aggregate')!.spec,
}

/** Bar 7, summary table 8 and KPI 12 on dataset 1; KPI 9 on dataset 2. 7 and 8 are sources. */
function dashboardWith(layout7 = crossFilter(), layout8 = crossFilter(), overrides: Partial<Dashboard> = {}): Dashboard {
  return {
    ...salesDashboard,
    filters: [regionFilter],
    layout: [
      { chartId: 7, x: 0, y: 0, w: 6, h: 4, crossFilter: layout7 },
      { chartId: 8, x: 6, y: 0, w: 6, h: 4, crossFilter: layout8 },
      { chartId: 9, x: 0, y: 4, w: 4, h: 3, crossFilter: null },
      { chartId: 12, x: 4, y: 4, w: 4, h: 3, crossFilter: null },
    ],
    charts: [
      salesDashboard.charts[0],
      { ...salesDashboard.charts[1], name: '区域汇总' },
      salesDashboard.charts[2],
      { ...salesDashboard.charts[2], id: 12, name: '销售总额', datasetId: 1 },
    ],
    ...overrides,
  }
}

let wrapper: VueWrapper

async function mountView(user: CurrentUser = currentUsers.VIEWER, query: Record<string, string> = {}): Promise<void> {
  const auth = useAuthStore()
  auth.user = user
  auth.loaded = true
  routeState.query = { ...query }
  wrapper = mount(DashboardView, { props: { dashboardId: 10 }, attachTo: document.body })
  await flushPromises()
}

const find = (name: string) => wrapper.find(`[data-test="${name}"]`)
const card = (chartId: number) =>
  wrapper.findAllComponents(DashboardChartCard).find((c) => c.props('chartId') === chartId)!
const container = (chartId: number) => find(`dashboard-chart-card-${chartId}`).get('[data-testid="chart-container"]')

/** Clicks the cell of the summary table (chart 8) showing `text`. */
async function clickCell(text: string): Promise<void> {
  const cell = container(8).findAll('[role="button"]').find((c) => c.text() === text)
  await cell!.trigger('keydown', { key: 'Enter' })
  await flushPromises()
}
async function selectOnBar(value: string | null): Promise<void> {
  card(7).vm.$emit('point-select', [{ fieldId: 101, value }])
  await flushPromises()
}

const forgetRequests = () => api.getDashboardChartData.mockClear()

/** Data requests since the last call or `forgetRequests`: chart ID → cross filters sent. */
function requests(): Record<number, CrossFilterInput[] | undefined> {
  const calls = api.getDashboardChartData.mock.calls
  const sent = Object.fromEntries(calls.map(([, chartId, body]) => [chartId, body.crossFilters]))
  expect(Object.keys(sent)).toHaveLength(calls.length) // Each chart at most once.
  forgetRequests()
  return sent
}
const by = (sourceChartId: number, value: string | null) => ({ sourceChartId, selections: [{ fieldId: 101, value }] })

beforeEach(() => {
  setActivePinia(createPinia())
  vi.clearAllMocks()
  ui.replace.mockImplementation((loc: { query?: Record<string, string> }) => {
    routeState.query = { ...(loc.query ?? {}) }
    return Promise.resolve()
  })
  api.getDashboard.mockResolvedValue(dashboardWith())
  api.updateDashboard.mockImplementation((_id: number, body: Partial<Dashboard> & { version: number }) =>
    Promise.resolve({ ...dashboardWith(), ...body, version: body.version + 1 }),
  )
  api.listDashboardFilterValues.mockResolvedValue(regionFilterValues)
  api.getChart.mockImplementation((id: number) =>
    Promise.resolve(id === 7 ? savedBarChart : id === 8 ? summaryTable : savedCustomersKpiChart),
  )
  api.getDashboardChartData.mockImplementation((_id: number, chartId: number) =>
    Promise.resolve(chartId === 7 ? barResult : chartId === 8 ? tableResult : kpiResult),
  )
  api.getDashboardChartSql.mockResolvedValue({ ...generatedSql, ignoredFilterIds: [], ignoredCrossFilterChartIds: [] })
})

afterEach(() => {
  wrapper?.unmount()
  document.body.innerHTML = ''
})

describe('DashboardView: selecting on a chart (US-64)', () => {
  it('filters the other charts on the dataset, highlights the source, and cancels on a second click', async () => {
    await mountView()
    expect(find('cross-filter-hint').exists()).toBe(true)
    expect(requests()).toEqual({ 7: undefined, 8: undefined, 9: undefined, 12: undefined })

    await clickCell('华东')
    expect(requests()).toEqual({ 7: [by(8, '华东')], 12: [by(8, '华东')] })
    expect(find('cross-filter-tag-8').text()).toContain('区域 = 华东（来自：区域汇总）')
    expect(find('cross-filter-missing-8').exists()).toBe(false)
    expect(container(8).findAll('[aria-pressed="true"]').map((c) => c.text())).toEqual(['华东'])

    // Another part replaces the first one; an empty value can be selected too.
    await clickCell('—')
    expect(requests()).toEqual({ 7: [by(8, null)], 12: [by(8, null)] })
    expect(find('cross-filter-tag-8').text()).toContain('区域 为空')

    await clickCell('—')
    expect(requests()).toEqual({ 7: undefined, 12: undefined })
    expect(find('cross-filter-tag-8').exists()).toBe(false)
    expect(ui.replace).not.toHaveBeenCalled()
  })

  it('lets two sources filter each other, and cancels one from its tag', async () => {
    await mountView()
    forgetRequests()
    await clickCell('华东')
    forgetRequests()
    await selectOnBar('华北')
    expect(requests()).toEqual({ 8: [by(7, '华北')], 12: [by(8, '华东'), by(7, '华北')] })

    await find('cross-filter-remove-8').trigger('click')
    await flushPromises()
    expect(requests()).toEqual({ 7: undefined, 12: [by(7, '华北')] })
    expect(wrapper.findAll('[data-test^="cross-filter-tag-"]')).toHaveLength(1)
  })

  it('does not filter excluded charts', async () => {
    api.getDashboard.mockResolvedValue(dashboardWith(crossFilter(), crossFilter([7])))
    await mountView()
    forgetRequests()
    await clickCell('华东')
    expect(requests()).toEqual({ 12: [by(8, '华东')] })
  })

  it('keeps a selection whose value left the chart, and says so', async () => {
    await mountView()
    await clickCell('华东')
    api.getDashboardChartData.mockImplementation((_id: number, chartId: number) =>
      Promise.resolve(chartId === 8 ? { ...tableResult, rows: [['华北', 1, 1]], rowCount: 1 } : chartId === 7 ? barResult : kpiResult),
    )
    forgetRequests()
    await selectOnBar('华北')
    expect(requests()[12]).toEqual([by(8, '华东'), by(7, '华北')])
    expect(find('cross-filter-missing-8').text()).toBe('当前图上没有这个值')
    expect(find('cross-filter-missing-7').exists()).toBe(false)
    expect(container(8).findAll('[aria-pressed="true"]')).toHaveLength(0)
  })

  it('exports the last successful filter and cross filter while a new query is pending, isolating errors', async () => {
    await mountView()
    wrapper.findComponent(ElSelect).vm.$emit('update:modelValue', ['华北'])
    await flushPromises()
    await selectOnBar('华北')
    const body = { filterValues: [{ filterId: 'f_region', values: ['华北'] }], crossFilters: [by(7, '华北')] }
    expect(api.getDashboardChartData).toHaveBeenCalledWith(10, 8, body, expect.any(AbortSignal))
    api.getDashboardChartData.mockImplementation(() => new Promise(() => {}))
    await selectOnBar('华东')
    wrapper.findComponent(ElSelect).vm.$emit('update:modelValue', ['华东'])
    await flushPromises()
    forgetRequests()
    api.exportDashboardChart.mockRejectedValueOnce(new ApiError(503, { code: 'QUERY_BUSY', message: '查询繁忙' }))
    await find('card-export-8').trigger('click')
    await flushPromises()
    expect(api.exportDashboardChart).toHaveBeenCalledWith(10, 8, body, expect.any(AbortSignal))
    expect(find('export-error').text()).toContain('查询繁忙')
    expect(wrapper.findAll('[data-test="export-error"]')).toHaveLength(1)
    expect(find('card-export-7').attributes('disabled')).toBeUndefined()
    expect(api.getDashboardChartData).not.toHaveBeenCalled()
    expect(ui.push).not.toHaveBeenCalled()
  })

  it('disables export when a failed query replaces the chart, then exports the recovered selection', async () => {
    await mountView()
    await selectOnBar('华北')
    const button = () => find('card-export-8')
    expect(button().attributes('disabled')).toBeUndefined()
    api.getDashboardChartData.mockImplementation((_id: number, chartId: number) =>
      chartId === 8
        ? Promise.reject(new ApiError(504, { code: 'QUERY_TIMEOUT', message: '查询超时' }))
        : Promise.resolve(kpiResult),
    )
    await selectOnBar('华东')
    expect(container(8).text()).toContain('查询超时')
    expect(button().attributes('disabled')).toBeDefined()
    expect(find('card-export-12').attributes('disabled')).toBeUndefined()
    await button().trigger('click')
    expect(api.exportDashboardChart).not.toHaveBeenCalled()

    let finish!: (value: QueryResult) => void
    api.getDashboardChartData.mockReturnValueOnce(new Promise<QueryResult>((resolve) => { finish = resolve }))
    await find('card-refresh-8').trigger('click')
    await flushPromises()
    expect(button().attributes('disabled')).toBeDefined()
    finish(tableResult)
    await flushPromises()
    expect(button().attributes('disabled')).toBeUndefined()
    api.exportDashboardChart.mockRejectedValueOnce(new ApiError(503, { code: 'QUERY_BUSY', message: '查询繁忙' }))
    await button().trigger('click')
    await flushPromises()
    expect(api.exportDashboardChart).toHaveBeenCalledWith(
      10, 8, { filterValues: [], crossFilters: [by(7, '华东')] }, expect.any(AbortSignal),
    )
    expect(container(8).attributes('data-render-state')).toBe('ready')
    expect(button().attributes('disabled')).toBeUndefined()
  })

  it('is not cleared by "重置" of the filters', async () => {
    await mountView()
    await clickCell('华东')
    wrapper.findComponent(ElSelect).vm.$emit('update:modelValue', ['华北'])
    await flushPromises()
    await find('filter-bar-reset').trigger('click')
    expect(find('cross-filter-tag-8').exists()).toBe(true)
  })

  it('takes selections on at most 10 charts, and still lets those change', async () => {
    const ids = Array.from({ length: 11 }, (_, i) => 101 + i)
    api.getDashboard.mockResolvedValue(
      dashboardWith(undefined, undefined, {
        layout: ids.map((chartId, i) => ({ chartId, x: 0, y: i * 2, w: 6, h: 2, crossFilter: crossFilter() })),
        charts: ids.map((id) => ({ ...salesDashboard.charts[0], id, name: `图 ${id}` })),
      }),
    )
    await mountView()
    const select = (id: number, value: string) => card(id).vm.$emit('point-select', [{ fieldId: 101, value }])
    for (const id of ids) select(id, '华东')
    await flushPromises()
    expect(wrapper.findAll('[data-test^="cross-filter-tag-"]')).toHaveLength(10)
    expect(find('cross-filter-tag-111').exists()).toBe(false)
    expect(ui.warning).toHaveBeenCalledTimes(1)
    select(101, '华北')
    await flushPromises()
    expect(find('cross-filter-tag-101').text()).toContain('华北')
    expect(ui.warning).toHaveBeenCalledTimes(1)
  })

  it('cannot select on a chart without the switch or with a stopped one, which says why', async () => {
    api.getDashboard.mockResolvedValue(dashboardWith(null, crossFilter([], true)))
    await mountView()
    expect(container(8).findAll('[role="button"]')).toHaveLength(0)
    expect(card(7).props('selectable')).toBe(false)
    expect(find('card-cross-filter-stale-8').exists()).toBe(true)
    expect(find('card-cross-filter-stale-7').exists()).toBe(false)
    expect(find('cross-filter-bar').exists()).toBe(false)
  })

  it('starts empty on another dashboard', async () => {
    await mountView()
    await clickCell('华东')
    api.getDashboard.mockResolvedValue(dashboardWith(undefined, undefined, { id: 11 }))
    await wrapper.setProps({ dashboardId: 11 })
    await flushPromises()
    expect(find('cross-filter-hint').exists()).toBe(true)
  })
})

describe('DashboardView: cross filter configuration changed meanwhile (US-64)', () => {
  const ignoring = (sourceChartId: number) =>
    api.getDashboardChartData.mockImplementation((_id: number, chartId: number, body: { crossFilters?: CrossFilterInput[] }) =>
      Promise.resolve({
        ...(chartId === 7 ? barResult : chartId === 8 ? tableResult : kpiResult),
        ignoredCrossFilterChartIds: (body.crossFilters ?? []).map((c) => c.sourceChartId).filter((id) => id === sourceChartId),
      }),
    )

  it('clears the ignored selection, keeps the others and reloads the dashboard once', async () => {
    await mountView()
    await selectOnBar('华北')
    ignoring(8)
    // The dimensions changed, not the dashboard: same version, but stopped.
    api.getDashboard.mockResolvedValue(dashboardWith(crossFilter(), crossFilter([], true)))
    await clickCell('华东')
    expect(api.getDashboard).toHaveBeenCalledTimes(2)
    expect(ui.info).toHaveBeenCalledTimes(1)
    expect(find('cross-filter-tag-8').exists()).toBe(false)
    expect(find('cross-filter-tag-7').exists()).toBe(true)
    expect(find('card-cross-filter-stale-8').exists()).toBe(true)
    expect(api.getDashboardChartData.mock.lastCall![2].crossFilters).toEqual([by(7, '华北')])
  })

  it('clears the selection a 400 points at', async () => {
    await mountView()
    await selectOnBar('华北')
    api.getDashboardChartData.mockImplementation((_id: number, chartId: number, body: { crossFilters?: CrossFilterInput[] }) => {
      const i = (body.crossFilters ?? []).findIndex((c) => c.sourceChartId === 8)
      if (i < 0) return Promise.resolve(chartId === 7 ? barResult : chartId === 8 ? tableResult : kpiResult)
      return Promise.reject(
        new ApiError(400, {
          code: 'VALIDATION_FAILED',
          message: '参数错误',
          fieldErrors: [{ field: `crossFilters[${i}].selections[0].value`, code: 'TYPE_MISMATCH', message: '' }],
        }),
      )
    })
    await clickCell('华东')
    expect(wrapper.findAll('[data-test^="cross-filter-tag-"]')).toHaveLength(1)
    expect(find('cross-filter-tag-7').exists()).toBe(true)
    expect(api.getDashboard).toHaveBeenCalledTimes(2)
    expect(container(12).attributes('data-render-state')).toBe('ready')
  })

  it('does not loop when the reload changes nothing, and recovers again after the next click', async () => {
    await mountView()
    ignoring(8)
    await clickCell('华东')
    expect(api.getDashboard).toHaveBeenCalledTimes(2)
    await find('refresh-all').trigger('click')
    await flushPromises()
    expect(api.getDashboard).toHaveBeenCalledTimes(2)
    // The version is the same, but only a click gets here.
    await clickCell('华东')
    expect(api.getDashboard).toHaveBeenCalledTimes(3)
    expect(find('cross-filter-tag-8').exists()).toBe(false)
  })

  // Chart 7 stays a source: with none left the whole bar would be gone, stale selections or not.
  it.each<[string, (layout: DashboardLayoutItem[]) => DashboardLayoutItem[]]>([
    ['turned off', (layout) => layout.map((i) => (i.chartId === 8 ? { ...i, crossFilter: null } : i))],
    ['removed', (layout) => layout.filter((i) => i.chartId !== 8)],
  ])('drops only the selection whose source was %s when the dashboard is reloaded', async (_name, change) => {
    await mountView()
    await selectOnBar('华北')
    await clickCell('华东')
    const latest = dashboardWith()
    api.getDashboard.mockResolvedValue({ ...latest, version: 5, layout: change(latest.layout) })
    api.getDashboardChartData.mockResolvedValueOnce({ ...barResult, ignoredFilterIds: ['f_region'] })
    await find('card-refresh-7').trigger('click')
    await flushPromises()
    expect(wrapper.findAll('[data-test^="cross-filter-tag-"]').map((t) => t.attributes('data-test'))).toEqual(['cross-filter-tag-7'])
    forgetRequests()
    await find('card-refresh-12').trigger('click')
    expect(requests()).toEqual({ 12: [by(7, '华北')] })
  })
})

describe('DashboardView: view SQL with cross filters (US-94)', () => {
  it('sends every selection but the chart\'s own, names the ignored sources, and does not reload', async () => {
    api.getDashboard.mockResolvedValue(dashboardWith(crossFilter([12]), crossFilter()))
    api.getDashboardChartSql.mockResolvedValue({ ...generatedSql, ignoredFilterIds: [], ignoredCrossFilterChartIds: [7] })
    await mountView(currentUsers.EDITOR)
    await selectOnBar('华北')
    await clickCell('华东')
    forgetRequests()

    await find('card-view-sql-12').trigger('click')
    await flushPromises()
    expect(api.getDashboardChartSql.mock.lastCall![2]).toEqual({ filterValues: [], crossFilters: [by(7, '华北'), by(8, '华东')] })
    const notice = document.body.querySelector('[data-test="view-sql-ignored-cross-filters"]')
    expect(notice?.textContent?.trim()).toBe('这些图表上的联动选择不作用于本图表：各区域销售额')

    await find('card-view-sql-8').trigger('click')
    await flushPromises()
    expect(api.getDashboardChartSql.mock.lastCall![2].crossFilters).toEqual([by(7, '华北')])
    expect(api.getDashboard).toHaveBeenCalledTimes(1)
    expect(find('cross-filter-tag-7').exists()).toBe(true)
    expect(requests()).toEqual({})
  })
})

describe('DashboardView: cross filter settings in edit mode (US-64)', () => {
  const dialog = (name: string) => document.body.querySelector<HTMLElement>(`[data-test="${name}"]`)
  const edit = () => mountView(currentUsers.EDITOR, { mode: 'edit' })
  const save = async (): Promise<DashboardLayoutItem[]> => {
    await find('save-dashboard').trigger('click')
    await flushPromises()
    return api.updateDashboard.mock.lastCall![1].layout
  }

  it('sets the selections aside in edit mode and brings them back afterwards', async () => {
    await mountView(currentUsers.EDITOR)
    await clickCell('华东')
    forgetRequests()
    await find('enter-edit').trigger('click')
    await flushPromises()
    expect(find('card-export-7').exists()).toBe(false)
    expect(requests()).toEqual({ 7: undefined, 12: undefined })
    expect(find('cross-filter-bar').exists()).toBe(false)
    expect(container(8).findAll('[role="button"]')).toHaveLength(0)
    await find('card-view-sql-7').trigger('click')
    expect(api.getDashboardChartSql.mock.lastCall![2]).toStrictEqual({ filterValues: [] })

    await find('exit-edit').trigger('click')
    await flushPromises()
    expect(find('cross-filter-tag-8').exists()).toBe(true)
    expect(requests()).toEqual({ 7: [by(8, '华东')], 12: [by(8, '华东')] })
  })

  it('turns a chart on, asks to save, and saves its fields', async () => {
    api.getDashboard.mockResolvedValue(dashboardWith(null, null))
    await edit()
    expect(find('card-cross-filter-7').text()).toBe('联动')
    await find('card-cross-filter-7').trigger('click')
    await flushPromises()
    wrapper.getComponent(ElSwitch).vm.$emit('update:modelValue', true)
    await flushPromises()
    expect(find('card-cross-filter-7').text()).toBe('联动：开')

    ui.confirm.mockRejectedValueOnce('cancel')
    await find('exit-edit').trigger('click')
    await flushPromises()
    expect(ui.confirm).toHaveBeenCalledTimes(1)

    const layout = await save()
    expect(layout[0].crossFilter).toStrictEqual({ fields: [{ fieldId: 101 }], excludedChartIds: [] })
    expect(layout.slice(1).every((i) => !i.crossFilter)).toBe(true)
    expect(card(7).props('selectable')).toBe(true)
  })

  it('keeps the settings when only the position of a chart is saved', async () => {
    api.getDashboard.mockResolvedValue(dashboardWith(crossFilter([12]), crossFilter([], true)))
    await edit()
    const grid = wrapper.getComponent(DashboardGrid)
    const moved = (grid.props('modelValue') as DashboardLayoutItem[]).map((i) => (i.chartId === 9 ? { ...i, y: 9 } : i))
    grid.vm.$emit('update:modelValue', moved)
    const layout = await save()
    expect(layout.find((i) => i.chartId === 9)?.y).toBe(9)
    expect(layout[0].crossFilter).toStrictEqual({ fields: [{ fieldId: 101 }], excludedChartIds: [12] })
    // A stopped one keeps its old fields: only the owner's confirmation changes them.
    expect(layout[1].crossFilter).toStrictEqual({ fields: [{ fieldId: 101 }], excludedChartIds: [] })
  })

  it('turns a stopped chart on again with its current dimensions', async () => {
    const stopped = { fields: [{ fieldId: 108 }], excludedChartIds: [12], stale: true }
    api.getDashboard.mockResolvedValue(dashboardWith(stopped))
    await edit()
    expect(find('card-cross-filter-7').text()).toBe('联动：已停用')
    expect(find('card-cross-filter-stale-7').exists()).toBe(true)
    await find('card-cross-filter-7').trigger('click')
    await flushPromises()
    dialog('cross-filter-reopen')!.click()
    await flushPromises()
    expect(find('card-cross-filter-stale-7').exists()).toBe(false)
    const layout = await save()
    expect(layout[0].crossFilter).toStrictEqual({ fields: [{ fieldId: 101 }], excludedChartIds: [12] })
  })

  it('drops a removed chart from the excluded charts of the others', async () => {
    api.getDashboard.mockResolvedValue(dashboardWith(crossFilter([12])))
    await edit()
    await find('card-remove-12').trigger('click')
    const layout = await save()
    expect(layout[0].crossFilter?.excludedChartIds).toEqual([])
  })

  it('filters a chart that was excluded, removed and added back, like the dashboard filters do (#475)', async () => {
    api.getDashboard.mockResolvedValue(
      dashboardWith(crossFilter([12]), crossFilter(), { filters: [{ ...regionFilter, excludedChartIds: [12] }] }),
    )
    await edit()
    await find('card-remove-12').trigger('click')
    await flushPromises()
    wrapper.getComponent(AddChartDialog).vm.$emit('add', { ...savedCustomersKpiChart, id: 12, name: '销售总额', datasetId: 1 })
    await flushPromises()

    const layout = await save()
    expect(layout.map((i) => i.chartId)).toEqual([7, 8, 9, 12])
    expect(layout[0].crossFilter?.excludedChartIds).toEqual([])
    expect(api.updateDashboard.mock.lastCall![1].filters[0].excludedChartIds).toEqual([])
    forgetRequests()
    await selectOnBar('华东')
    expect(requests()).toEqual({ 8: [by(7, '华东')], 12: [by(7, '华东')] })
  })
})
