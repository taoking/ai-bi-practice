// @vitest-environment node
// Node, not jsdom: the ECharts instance below renders server-side, and in jsdom it would look for
// a canvas to measure text with (none there).
import { afterEach, describe, expect, it } from 'vitest'
import * as echarts from 'echarts'
import type { EChartsOption, LineSeriesOption, TooltipComponentOption, XAXisComponentOption } from 'echarts'
import type { LineChartSpec, QueryResult } from '../../../api/types'
import { lineMonthSeries } from '../../../test/fixtures/queryResults'
import { chartTypes } from '../../index'
import type { ChartRenderOutput } from '../../types'
import { lineModule } from '../index'

const spec: LineChartSpec = {
  specVersion: 1,
  datasetId: 1,
  chartType: 'LINE',
  dimensions: [{ fieldId: 102, timeGrain: 'MONTH' }],
  series: [{ fieldId: 101 }],
  measures: [{ fieldId: 104, aggregation: 'SUM' }],
}

function option(output: ChartRenderOutput): EChartsOption {
  if (output.kind !== 'echarts') throw new Error(`expected echarts, got ${output.kind}`)
  return output.option
}
const series = (o: EChartsOption) => o.series as LineSeriesOption[]
const categories = (o: EChartsOption) => (o.xAxis as XAXisComponentOption & { data: string[] }).data

let chart: echarts.ECharts | undefined
afterEach(() => {
  chart?.dispose()
  chart = undefined
})

describe('line module (US-44)', () => {
  it('is registered under LINE with its label and defaults', () => {
    expect(chartTypes.get('LINE')).toBe(lineModule)
    expect(lineModule.label).toBe('折线图')
    expect(lineModule.defaultOptions()).toEqual({ area: false, stacked: false, smooth: false, showPoints: true, showLegend: true })
  })

  it('one line per region over the months; a missing month is a gap, not 0 (snapshot)', () => {
    const output = lineModule.render(spec, lineMonthSeries)
    const o = option(output)
    expect(categories(o)).toEqual(['2026-01', '2026-02', '2026-03'])
    expect(series(o).map((s) => [s.name, s.data])).toEqual([
      ['华东', [4200.5, 3890, 4800]],
      ['华北', [3100, 2900, 3800]],
      ['华南', [2650.25, null, 5000]],
    ])
    expect(series(o).every((s) => s.connectNulls === false)).toBe(true)
    expect(output).toMatchSnapshot()

    chart = echarts.init(null, null, { renderer: 'svg', ssr: true, width: 600, height: 400 })
    chart.setOption(o)
    const drawn = chart.getOption() as EChartsOption
    expect((drawn.series as LineSeriesOption[])[2].data).toEqual([2650.25, null, 5000])
  })

  it('a date X axis goes in time order whatever the result order, empty date last', () => {
    const shuffled: QueryResult = {
      ...lineMonthSeries,
      rows: [[null, '华东', 1], ...[...lineMonthSeries.rows].reverse()],
      rowCount: lineMonthSeries.rowCount + 1,
    }
    const o = option(lineModule.render(spec, shuffled))
    expect(categories(o)).toEqual(['2026-01', '2026-02', '2026-03', '—'])
    expect(series(o).find((s) => s.name === '华东')?.data).toEqual([4200.5, 3890, 4800, 1])
  })

  it('labels the X axis by the time grain', () => {
    const quarter: QueryResult = {
      ...lineMonthSeries,
      columns: [{ ...lineMonthSeries.columns[0], timeGrain: 'QUARTER' }, ...lineMonthSeries.columns.slice(1)],
      rows: [
        ['2026-04-01', '华东', 2],
        ['2026-01-01', '华东', 1],
      ],
      rowCount: 2,
    }
    expect(categories(option(lineModule.render(spec, quarter)))).toEqual(['2026 Q1', '2026 Q2'])
  })

  it('a non-date X axis keeps the result order', () => {
    const regions: QueryResult = {
      columns: [
        { key: 'd0', kind: 'DIMENSION', fieldId: 101, label: '区域', dataType: 'STRING' },
        { key: 'm0', kind: 'MEASURE', fieldId: 104, label: '金额', dataType: 'DECIMAL', aggregation: 'SUM' },
      ],
      rows: [
        ['华南', 1],
        ['华东', 2],
      ],
      rowCount: 2,
      truncated: false,
      limit: 1000,
    }
    const o = option(lineModule.render({ ...spec, series: [], dimensions: [{ fieldId: 101 }] }, regions))
    expect(categories(o)).toEqual(['华南', '华东'])
    expect(series(o).map((s) => s.name)).toEqual(['金额（求和）'])
  })

  it('options: area, stacked only with area, smooth, points, legend', () => {
    const plain = series(option(lineModule.render(spec, lineMonthSeries)))[0]
    expect(plain).toMatchObject({ smooth: false, showSymbol: true })
    expect(plain).not.toHaveProperty('areaStyle')
    expect(plain).not.toHaveProperty('stack')

    const stackedLines = series(option(lineModule.render({ ...spec, options: { stacked: true } }, lineMonthSeries)))[0]
    expect(stackedLines).not.toHaveProperty('stack')

    const o = option(
      lineModule.render({ ...spec, options: { area: true, stacked: true, smooth: true, showPoints: false, showLegend: false } }, lineMonthSeries),
    )
    expect(series(o)[0]).toMatchObject({ areaStyle: {}, stack: 'total', smooth: true, showSymbol: false })
    expect(o.legend).toMatchObject({ show: false })
  })

  it('the tooltip escapes values from the database', () => {
    const o = option(lineModule.render(spec, lineMonthSeries))
    const formatter = (o.tooltip as TooltipComponentOption).formatter as (p: unknown) => string
    expect(formatter([{ name: '2026-01', seriesName: '<script>', value: null, marker: '' }])).toBe('2026-01<br/>&lt;script&gt;：—')
  })
})
