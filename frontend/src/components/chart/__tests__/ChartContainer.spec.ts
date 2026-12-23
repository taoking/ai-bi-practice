import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { flushPromises, mount } from '@vue/test-utils'
import type { BarChartSpec, ChartSpec, CrossFilterSelection, KpiChartSpec, PieChartSpec, PivotChartSpec, QueryResult, TableChartSpec } from '../../../api/types'
import { chartTypes, createChartTypeRegistry, type ChartRenderOutput, type ChartTypeModule } from '../../../charts/index'
import { barRegionAmount, emptyResult, kpiTarget, pieRegionQuantity, pivotRegionMonth, tableAggregate, tableDetailTruncated } from '../../../test/fixtures/queryResults'
import ChartContainer from '../ChartContainer.vue'
import { chartTypesKey } from '../chartTypesKey'

// ---- A fake ECharts: jsdom has no canvas. Tests fire `finished` themselves. ----
interface FakeChart {
  el: HTMLElement
  setOption: ReturnType<typeof vi.fn>
  resize: ReturnType<typeof vi.fn>
  dispose: ReturnType<typeof vi.fn>
  finish(): void
  click(seriesIndex: number, dataIndex: number): void
}
const charts: FakeChart[] = []

vi.mock('../echarts', () => ({
  init: (el: HTMLElement) => {
    const handlers: Record<string, ((event?: unknown) => void)[]> = {}
    const chart = {
      el,
      setOption: vi.fn(),
      resize: vi.fn(),
      dispose: vi.fn(),
      on: (event: string, fn: (event?: unknown) => void) => (handlers[event] ??= []).push(fn),
      finish: () => handlers.finished?.forEach((fn) => fn()),
      click: (seriesIndex: number, dataIndex: number) =>
        handlers.click?.forEach((fn) => fn({ componentType: 'series', seriesIndex, dataIndex })),
    }
    charts.push(chart)
    return chart
  },
}))

// ---- A registry with the real table module, a bar stub (ECharts output) and a KPI stub. ----
const Icon = () => null
const bar: ChartTypeModule<BarChartSpec> = {
  type: 'BAR',
  label: '柱状图',
  icon: Icon,
  channels: [],
  defaultOptions: () => ({}),
  styleOptions: [],
  validate: () => [],
  render: (_spec, result) => ({ kind: 'echarts', option: { dataset: { source: result.rows.map((r) => r.map(String)) } } }),
  migrateFrom: () => {
    throw new Error('unused')
  },
}
/** A type whose output kind has no view (a module ahead of its renderer). */
const pie: ChartTypeModule<PieChartSpec> = {
  ...(bar as unknown as ChartTypeModule<PieChartSpec>),
  type: 'PIE',
  render: () => ({ kind: 'pie' }) as unknown as ChartRenderOutput,
}
const registry = createChartTypeRegistry()
registry.register(chartTypes.get('TABLE'))
registry.register(bar)
registry.register(chartTypes.get('KPI'))
registry.register(pie)
registry.register(chartTypes.get('PIVOT'))

const barSpec: BarChartSpec = {
  specVersion: 1,
  datasetId: 1,
  chartType: 'BAR',
  dimensions: [{ fieldId: 101 }],
  measures: [{ fieldId: 104, aggregation: 'SUM' }],
}
const tableSpec: TableChartSpec = {
  specVersion: 1,
  datasetId: 1,
  chartType: 'TABLE',
  mode: 'AGGREGATE',
  dimensions: [{ fieldId: 101 }],
  measures: [
    { fieldId: 104, aggregation: 'SUM' },
    { fieldId: 105, aggregation: 'AVG' },
  ],
}
const kpiSpec: KpiChartSpec = { specVersion: 1, datasetId: 1, chartType: 'KPI', measures: [{ fieldId: 104, aggregation: 'SUM' }] }

interface Props {
  spec: ChartSpec
  result?: QueryResult | null
  loading?: boolean
  error?: { message: string; requestId?: string } | null
  tableSortMode?: 'client' | 'server'
  selectable?: boolean
  selected?: CrossFilterSelection[] | null
}

