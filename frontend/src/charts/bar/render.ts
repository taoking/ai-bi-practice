// Bar spec + query result → ECharts option (US-43). Pure (架构 §3.5).
import type { BarSeriesOption, XAXisComponentOption, YAXisComponentOption } from 'echarts'
import type { BarChartSpec, BarOptions, QueryResult } from '../../api/types'
import { valueLabel } from '../cartesian/formatters'
import { grid, legend, tooltip } from '../cartesian/option'
import { pivot } from '../cartesian/pivot'
import type { ChartRenderOutput } from '../types'

/** `BarOptions` defaults (openapi.yaml). */
export const BAR_DEFAULTS: Required<BarOptions> = {
  orientation: 'VERTICAL',
  stacking: 'GROUPED',
  showLegend: true,
  showLabels: false,
}

export function renderBar(spec: BarChartSpec, result: QueryResult): ChartRenderOutput {
  const options = { ...BAR_DEFAULTS, ...spec.options }
  const horizontal = options.orientation === 'HORIZONTAL'
  const stacked = options.stacking === 'STACKED'
  const { categories, series } = pivot(result, { timeOrder: false })

  // Horizontal: categories top to bottom in result order, like the rows of a table.
  const categoryAxis: XAXisComponentOption & YAXisComponentOption = { type: 'category', data: categories, inverse: horizontal }
  const valueAxis: XAXisComponentOption & YAXisComponentOption = { type: 'value' }

  const bars: BarSeriesOption[] = series.map((s) => ({
    type: 'bar',
    name: s.name,
    data: s.data,
    ...(stacked ? { stack: 'total' } : {}),
    label: {
      show: options.showLabels,
      position: stacked ? 'inside' : horizontal ? 'right' : 'top',
      formatter: valueLabel,
    },
  }))

  return {
    kind: 'echarts',
    option: {
      grid: grid(options.showLegend),
      legend: legend(options.showLegend),
      tooltip: tooltip('shadow'),
      xAxis: horizontal ? valueAxis : categoryAxis,
      yAxis: horizontal ? categoryAxis : valueAxis,
      series: bars,
    },
  }
}
