// Table spec + query result → table data (US-42). Pure (架构 §3.5): cells stay raw, the table
// formats them (utils/format.ts `formatCell`) and sorts them client-side.
import type { QueryResult, TableChartSpec, TableOptions } from '../../api/types'
import { columnLabel } from '../../utils/format'
import { toSelections, type ChartPicker } from '../crossFilter'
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

/** A cell stands for the value of its own column only (US-64); measures and detail columns for nothing. */
export function tablePicker(result: QueryResult): ChartPicker {
  const columnIndex = new Map(result.columns.map((c, i) => [c.key, i]))
  return {
    pick(point) {
      if (point.kind !== 'cell') return null
      const index = columnIndex.get(point.columnKey)
      const row = result.rows[point.row]
      if (index === undefined || !row) return null
      return toSelections([{ column: result.columns[index], value: row[index] ?? null }])
    },
    *points() {
      for (let row = 0; row < result.rows.length; row++) {
        for (const column of result.columns) yield { kind: 'cell', row, columnKey: column.key }
      }
    },
  }
}
