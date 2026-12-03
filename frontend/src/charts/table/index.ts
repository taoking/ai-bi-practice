// The table chart type (US-42): detail (`DETAIL`) and summary (`AGGREGATE`) modes, client-side
// paging and sorting of the fetched rows.
import type { TableChartSpec } from '../../api/types'
import type { ChartTypeModule } from '../types'
import { TABLE_CHANNELS } from './channels'
import { TableIcon } from './icon'
import { migrateToTable } from './migrate'
import { DEFAULT_PAGE_SIZE, renderTable } from './render'

export const tableModule: ChartTypeModule<TableChartSpec> = {
  type: 'TABLE',
  label: '明细表',
  icon: TableIcon,
  channels: TABLE_CHANNELS,
  defaultOptions: () => ({ pageSize: DEFAULT_PAGE_SIZE }),
  // R15 (channel counts per mode) is a contract rule, already checked by spec/validate.ts.
  validate: () => [],
  render: renderTable,
  migrateFrom: migrateToTable,
}
