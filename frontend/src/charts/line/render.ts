// Line spec + query result → ECharts option (US-44). Pure (架构 §3.5).
// - A date X dimension goes in time order whatever the result order, labelled by its time grain.
// - A missing group is a gap in the line (`null`, `connectNulls: false`), never 0.
// - `stacked` only applies to areas (openapi.yaml `LineOptions`).
import type { EChartsOption, LineSeriesOption } from 'echarts'
import type { LineChartSpec, LineOptions, QueryResult } from '../../api/types'
import { grid, legend, tooltip } from '../cartesian/option'
import { pivot, type CartesianSeries } from '../cartesian/pivot'
import { DIMMED_OPACITY, type ChartPoint } from '../crossFilter'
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

const AREA_OPACITY = 0.7 // ECharts' own default
const SELECTED_POINT_SIZE = 12

/**
 * The lines while they can be clicked (US-64). With `triggerEvent` the line and the area answer
 * clicks between the points too: with "显示数据点" off, or too many points for ECharts to draw
 * them all, there is otherwise nothing to click but the point under the mouse. Such a click has no
 * data index; EChart.vue takes the nearest category, the one the tooltip shows.
 *
 * With a selection, lines without a selected point fade; the others show that point only.
 */
export function clickableLines(option: EChartsOption, isSelected: ((point: ChartPoint) => boolean) | null): LineSeriesOption[] {
  const lines = option.series as (Omit<LineSeriesOption, 'data'> & { data: CartesianSeries['data'] })[]
  return lines.map((s, seriesIndex) => {
    const selected = s.data.map((_, dataIndex) => isSelected?.({ kind: 'mark', seriesIndex, dataIndex }) ?? false)
    const hasSelected = selected.includes(true)
    const opacity = isSelected && !hasSelected ? DIMMED_OPACITY : 1
    return {
      ...s,
      triggerEvent: true,
      showSymbol: hasSelected || s.showSymbol,
      showAllSymbol: hasSelected ? true : 'auto',
      lineStyle: { opacity },
      itemStyle: { opacity },
      ...(s.areaStyle ? { areaStyle: { opacity: AREA_OPACITY * opacity } } : {}),
      data: hasSelected
        ? s.data.map((value, i) =>
            selected[i]
              ? { value, symbol: 'circle', symbolSize: SELECTED_POINT_SIZE }
              : { value, itemStyle: { opacity: 0 }, emphasis: { itemStyle: { opacity: 1 } } },
          )
        : s.data,
    }
  })
}
