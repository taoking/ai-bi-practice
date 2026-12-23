// G3 front-end check (Sprint-2 §1): the sample page draws every chart type from fixed data,
// and every container reaches `data-render-state="ready"`. jsdom has no canvas, so ECharts is a
// fake that the test tells when it has `finished`.
import { afterEach, describe, expect, it, vi } from 'vitest'
import { flushPromises, mount } from '@vue/test-utils'
import type { EChartsOption } from 'echarts'
import ChartSamplesView from '../ChartSamplesView.vue'

interface FakeChart {
  option?: EChartsOption
  finish(): void
}
const charts: FakeChart[] = []

vi.mock('../../../components/chart/echarts', () => ({
  init: () => {
    const handlers: (() => void)[] = []
    const chart = {
      option: undefined as EChartsOption | undefined,
      setOption(option: EChartsOption) {
        chart.option = option
      },
      resize: () => undefined,
      dispose: () => undefined,
      on: (event: string, fn: () => void) => {
        if (event === 'finished') handlers.push(fn)
      },
      finish: () => handlers.forEach((fn) => fn()),
    }
    charts.push(chart)
    return chart
  },
}))

afterEach(() => {
  charts.length = 0
  document.body.innerHTML = ''
})

const states = (w: ReturnType<typeof mount>) =>
  w.findAll('[data-testid="chart-container"]').map((c) => c.attributes('data-render-state'))

describe('ChartSamplesView (G3 sample page)', () => {
  it('draws table, bar, line, KPI, pie and pivot, and all six containers reach ready', async () => {
    const w = mount(ChartSamplesView, { attachTo: document.body })
    await flushPromises()

    const cards = w.findAll('[data-sample]').map((c) => c.attributes('data-sample'))
    expect(cards).toEqual(['table-aggregate', 'bar-region-amount', 'line-month-series', 'kpi-target', 'pie-region', 'pivot-partial-options'])
    // Bar, line and pie wait for ECharts' `finished`; the others are ready once in the DOM.
    expect(states(w)).toEqual(['ready', 'loading', 'loading', 'ready', 'loading', 'ready'])
    expect(charts).toHaveLength(3)

    charts.forEach((c) => c.finish())
    await flushPromises()
    expect(states(w)).toEqual(Array(6).fill('ready'))

    const [table, bar, line, kpi, pie, pivot] = w.findAll('[data-sample]')
    expect(table.findAll('.el-table__body tbody tr')).toHaveLength(4)
    expect(bar.find('[data-testid="echart"]').exists()).toBe(true)
    expect(line.find('[data-testid="echart"]').exists()).toBe(true)
    expect(kpi.get('[data-testid="kpi-value"]').text()).toBe('86543.21')
    expect(kpi.get('[data-testid="kpi-rate"]').text()).toBe('86.5%')
    expect(pie.find('[data-testid="echart"]').exists()).toBe(true)
    expect(pivot.findAll('[data-testid="pivot-row"]')).toHaveLength(3)
    expect(charts.map((c) => (c.option?.series as { type: string }[]).map((s) => s.type))).toEqual([
      ['bar'],
      ['line', 'line', 'line'],
      ['pie'],
    ])
  })

  it('has a field zone (#102) on the fixed dataset, starting valid', async () => {
    const w = mount(ChartSamplesView)
    await flushPromises()
    const sample = w.get('[data-testid="field-zone-sample"]')
    expect(sample.find('[data-test="field-zone"]').exists()).toBe(true)
    expect(sample.get('[data-testid="field-zone-issues"]').text()).toBe('校验：通过')
  })

  it('lists the chart types in type-picker order: bar, line, table, KPI, pie, pivot', () => {
    const w = mount(ChartSamplesView)
    expect(w.get('[data-testid="chart-type-order"]').text()).toBe('柱状图折线图明细表指标卡饼图透视表')
  })
})