function mountContainer(props: Props) {
  return mount(ChartContainer, { props, global: { provide: { [chartTypesKey as symbol]: registry } }, attachTo: document.body })
}

const state = (w: ReturnType<typeof mountContainer>) => w.get('[data-testid="chart-container"]').attributes('data-render-state')

beforeEach(() => {
  charts.length = 0
})
afterEach(() => {
  vi.unstubAllGlobals()
  vi.restoreAllMocks()
  document.body.innerHTML = ''
})

describe('ChartContainer states (US-47)', () => {
  it('loading: before the first result, and while a fetch runs', async () => {
    const w = mountContainer({ spec: barSpec })
    expect(state(w)).toBe('loading')
    expect(w.find('[data-testid="chart-loading"]').text()).toBe('加载中…')

    await w.setProps({ result: emptyResult, loading: true })
    expect(state(w)).toBe('loading')
  })

  it('empty: a result without rows shows "没有数据"', () => {
    const w = mountContainer({ spec: barSpec, result: emptyResult })
    expect(state(w)).toBe('empty')
    expect(w.get('[data-testid="chart-empty"]').text()).toBe('没有数据')
    expect(charts).toHaveLength(0)
  })

  it('error: message and copyable request ID', () => {
    const w = mountContainer({ spec: barSpec, result: barRegionAmount, error: { message: '查询超时（30 秒），请缩小范围', requestId: 'req-42' } })
    expect(state(w)).toBe('error')
    const error = w.get('[data-testid="chart-error"]')
    expect(error.text()).toContain('查询超时（30 秒），请缩小范围')
    expect(error.get('[data-testid="request-id"]').text()).toBe('req-42')
    expect(error.find('[data-testid="copy-request-id"]').exists()).toBe(true)
  })

  it('ECharts: ready only after the `finished` event of the new option', async () => {
    const w = mountContainer({ spec: barSpec, result: barRegionAmount })
    await flushPromises()
    expect(charts).toHaveLength(1)
    expect(charts[0].setOption).toHaveBeenCalledWith(
      { dataset: { source: barRegionAmount.rows.map((r) => r.map(String)) } },
      { notMerge: true },
    )
    expect(state(w)).toBe('loading')

    charts[0].finish()
    await flushPromises()
    expect(state(w)).toBe('ready')
    expect(w.find('[data-testid="chart-loading"]').exists()).toBe(false)

    // A stray `finished` (e.g. after a resize) changes nothing; new data waits for its own.
    charts[0].finish()
    const next = { ...barRegionAmount, rows: barRegionAmount.rows.slice(0, 2), rowCount: 2 }
    await w.setProps({ result: next })
    await flushPromises()
    expect(state(w)).toBe('loading')
    expect(charts[0].setOption).toHaveBeenCalledTimes(2)
    charts[0].finish()
    await flushPromises()
    expect(state(w)).toBe('ready')
    expect(charts).toHaveLength(1)
  })

  it('keeps the last chart visible under the loading layer while a new fetch runs', async () => {
    const w = mountContainer({ spec: barSpec, result: barRegionAmount })
    await flushPromises()
    charts[0].finish()
    await w.setProps({ loading: true })
    expect(state(w)).toBe('loading')
    expect(w.find('[data-testid="echart"]').exists()).toBe(true)
    expect(w.get('[data-testid="chart-loading"]').classes()).toContain('chart-container__loading--over')
    await w.setProps({ loading: false })
    expect(state(w)).toBe('ready')
  })

  it('table: ready once the rows are in the DOM', async () => {
    const w = mountContainer({ spec: tableSpec, result: tableAggregate })
    await flushPromises()
    expect(state(w)).toBe('ready')
    expect(w.findAll('.el-table__body tbody tr')).toHaveLength(tableAggregate.rows.length)
    expect(w.find('.el-table__header').text()).toContain('金额（求和）')
  })

  it('goes from error back to loading and ready when the caller fetches again', async () => {
    const w = mountContainer({ spec: tableSpec, error: { message: '无法连接服务器' } })
    expect(state(w)).toBe('error')
    await w.setProps({ error: null, loading: true })
    expect(state(w)).toBe('loading')
    await w.setProps({ loading: false, result: tableAggregate })
    await flushPromises()
    expect(state(w)).toBe('ready')
  })

  it('ECharts: after an error is cleared, the same result waits for the new instance to finish (PR #112)', async () => {
    const w = mountContainer({ spec: barSpec, result: barRegionAmount })
    await flushPromises()
    charts[0].finish()
    await flushPromises()
    expect(state(w)).toBe('ready')

    await w.setProps({ error: { message: '无法连接服务器' } })
    expect(state(w)).toBe('error')
    expect(charts[0].dispose).toHaveBeenCalled()

    await w.setProps({ error: null })
    await flushPromises()
    expect(charts).toHaveLength(2)
    expect(charts[1].setOption).toHaveBeenCalledTimes(1)
    expect(state(w)).toBe('loading')
    charts[1].finish()
    await flushPromises()
    expect(state(w)).toBe('ready')
  })

  it('table: after an error is cleared, ready again only with the rows back in the DOM (PR #112)', async () => {
    const w = mountContainer({ spec: tableSpec, result: tableAggregate })
    await flushPromises()
    expect(state(w)).toBe('ready')

    await w.setProps({ error: { message: '无法连接服务器' } })
    expect(state(w)).toBe('error')
    expect(w.find('.el-table').exists()).toBe(false)

    // Every value the attribute takes on the way (each record holds the value before the change).
    const passed: (string | null)[] = []
    const record = (records: MutationRecord[]) => passed.push(...records.map((r) => r.oldValue))
    const observer = new MutationObserver(record)
    observer.observe(w.element, { attributes: true, attributeOldValue: true, attributeFilter: ['data-render-state'] })
    await w.setProps({ error: null })
    await flushPromises()
    record(observer.takeRecords())
    observer.disconnect()
    expect([...passed, state(w)]).toEqual(['error', 'loading', 'ready'])
    expect(w.findAll('.el-table__body tbody tr')).toHaveLength(tableAggregate.rows.length)
  })

  it('shows the US-25 notice when the result was truncated', async () => {
    const detail: TableChartSpec = { ...tableSpec, mode: 'DETAIL', dimensions: [], measures: [], columns: [{ fieldId: 101 }] }
    const w = mountContainer({ spec: detail, result: tableDetailTruncated })
    await flushPromises()
    expect(w.get('[data-testid="truncated-notice"]').text()).toBe('结果已截断，只显示前 3 行')

    await w.setProps({ spec: tableSpec, result: tableAggregate })
    expect(w.find('[data-testid="truncated-notice"]').exists()).toBe(false)
  })

  it('error: a module whose render throws', () => {
    vi.spyOn(console, 'error').mockImplementation(() => undefined)
    vi.spyOn(bar, 'render').mockImplementation(() => {
      throw new Error('boom')
    })
    const w = mountContainer({ spec: barSpec, result: barRegionAmount })
    expect(state(w)).toBe('error')
    expect(w.get('[data-testid="chart-error"]').text()).toContain('图表绘制失败')
  })

  it('error: an output kind with no view yet', async () => {
    const pieSpec: PieChartSpec = { specVersion: 1, datasetId: 1, chartType: 'PIE', dimensions: barSpec.dimensions, measures: barSpec.measures }
    const w = mountContainer({ spec: pieSpec, result: barRegionAmount })
    await flushPromises()
    expect(state(w)).toBe('error')
    expect(w.get('[data-testid="chart-error"]').text()).toContain('暂不支持显示这种图表')
  })

  it('KPI card: ready once its numbers are in the DOM (US-45)', async () => {
    const w = mountContainer({ spec: { ...kpiSpec, options: { target: 100000 } }, result: kpiTarget })
    await flushPromises()
    expect(state(w)).toBe('ready')
    expect(w.get('[data-testid="kpi-value"]').text()).toBe('86543.21')
    expect(w.get('[data-testid="kpi-rate"]').text()).toBe('86.5%')
  })

  it('a type can draw some empty results itself and leave the others to "没有数据" (US-53)', () => {
    const own = createChartTypeRegistry()
    own.register({
      ...bar,
      drawsEmptyResult: (result) => result.truncated,
      render: (): ChartRenderOutput => ({ kind: 'error', message: '行数上限太小' }),
    })
    const show = (truncated: boolean) =>
      mount(ChartContainer, {
        props: { spec: barSpec, result: { ...barRegionAmount, rows: [], rowCount: 0, truncated } },
        global: { provide: { [chartTypesKey as symbol]: own } },
      })
    expect(show(false).get('[data-testid="chart-empty"]').text()).toBe('没有数据')
    const cut = show(true)
    expect(cut.find('[data-testid="chart-empty"]').exists()).toBe(false)
    expect(cut.get('[data-testid="chart-error"]').text()).toContain('行数上限太小')
  })

  it('KPI card: an empty result shows "—", not "没有数据" (产品决定, #101)', async () => {
    const kpiEmpty: QueryResult = { ...kpiTarget, rows: [], rowCount: 0 }
    const w = mountContainer({ spec: kpiSpec, result: kpiEmpty })
    await flushPromises()
    expect(state(w)).toBe('ready')
    expect(w.find('[data-testid="chart-empty"]').exists()).toBe(false)
    expect(w.get('[data-testid="kpi-value"]').text()).toBe('—')

    // Other types still say "没有数据".
    await w.setProps({ spec: barSpec, result: emptyResult })
    expect(state(w)).toBe('empty')
  })

  it.each([
    ['same value', kpiTarget],
    ['empty → empty', { ...kpiTarget, rows: [], rowCount: 0 }],
  ])('KPI card: a refetch with the same numbers (%s) gets back to ready (PR #120)', async (_name, result) => {
    const w = mountContainer({ spec: kpiSpec, result: structuredClone(result) })
    await flushPromises()
    expect(state(w)).toBe('ready')

    await w.setProps({ loading: true })
    expect(state(w)).toBe('loading')
    await w.setProps({ loading: false, result: structuredClone(result) })
    await flushPromises()
    expect(state(w)).toBe('ready')
  })

  it('uses the app registry (charts/index.ts) when none is provided', async () => {
    const w = mount(ChartContainer, { props: { spec: tableSpec, result: tableAggregate } })
    await flushPromises()
    expect(state(w)).toBe('ready')
  })

  it('PIE: renders ECharts to ready for non-negative values and shows "饼图不支持负值" with error state for negative values (US-46)', async () => {
    const pieSpec: PieChartSpec = {
      specVersion: 1,
      datasetId: 1,
      chartType: 'PIE',
      dimensions: [{ fieldId: 101 }],
      measures: [{ fieldId: 105, aggregation: 'SUM' }],
      options: { donut: true, showPercent: true },
    }
    const negativeResult: QueryResult = {
      ...pieRegionQuantity,
      rows: [
        ['华东', 520],
        ['华北', -10],
      ],
      rowCount: 2,
    }
    const w = mount(ChartContainer, { props: { spec: pieSpec, result: negativeResult }, attachTo: document.body })
    await flushPromises()
    expect(state(w)).toBe('error')
    expect(w.get('[data-testid="chart-error"]').text()).toContain('饼图不支持负值')
    expect(charts).toHaveLength(0)

    await w.setProps({ result: pieRegionQuantity })
    await flushPromises()
    expect(charts).toHaveLength(1)
    expect(state(w)).toBe('loading')
    charts[0].finish()
    await flushPromises()
    expect(state(w)).toBe('ready')
  })

  it('forwards table-sort-change and syncs primary sort arrow in server sort mode (US-42)', async () => {
    const sortedTable: TableChartSpec = {
      ...tableSpec,
      sorts: [{ fieldId: 104, aggregation: 'SUM', direction: 'DESC' }],
    }
    const w = mountContainer({ spec: sortedTable, result: tableAggregate, tableSortMode: 'server' })
    await flushPromises()
    expect(state(w)).toBe('ready')
    expect(w.findAll('.el-table__header th')[1].classes()).toContain('descending')

    await w.findAll('.el-table__header th')[0].trigger('click')
    await flushPromises()
    expect(w.emitted('table-sort-change')).toEqual([[{ fieldId: 101, direction: 'ASC' }]])
  })
})

