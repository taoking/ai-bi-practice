// Client-side sort of the rows a table already fetched (US-42, view page and dashboards): no new
// query. Empty cells go last in both directions, as the backend sorts them (US-22).
import type { CellValue, DataType, SortDirection } from '../../api/types'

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
