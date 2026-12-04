// Option parts shared by the bar and line modules. Written for ECharts 6: `grid.containLabel` is
// deprecated there (use `outerBoundsMode` / `outerBoundsContain`), and the default legend sits at
// the bottom, so the legend position is set explicitly.
import type { GridComponentOption, LegendComponentOption, TooltipComponentOption } from 'echarts'
import type { ChannelDef } from '../types'
import { axisTooltip } from './formatters'

/** Drop zones of bar and line charts (R5). US-48: any field may go to any zone. */
export const CARTESIAN_CHANNELS: readonly ChannelDef[] = [
  { key: 'dimensions', label: 'X 轴', accepts: 'any', min: 1, max: 1 },
  { key: 'measures', label: '度量', accepts: 'any', min: 1, max: 5 },
  { key: 'series', label: '系列', accepts: 'any', min: 0, max: 1 },
]

export function grid(showLegend: boolean): GridComponentOption {
  return {
    left: 12,
    right: 24,
    top: showLegend ? 40 : 16,
    bottom: 12,
    // The axis labels stay inside the chart (was `containLabel: true` before ECharts 6).
    outerBoundsMode: 'same',
    outerBoundsContain: 'axisLabel',
  }
}

export function legend(show: boolean): LegendComponentOption {
  return { show, type: 'scroll', top: 0 }
}

export function tooltip(pointer: 'shadow' | 'line'): TooltipComponentOption {
  return { trigger: 'axis', confine: true, axisPointer: { type: pointer }, formatter: axisTooltip }
}
