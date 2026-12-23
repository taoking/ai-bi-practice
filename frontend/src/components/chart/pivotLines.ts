// The header and the lines of one page of a pivot table (US-53), ready to draw by PivotTable.vue:
// cells formatted, equal header values merged, subtotals and "续" in place. Pure.
import type { CellValue, ResultColumn } from '../../api/types'
import type { PivotCell, PivotLine, PivotOutput, PivotRow, PivotSubtotal } from '../../charts/index'
import { formatCell } from '../../utils/format'

export const PAGE_SIZES: readonly number[] = [20, 50, 100]

/** Shown where the value exists but was cut off by the row limit, unlike no data (blank) and `null` ("—"). */
export const NOT_RETURNED = '未返回'
export const CONTINUED = '（续）'
export const TOTAL = '总计'
export const SUBTOTAL = ' 小计'

export interface HeaderCell {
  text: string
  /** "（续）" or " 小计": kept apart so that a long name is cut short, not this. */
  suffix?: string
  colspan: number
  rowspan: number
}

export interface ValueCell {
  text: string
  /** `none`: there is no data. `empty`: the value is null. */
  state: 'value' | 'empty' | 'none' | 'not-returned'
}

export interface TableLine {
  kind: 'row' | 'subtotal'
  /** Only the header cells that start on this line: the ones above span the rest. */
  headers: HeaderCell[]
  cells: ValueCell[]
}

const NO_DATA: ValueCell = { text: '', state: 'none' }
const CUT: ValueCell = { text: NOT_RETURNED, state: 'not-returned' }

function valueCell(value: CellValue, column: ResultColumn): ValueCell {
  return { text: formatCell(value, column), state: value === null ? 'empty' : 'value' }
}

/** The number of columns with values, without the row totals. */
export function valueColumnCount(output: PivotOutput): number {
  return output.columns.length * output.measures.length
}

/** The cells of a line: the measures of each column combination, then of the row total. */
export function lineCells(line: PivotLine, output: PivotOutput): ValueCell[] {
  const { measures } = output
  const cells: ValueCell[] = []
  const add = (cell: PivotCell | null | undefined): void => {
    measures.forEach((measure, i) => {
      if (cell === undefined || cell === null) cells.push(NO_DATA)
      else cells.push(cell === 'not-returned' ? CUT : valueCell(cell[i] ?? null, measure))
    })
  }
  output.columns.forEach((_, i) => add(line.cells.get(i)))
  if (output.hasRowTotals) add(line.total)
  return cells
}

const sameGroup = (a: readonly CellValue[], b: readonly CellValue[], level: number): boolean => {
  for (let i = 0; i < level; i++) if (a[i] !== b[i]) return false
  return true
}

/**
 * One header row per column dimension: neighbours with the same value (under the same outer values)
 * are one cell. The row with the measures below them is not included.
 */
export function columnHeaders(output: PivotOutput): HeaderCell[][] {
  return output.columnDimensions.map((dimension, level) => {
    const cells: HeaderCell[] = []
    output.columns.forEach((values, i) => {
      if (i > 0 && sameGroup(output.columns[i - 1], values, level + 1)) {
        cells[cells.length - 1].colspan += output.measures.length
      } else {
        cells.push({ text: formatCell(values[level], dimension), colspan: output.measures.length, rowspan: 1 })
      }
    })
    return cells
  })
}

/**
 * The lines of the rows `start` to `end` (exclusive). Subtotals come after the last row of their
 * group, so a group that goes on has none on this page; one that began on an earlier page has its
 * name again, marked "续".
 */
export function pageLines(output: PivotOutput, start: number, end: number): TableLine[] {
  const { rows, rowDimensions } = output
  const depth = rowDimensions.length
  const last = Math.min(end, rows.length)
  const subtotalsAfter = new Map<number, PivotSubtotal[]>()
  for (const subtotal of output.subtotals) {
    if (subtotal.lastRow < start || subtotal.lastRow >= last) continue
    const list = subtotalsAfter.get(subtotal.lastRow)
    if (list) list.push(subtotal)
    else subtotalsAfter.set(subtotal.lastRow, [subtotal])
  }

  const lines: TableLine[] = []
  /** By row dimension: the header cell that spans the current line. */
  const open: HeaderCell[] = []
  const headersOf = (row: PivotRow, i: number): HeaderCell[] => {
    const headers: HeaderCell[] = []
    rowDimensions.forEach((dimension, level) => {
      const sameAsAbove = i > 0 && level < depth - 1 && sameGroup(rows[i - 1].keys, row.keys, level + 1)
      if (sameAsAbove && i > start) {
        open[level].rowspan++
        return
      }
      open[level] = { text: formatCell(row.keys[level], dimension), colspan: 1, rowspan: 1 }
      if (sameAsAbove) open[level].suffix = CONTINUED
      headers.push(open[level])
    })
    return headers
  }

  for (let i = start; i < last; i++) {
    lines.push({ kind: 'row', headers: headersOf(rows[i], i), cells: lineCells(rows[i], output) })
    for (const subtotal of subtotalsAfter.get(i) ?? []) {
      const { level, keys } = subtotal
      // Inside the groups further out; its own name takes the place of the group's and the rest.
      for (let outer = 0; outer < level - 1; outer++) open[outer].rowspan++
      const text = formatCell(keys[level - 1], rowDimensions[level - 1])
      lines.push({
        kind: 'subtotal',
        headers: [{ text, suffix: SUBTOTAL, colspan: depth - level + 1, rowspan: 1 }],
        cells: lineCells(subtotal, output),
      })
    }
  }
  return lines
}
