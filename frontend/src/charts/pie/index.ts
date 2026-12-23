// The pie / donut chart type (US-46): 1 dimension + 1 measure (both required), default limit 50,
// slices ordered by measure descending; pie / donut style and percent labels.
import type { PieChartSpec } from '../../api/types'
import type { ChannelDef, ChartTypeModule } from '../types'
import { PieIcon } from './icon'
import { migrateToPie } from './migrate'
import { clickableSlices, PIE_DEFAULTS, piePicker, renderPie } from './render'

/** Drop zones of a pie / donut chart (R5). US-48: any field may go to any zone. */
export const PIE_CHANNELS: readonly ChannelDef[] = [
  { key: 'dimensions', label: '维度', accepts: 'any', min: 1, max: 1 },
  { key: 'measures', label: '度量', accepts: 'any', min: 1, max: 1 },
]

export const pieModule: ChartTypeModule<PieChartSpec> = {
  type: 'PIE',
  label: '饼图',
  icon: PieIcon,
  channels: PIE_CHANNELS,
  defaultOptions: () => ({ ...PIE_DEFAULTS }),
  styleOptions: [
    {
      key: 'donut',
      label: '样式',
      control: 'choice',
      choices: [
        { value: false, label: '饼图' },
        { value: true, label: '环图' },
      ],
    },
    { key: 'showPercent', label: '显示百分比标签', control: 'switch' },
  ],
  // R5 (1 dimension, 1 measure) is a contract rule, checked by spec/validate.ts.
  validate: () => [],
  render: renderPie,
  crossFilter: (_spec, result) => piePicker(result),
  clickableSeries: clickableSlices,
  migrateFrom: migrateToPie,
}
