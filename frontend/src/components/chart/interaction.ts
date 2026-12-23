import type { SeriesOption } from 'echarts'
import type { ChartPoint } from '../../charts/index'

/** How a chart that can be clicked behaves (US-64). Views without one take no clicks. */
export interface ChartInteraction {
  /** Whether a click on the point selects something. */
  isClickable(point: ChartPoint): boolean
  /** Whether the point is in the current selection; `null`: nothing on this chart is selected. */
  isSelected: ((point: ChartPoint) => boolean) | null
  /** ECharts views: the series to draw in place of the option's (the module's `clickableSeries`). */
  series?: SeriesOption[]
}
