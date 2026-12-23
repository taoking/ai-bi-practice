// @vitest-environment node
// Node, not jsdom: the ECharts instance below renders server-side, and in jsdom it would look for
// a canvas to measure text with (none there).
import { afterEach, describe, expect, it } from 'vitest'
import * as echarts from 'echarts'
import type { BarSeriesOption, EChartsOption, TooltipComponentOption, XAXisComponentOption } from 'echarts'
import type { BarChartSpec, QueryResult } from '../../../api/types'
import { barRegionAmount, lineMonthSeries } from '../../../test/fixtures/queryResults'
import { chartTypes } from '../../index'
import type { ChartRenderOutput } from '../../types'
import { barModule } from '../index'

const spec: BarChartSpec = {
  specVersion: 1,
  datasetId: 1,
  chartType: 'BAR',
  dimensions: [{ fieldId: 101 }],
  measures: [{ fieldId: 104, aggregation: 'SUM' }],
  options: { orientation: 'VERTICAL', stacking: 'GROUPED', showLegend: true, showLabels: false },
}

function option(output: ChartRenderOutput): EChartsOption {
  if (output.kind !== 'echarts') throw new Error(`expected echarts, got ${output.kind}`)
  return output.option
}
const series = (o: EChartsOption) => o.series as BarSeriesOption[]

// A real ECharts instance, server-side SVG (jsdom has no canvas): what it holds after setOption is
// what the page would draw (PRD US-43 "通过 ECharts 实例的 option 断言").
let chart: echarts.ECharts | undefined
function draw(o: EChartsOption): echarts.ECharts {
  chart = echarts.init(null, null, { renderer: 'svg', ssr: true, width: 600, height: 400 })
  chart.setOption(o)
  return chart
}
afterEach(() => {
  chart?.dispose()
  chart = undefined
})

describe('bar module (US-43)', () => {
  it('is registered under BAR, first in the type picker', () => {
    expect(chartTypes.get('BAR')).toBe(barModule)
    expect(chartTypes.list().map((m) => m.type)).toEqual(['BAR', 'LINE', 'TABLE', 'KPI', 'PIE', 'PIVOT'])
    expect(barModule.label).toBe('柱状图')
    expect(barModule.defaultOptions()).toEqual({ orientation: 'VERTICAL', stacking: 'GROUPED', showLegend: true, showLabels: false })
  })

  it('各区域销售额: one bar per region with the result values, through an ECharts instance', () => {
    const instance = draw(option(barModule.render(spec, barRegionAmount)))
    const drawn = instance.getOption() as EChartsOption
    const [only] = drawn.series as BarSeriesOption[]
    expect((drawn.series as BarSeriesOption[]).length).toBe(1)
    expect(only.type).toBe('bar')
    expect(only.name).toBe('金额（求和）')
    expect(only.data).toEqual([12890.5, 9800, 7650.25, 120])
    expect((drawn.xAxis as XAXisComponentOption[])[0]).toMatchObject({ type: 'category', data: ['华东', '华北', '华南', '—'] })
    // One bar per result row.
    expect(only.data).toHaveLength(barRegionAmount.rows.length)
  })

  it('render snapshot', () => {
    expect(barModule.render(spec, barRegionAmount)).toMatchSnapshot()
  })

  it('horizontal: categories on the Y axis, top to bottom in result order; labels to the right', () => {
    const o = option(barModule.render({ ...spec, options: { orientation: 'HORIZONTAL', showLabels: true } }, barRegionAmount))
    expect(o.yAxis).toMatchObject({ type: 'category', inverse: true, data: ['华东', '华北', '华南', '—'] })
    expect(o.xAxis).toEqual({ type: 'value' })
    expect(series(o)[0].label).toMatchObject({ show: true, position: 'right' })
  })

  it('several measures: one series each; stacked: same stack, labels inside', () => {
    const result: QueryResult = {
      columns: [
        barRegionAmount.columns[0],
        { key: 'm0', kind: 'MEASURE', fieldId: 104, label: '金额', dataType: 'DECIMAL', aggregation: 'SUM' },
        { key: 'm1', kind: 'MEASURE', fieldId: 105, label: '数量', dataType: 'INTEGER', aggregation: 'SUM' },
      ],
      rows: [
        ['华东', 100, 3],
        ['华北', 80, null],
      ],
      rowCount: 2,
      truncated: false,
      limit: 1000,
    }
    const o = option(barModule.render({ ...spec, options: { stacking: 'STACKED', showLabels: true } }, result))
    expect(series(o).map((s) => [s.name, s.data, s.stack])).toEqual([
      ['金额（求和）', [100, 80], 'total'],
      ['数量（求和）', [3, null], 'total'],
    ])
    expect(series(o)[0].label).toMatchObject({ show: true, position: 'inside' })
    const drawn = draw(o).getOption() as EChartsOption
    expect(series(drawn).map((s) => [s.data, s.stack])).toEqual([
      [[100, 80], 'total'],
      [[3, null], 'total'],
    ])
  })

  it('with a series dimension: one series per value, missing pairs empty (not 0)', () => {
    const o = option(barModule.render({ ...spec, series: [{ fieldId: 101 }] }, lineMonthSeries))
    expect((o.xAxis as XAXisComponentOption & { data: string[] }).data).toEqual(['2026-01', '2026-02', '2026-03'])
    expect(series(o).map((s) => [s.name, s.data])).toEqual([
      ['华东', [4200.5, 3890, 4800]],
      ['华北', [3100, 2900, 3800]],
      ['华南', [2650.25, null, 5000]],
    ])
  })

  it('legend: shown at the top by default, hidden by the option; grid keeps axis labels inside (ECharts 6)', () => {
    const shown = option(barModule.render(spec, barRegionAmount))
    expect(shown.legend).toMatchObject({ show: true, top: 0 })
    expect(shown.grid).toMatchObject({ outerBoundsMode: 'same', outerBoundsContain: 'axisLabel' })
    expect(shown.grid).not.toHaveProperty('containLabel')
    const hidden = option(barModule.render({ ...spec, options: { showLegend: false } }, barRegionAmount))
    expect(hidden.legend).toMatchObject({ show: false })
  })

  it('tooltip and label formatters escape values from the database', () => {
    const result: QueryResult = { ...barRegionAmount, rows: [['<img src=x onerror=alert(1)>', 1.5]], rowCount: 1 }
    const o = option(barModule.render({ ...spec, options: { showLabels: true } }, result))
    const formatter = (o.tooltip as TooltipComponentOption).formatter as (p: unknown) => string
    const html = formatter([{ name: '<img src=x onerror=alert(1)>', seriesName: 'a"<b>', value: 1.5, marker: '<span class="dot"></span>' }])
    expect(html).toBe('&lt;img src=x onerror=alert(1)&gt;<br/><span class="dot"></span>a&quot;&lt;b&gt;：1.5')
    const label = series(o)[0].label?.formatter as (p: unknown) => string
    expect(label({ value: 1.5 })).toBe('1.5')
    expect(label({ value: null })).toBe('—')
  })

  it('throws on a result without a measure column (the container shows a failure)', () => {
    const result: QueryResult = { ...barRegionAmount, columns: [barRegionAmount.columns[0]], rows: [['华东']] }
    expect(() => barModule.render(spec, result)).toThrow()
  })

  it('is pure: same input, same output, input untouched', () => {
    const before = structuredClone(barRegionAmount)
    expect(JSON.stringify(barModule.render(spec, barRegionAmount))).toBe(JSON.stringify(barModule.render(spec, barRegionAmount)))
    expect(barRegionAmount).toEqual(before)
  })
})
