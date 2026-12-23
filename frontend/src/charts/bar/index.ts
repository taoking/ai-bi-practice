// The bar chart type (US-43): X dimension, 1～5 measures or one measure split by a series
// dimension; vertical / horizontal, grouped / stacked, legend, value labels.
import type { BarChartSpec } from '../../api/types'
import { cartesianPicker } from '../cartesian/crossFilter'
import { migrateToCartesian, sameType } from '../cartesian/migrate'
import { CARTESIAN_CHANNELS } from '../cartesian/option'
import type { ChartTypeModule } from '../types'
import { BarIcon } from './icon'
import { BAR_DEFAULTS, clickableBars, renderBar } from './render'

export const barModule: ChartTypeModule<BarChartSpec> = {
  type: 'BAR',
  label: '柱状图',
  icon: BarIcon,
  channels: CARTESIAN_CHANNELS,
  defaultOptions: () => ({ ...BAR_DEFAULTS }),
  styleOptions: [
    {
      key: 'orientation',
      label: '方向',
      control: 'choice',
      choices: [
        { value: 'VERTICAL', label: '纵向' },
        { value: 'HORIZONTAL', label: '横向' },
      ],
    },
    {
      key: 'stacking',
      label: '多个度量或系列',
      control: 'choice',
      choices: [
        { value: 'GROUPED', label: '分组' },
        { value: 'STACKED', label: '堆叠' },
      ],
    },
    { key: 'showLegend', label: '显示图例', control: 'switch' },
    { key: 'showLabels', label: '显示数值标签', control: 'switch' },
  ],
  // R5 (channel counts) and R16 (series → one measure) are contract rules, checked by spec/validate.ts.
  validate: () => [],
  render: renderBar,
  crossFilter: (_spec, result) => cartesianPicker(result, { timeOrder: false }),
  clickableSeries: clickableBars,
  migrateFrom(prev) {
    const same = sameType<BarChartSpec>(prev, 'BAR')
    if (same) return { spec: same, dropped: [] }
    const { fields, dropped } = migrateToCartesian(prev)
    const { showLegend, ...rest } = fields
    const spec: BarChartSpec = {
      specVersion: prev.specVersion,
      datasetId: prev.datasetId,
      chartType: 'BAR',
      ...rest,
      options: { ...BAR_DEFAULTS, ...(showLegend === undefined ? {} : { showLegend }) },
    }
    return { spec, dropped }
  },
}
