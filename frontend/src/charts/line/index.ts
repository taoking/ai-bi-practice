// The line / area chart type (US-44): channels as the bar chart; line or area, stacked areas,
// smooth lines, data points, legend.
import type { LineChartSpec } from '../../api/types'
import { migrateToCartesian, sameType } from '../cartesian/migrate'
import { CARTESIAN_CHANNELS } from '../cartesian/option'
import type { ChartTypeModule } from '../types'
import { LineIcon } from './icon'
import { LINE_DEFAULTS, renderLine } from './render'

export const lineModule: ChartTypeModule<LineChartSpec> = {
  type: 'LINE',
  label: '折线图',
  icon: LineIcon,
  channels: CARTESIAN_CHANNELS,
  defaultOptions: () => ({ ...LINE_DEFAULTS }),
  // R5 (channel counts) and R16 (series → one measure) are contract rules, checked by spec/validate.ts.
  validate: () => [],
  render: renderLine,
  migrateFrom(prev) {
    const same = sameType<LineChartSpec>(prev, 'LINE')
    if (same) return { spec: same, dropped: [] }
    const { fields, dropped } = migrateToCartesian(prev)
    const { showLegend, limit, ...rest } = fields
    const spec: LineChartSpec = {
      specVersion: prev.specVersion,
      datasetId: prev.datasetId,
      chartType: 'LINE',
      ...rest,
      options: { ...LINE_DEFAULTS, ...(showLegend === undefined ? {} : { showLegend }) },
    }
    if (limit !== undefined) spec.limit = limit
    return { spec, dropped }
  },
}
