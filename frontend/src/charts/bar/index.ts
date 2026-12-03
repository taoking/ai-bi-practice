// The bar chart type (US-43): X dimension, 1～5 measures or one measure split by a series
// dimension; vertical / horizontal, grouped / stacked, legend, value labels.
import type { BarChartSpec } from '../../api/types'
import { migrateToCartesian, sameType } from '../cartesian/migrate'
import { CARTESIAN_CHANNELS } from '../cartesian/option'
import type { ChartTypeModule } from '../types'
import { BarIcon } from './icon'
import { BAR_DEFAULTS, renderBar } from './render'

export const barModule: ChartTypeModule<BarChartSpec> = {
  type: 'BAR',
  label: '柱状图',
  icon: BarIcon,
  channels: CARTESIAN_CHANNELS,
  defaultOptions: () => ({ ...BAR_DEFAULTS }),
  // R5 (channel counts) and R16 (series → one measure) are contract rules, checked by spec/validate.ts.
  validate: () => [],
  render: renderBar,
  migrateFrom(prev) {
    const same = sameType<BarChartSpec>(prev, 'BAR')
    if (same) return { spec: same, dropped: [] }
    const { fields, dropped } = migrateToCartesian(prev)
    const { showLegend, limit, ...rest } = fields
    const spec: BarChartSpec = {
      specVersion: prev.specVersion,
      datasetId: prev.datasetId,
      chartType: 'BAR',
      ...rest,
      options: { ...BAR_DEFAULTS, ...(showLegend === undefined ? {} : { showLegend }) },
    }
    if (limit !== undefined) spec.limit = limit
    return { spec, dropped }
  },
}