describe('ChartContainer resizing (US-47)', () => {
  const nextFrame = () => new Promise((resolve) => requestAnimationFrame(resolve))

  it('resizes the chart when its element changes size, once per frame', async () => {
    let notify: () => void = () => undefined
    const observe = vi.fn()
    const disconnect = vi.fn()
    vi.stubGlobal(
      'ResizeObserver',
      class {
        constructor(cb: () => void) {
          notify = cb
        }
        observe = observe
        disconnect = disconnect
      },
    )
    const w = mountContainer({ spec: barSpec, result: barRegionAmount })
    await flushPromises()
    expect(observe).toHaveBeenCalledWith(charts[0].el)

    notify()
    notify()
    await nextFrame()
    expect(charts[0].resize).toHaveBeenCalledTimes(1)

    w.unmount()
    expect(disconnect).toHaveBeenCalled()
    expect(charts[0].dispose).toHaveBeenCalled()
  })

  it('falls back to window resize without ResizeObserver', async () => {
    vi.stubGlobal('ResizeObserver', undefined)
    const w = mountContainer({ spec: barSpec, result: barRegionAmount })
    await flushPromises()
    window.dispatchEvent(new Event('resize'))
    await nextFrame()
    expect(charts[0].resize).toHaveBeenCalledTimes(1)

    w.unmount()
    window.dispatchEvent(new Event('resize'))
    await nextFrame()
    expect(charts[0].resize).toHaveBeenCalledTimes(1)
  })
})

