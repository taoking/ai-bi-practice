// The pivot table chart type (US-53, CR-006): rows (`dimensions`) × columns (`series`) with
// subtotals and totals computed by the database. Not registered yet: #440 adds it to
// charts/index.ts and `CHART_TYPES` together with the component that draws `kind: 'pivot'`.
// No `crossFilter`: a pivot table cannot be clicked to filter others (US-64).
import type { PivotChartSpec } from '../../api/types'
import type { ChannelDef, ChartTypeModule } from '../types'
import { PivotIcon } from './icon'
import { migrateToPivot } from './migrate'
import { PIVOT_DEFAULTS, renderPivot } from './render'

/** Drop zones of a pivot table (R5). US-48: any field may go to any zone. */
export const PIVOT_CHANNELS: readonly ChannelDef[] = [
  { key: 'dimensions', label: '行', accepts: 'any', min: 1, max: 3 },
  { key: 'series', label: '列', accepts: 'any', min: 0, max: 2 },
  { key: 'measures', label: '度量', accepts: 'any', min: 1, max: 5 },
]

export const pivotModule: ChartTypeModule<PivotChartSpec> = {
  type: 'PIVOT',
  label: '透视表',
  icon: PivotIcon,
  channels: PIVOT_CHANNELS,
  defaultOptions: () => ({ ...PIVOT_DEFAULTS }),
  // All but `pageSize` change the query (`SPEC_SHAPES.PIVOT.queryOptions`).
  styleOptions: [
    { key: 'showRowTotals', label: '行总计（最右列）', control: 'switch' },
    { key: 'showColumnTotals', label: '列总计（最下一行）', control: 'switch' },
    { key: 'showGrandTotal', label: '右下角总计', control: 'switch' },
    { key: 'showSubtotals', label: '行维度小计', control: 'switch' },
    {
      key: 'pageSize',
      label: '每页行数',
      control: 'choice',
      choices: [
        { value: 20, label: '20' },
        { value: 50, label: '50' },
        { value: 100, label: '100' },
      ],
    },
  ],
  // R5, R12 and R13 are contract rules, checked by spec/validate.ts.
  validate: () => [],
  render: renderPivot,
  drawsEmptyResult: (result) => result.truncated,
  migrateFrom: migrateToPivot,
}
