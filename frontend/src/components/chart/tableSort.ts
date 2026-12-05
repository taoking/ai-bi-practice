// Client-side sort of the rows a table already fetched (US-42, view page and dashboards), plus
// mapping between result columns and spec `Sort` keys for server-side header sorting in the editor.
// Empty cells go last in both directions, as the backend sorts them (US-22).
import type { CellValue, DataType, ResultColumn, Sort, SortDirection } from '../../api/types'

const collator = new Intl.Collator('zh-Hans-CN', { numeric: true })

/** Compares two non-null cells of one column. */
function compare(a: Exclude<CellValue, null>, b: Exclude<CellValue, null>, dataType: DataType): number {
  if (typeof a === 'number' && typeof b === 'number') return a - b
  if (typeof a === 'boolean' && typeof b === 'boolean') return Number(a) - Number(b)
  const x = String(a)
  const y = String(b)
  // DATE / DATETIME values are ISO strings: their code-unit order is the time order.
  if (dataType === 'STRING') return collator.compare(x, y)
  return x < y ? -1 : x > y ? 1 : 0
}

/** A sorted copy of `rows` by the cell at `index`; ties keep their order. */
export function sortRows(
  rows: readonly CellValue[][],
  index: number,
  direction: SortDirection,
  dataType: DataType,
): CellValue[][] {
  const sign = direction === 'ASC' ? 1 : -1
  return [...rows].sort((r1, r2) => {
    const a = r1[index]
    const b = r2[index]
    if (a === null || b === null) return a === b ? 0 : a === null ? 1 : -1
    return sign * compare(a, b, dataType)
  })
}

/**
 * Turns a clicked table column and direction into a spec `Sort` key (US-42 editor sorting), or
 * `null` if the column cannot be sorted (e.g. `UNKNOWN` or without a dataset field).
 */
export function columnToSort(column: ResultColumn, direction: SortDirection): Sort | null {
  if (column.dataType === 'UNKNOWN' || column.fieldId == null) return null
  if (column.kind === 'MEASURE') {
    if (!column.aggregation) return null
    return { fieldId: column.fieldId, aggregation: column.aggregation, direction }
  }
  return { fieldId: column.fieldId, direction }
}

/** Finds the sortable column matching a spec `Sort` key, or `null` when none matches. */
export function findSortColumn(
  columns: readonly ResultColumn[],
  sort: Sort | null | undefined,
): ResultColumn | null {
  if (!sort) return null
  return (
    columns.find((c) => {
      if (c.dataType === 'UNKNOWN' || c.fieldId !== sort.fieldId) return false
      if (sort.aggregation !== undefined) {
        return c.kind === 'MEASURE' && c.aggregation === sort.aggregation
      }
      return c.kind !== 'MEASURE'
    }) ?? null
  )
}