describe('ChartContainer selecting (US-64)', () => {
  // The app's registry: the real bar module.
  const mountReal = (props: Props) => mount(ChartContainer, { props, attachTo: document.body })
  const east = [{ fieldId: 101, value: '华东' }]
  const seriesData = (call: unknown[]) => (call[0] as { series: { data: unknown[] }[] }).series[0].data

  it('is off by default: the plain option, no events', async () => {
    const w = mountReal({ spec: barSpec, result: barRegionAmount, selected: east })
    expect(seriesData(charts[0].setOption.mock.calls[0])).toEqual([12890.5, 9800, 7650.25, 120])
    charts[0].click(0, 0)
    expect(w.emitted('point-select')).toBeUndefined()
  })

  it('emits the raw values of a clicked bar, the selected one too', async () => {
    const w = mountReal({ spec: barSpec, result: barRegionAmount, selectable: true, selected: east })
    charts[0].click(0, 3)
    charts[0].click(0, 0)
    expect(w.emitted('point-select')).toEqual([[[{ fieldId: 101, value: null }]], [east]])
  })

  it('highlights without going back to loading; a selection that is not on the chart highlights nothing', async () => {
    const w = mountReal({ spec: barSpec, result: barRegionAmount, selectable: true })
    charts[0].finish()
    await flushPromises()
    await w.setProps({ selected: east })
    const calls = charts[0].setOption.mock.calls
    expect(seriesData(calls[1])[0]).toBe(12890.5)
    expect(seriesData(calls[1])[1]).toMatchObject({ value: 9800, itemStyle: { opacity: 0.3 } })
    expect(w.get('[data-testid="chart-container"]').attributes('data-render-state')).toBe('ready')

    await w.setProps({ selected: [{ fieldId: 101, value: '西北' }] })
    expect(seriesData(calls[2])).toEqual([12890.5, 9800, 7650.25, 120])
  })

  it('summary table: emits the cell value and highlights every cell with it', async () => {
    const w = mountReal({ spec: tableSpec, result: tableAggregate, selectable: true, selected: east })
    await flushPromises()
    expect(w.findAll('.data-table__cell--selected').map((c) => c.text())).toEqual(['华东'])
    await w.findAll('.el-table__body td')[3].trigger('click') // 华北
    expect(w.emitted('point-select')).toEqual([[[{ fieldId: 101, value: '华北' }]]])
  })

  it('takes no clicks while loading (the keyboard gets past the loading layer)', async () => {
    const w = mountReal({ spec: tableSpec, result: tableAggregate, selectable: true, loading: true })
    await flushPromises()
    await w.get('td [role="button"]').trigger('keydown', { key: 'Enter' })
    expect(w.emitted('point-select')).toBeUndefined()
  })

  it('changes nothing for a type that cannot be clicked', async () => {
    const w = mountReal({ spec: kpiSpec, result: kpiTarget, selectable: true, selected: east })
    await flushPromises()
    expect(w.get('[data-testid="chart-container"]').attributes('data-render-state')).toBe('ready')
  })
})

