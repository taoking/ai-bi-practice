// The KPI card type (US-45): one measure, no dimension; optional fixed target with the
// achievement rate. An empty result shows "—" rather than the container's "没有数据" (产品决定, #101).
import type { KpiChartSpec } from '../../api/types'
import type { ChartTypeModule } from '../types'
import { KpiIcon } from './icon'
import { KPI_DEFAULTS, migrateToKpi } from './migrate'
import { renderKpi } from './render'

export const kpiModule: ChartTypeModule<KpiChartSpec> = {
  type: 'KPI',
  label: '指标卡',
  icon: KpiIcon,
  channels: [{ key: 'measures', label: '度量', accepts: 'any', min: 1, max: 1 }],
  defaultOptions: () => ({ ...KPI_DEFAULTS }),
  styleOptions: [{ key: 'target', label: '目标值', control: 'number', placeholder: '不设置' }],
  // R5 (one measure) is a contract rule, checked by spec/validate.ts.
  validate: () => [],
  render: renderKpi,
  drawsEmptyResult: true,
  migrateFrom: migrateToKpi,
}
