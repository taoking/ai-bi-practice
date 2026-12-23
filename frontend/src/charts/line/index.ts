// The line / area chart type (US-44): channels as the bar chart; line or area, stacked areas,
// smooth lines, data points, legend.
import type { LineChartSpec } from '../../api/types'
import { cartesianPicker } from '../cartesian/crossFilter'
import { migrateToCartesian, sameType } from '../cartesian/migrate'
import { CARTESIAN_CHANNELS } from '../cartesian/option'
import type { ChartTypeModule } from '../types'
import { LineIcon } from './icon'
import { clickableLines, LINE_DEFAULTS, renderLine } from './render'

export const lineModule: ChartTypeModule<LineChartSpec> = {
  type: 'LINE',
  label: '折线图',
  icon: LineIcon,
  channels: CARTESIAN_CHANNELS,
  defaultOptions: () => ({ ...LINE_DEFAULTS }),
  styleOptions: [
    {
      key: 'area',
      label: '样式',
      control: 'choice',
      choices: [
        { value: false, label: '折线' },
        { value: true, label: '面积' },
      ],
    },
    // `stacked` only applies to areas (openapi.yaml `LineOptions`).
    { key: 'stacked', label: '堆叠', control: 'switch', shownWhen: { key: 'area', value: true } },
    { key: 'smooth', label: '平滑', control: 'switch' },
    { key: 'showPoints', label: '显示数据点', control: 'switch' },
    { key: 'showLegend', label: '显示图例', control: 'switch' },
  ],
  // R5 (channel counts) and R16 (series → one measure) are contract rules, checked by spec/validate.ts.
  validate: () => [],
  render: renderLine,
  crossFilter: (_spec, result) => cartesianPicker(result, { timeOrder: true }),
  clickableSeries: clickableLines,
  migrateFrom(prev) {
    const same = sameType<LineChartSpec>(prev, 'LINE')
    if (same) return { spec: same, dropped: [] }
    const { fields, dropped } = migrateToCartesian(prev)
    const { showLegend, ...rest } = fields
    const spec: LineChartSpec = {
      specVersion: prev.specVersion,
      datasetId: prev.datasetId,
      chartType: 'LINE',
      ...rest,
      options: { ...LINE_DEFAULTS, ...(showLegend === undefined ? {} : { showLegend }) },
    }
    return { spec, dropped }
  },
}