describe('pivot table (US-53)', () => {
  const spec: PivotChartSpec = {
    specVersion: 1,
    datasetId: 1,
    chartType: 'PIVOT',
    dimensions: [{ fieldId: 101 }, { fieldId: 108 }],
    series: [{ fieldId: 102, timeGrain: 'MONTH' }],
    measures: [{ fieldId: 104, aggregation: 'SUM' }],
    options: { showSubtotals: false },
  }
  const nothingDrawn = (w: ReturnType<typeof mountContainer>) => !w.find('[data-testid="pivot-table"]').exists()

  it('is ready once in the DOM, and again after new data', async () => {
    const w = mountContainer({ spec, result: pivotRegionMonth })
    await flushPromises()
    expect(state(w)).toBe('ready')
    expect(w.findAll('[data-testid="pivot-row"]')).toHaveLength(3)
    expect(w.find('[data-testid="truncated-notice"]').exists()).toBe(false)

    await w.setProps({ result: { ...pivotRegionMonth } })
    await flushPromises()
    expect(state(w)).toBe('ready')
  })

  it('a truncated result: counts combinations, and says what the totals cover', () => {
    const w = mountContainer({ spec, result: { ...pivotRegionMonth, truncated: true } })
    expect(w.get('[data-testid="truncated-notice"]').text()).toBe('只显示前 4 个组合；小计和总计按全部数据计算')
  })

  it('cut down to nothing: says to raise the limit; no data at all: "没有数据"', () => {
    const empty = { ...pivotRegionMonth, rows: [], rowCount: 0, totals: [] }
    const w = mountContainer({ spec, result: { ...empty, truncated: true } })
    expect(state(w)).toBe('error')
    expect(w.get('[data-testid="chart-error"]').text()).toContain('请调大“只显示前 N 条”')
    expect(w.find('[data-testid="truncated-notice"]').exists()).toBe(false)
    expect(state(mountContainer({ spec, result: empty }))).toBe('empty')
  })

  it.each([
    ['PIVOT_TOO_MANY_COLUMNS', '透视表的列超过 200 列，请把列维度移到行上，或缩小筛选范围'],
    ['QUERY_FAILED', '查询期间数据发生了变化，小计对不上，请重试'],
  ])('%s: draws nothing, shows the message of the backend and the request ID', (_code, message) => {
    const w = mountContainer({ spec, result: pivotRegionMonth, error: { message, requestId: 'req-440' } })
    expect(state(w)).toBe('error')
    expect(w.get('[data-testid="chart-error"]').text()).toContain(message)
    expect(w.get('[data-testid="chart-error"]').text()).toContain('req-440')
    expect(nothingDrawn(w)).toBe(true)
  })

  it('groups that look the same: refused, not drawn with one over the other', () => {
    const rows = [...pivotRegionMonth.rows, ['华东', '加急', '2026-01-01', 1]]
    const w = mountContainer({ spec, result: { ...pivotRegionMonth, rows, rowCount: rows.length } })
    expect(w.get('[data-testid="chart-error"]').text()).toContain('有多个分组显示为同一个值，无法画成透视表')
    expect(nothingDrawn(w)).toBe(true)
  })

  it('has nothing to click, `selectable` or not (US-64)', async () => {
    const plain = mountContainer({ spec, result: pivotRegionMonth })
    const w = mountContainer({ spec, result: pivotRegionMonth, selectable: true, selected: [{ fieldId: 101, values: ['华东'] }] as unknown as CrossFilterSelection[] })
    await flushPromises()
    const table = w.get('[data-testid="pivot-table"] table')
    expect(table.html()).toBe(plain.get('[data-testid="pivot-table"] table').html())
    expect(table.findAll('[role="button"], [tabindex], [aria-pressed]')).toHaveLength(0)
    for (const cell of table.findAll('th, td')) await cell.trigger('click')
    expect(w.emitted('point-select')).toBeUndefined()
  })
})
