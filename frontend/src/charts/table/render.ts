// Table spec + query result → table data (US-42). Pure (架构 §3.5): cells stay raw, the table
// formats them (utils/format.ts `formatCell`) and sorts them client-side.
import type { QueryResult, TableChartSpec, TableOptions } from '../../api/types'
import { columnLabel } from '../../utils/format'
import type { ChartRenderOutput } from '../types'

export const DEFAULT_PAGE_SIZE: NonNullable<TableOptions['pageSize']> = 20

export function renderTable(spec: TableChartSpec, result: QueryResult): ChartRenderOutput {
  return {
    kind: 'table',
    columns: result.columns.map((c) => ({ ...c, label: columnLabel(c) })),
    rows: result.rows,
    pageSize: spec.options?.pageSize ?? DEFAULT_PAGE_SIZE,
  }
}
