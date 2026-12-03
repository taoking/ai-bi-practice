// Line spec + query result → ECharts option (US-44). Pure (架构 §3.5).
// - A date X dimension goes in time order whatever the result order, labelled by its time grain.
// - A missing group is a gap in the line (`null`, `connectNulls: false`), never 0.
// - `stacked` only applies to areas (openapi.yaml `LineOptions`).
import type { LineSeriesOption } from 'echarts'
import type { LineChartSpec, LineOptions, QueryResult } from '../../api/types'
import { grid, legend, tooltip } from '../cartesian/option'
import { pivot } from '../cartesian/pivot'
import type { ChartRenderOutput } from '../types'

/** `LineOptions` defaults (openapi.yaml). */
export const LINE_DEFAULTS: Required<LineOptions> = {
  area: false,
  stacked: false,
  smooth: false,
  showPoints: true,
  showLegend: true,
}

export function renderLine(spec: LineChartSpec, result: QueryResult): ChartRenderOutput {
  const options = { ...LINE_DEFAULTS, ...spec.options }
  const stacked = options.area && options.stacked
  const { categories, series } = pivot(result, { timeOrder: true })

  const lines: LineSeriesOption[] = series.map((s) => ({
    type: 'line',
    name: s.name,
    data: s.data,
    connectNulls: false,
    smooth: options.smooth,
    showSymbol: options.showPoints,
    ...(options.area ? { areaStyle: {} } : {}),
    ...(stacked ? { stack: 'total' } : {}),
  }))

  return {
    kind: 'echarts',
    option: {
      grid: grid(options.showLegend),
      legend: legend(options.showLegend),
      tooltip: tooltip('line'),
      // The line starts at the first category and ends at the last one (no half-band margins).
      xAxis: { type: 'category', data: categories, boundaryGap: false },
      yAxis: { type: 'value' },
      series: lines,
    },
  }
}
