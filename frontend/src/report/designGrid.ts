// Table rows of the designer grid: one slot per position, one for all positions of a merged cell.
import type { ReportCell, ReportTemplate } from '../api/types'
import { sortCellsByPosition, spanOf } from './gridModel'

export interface DesignGridSlot {
  row: number
  column: number
  rowSpan: number
  columnSpan: number
  cell?: ReportCell
}

export interface DesignGridRow {
  row: number
  slots: DesignGridSlot[]
}

/**
 * Tolerates a template shown read-only: spans end at the border, and a merged cell that would cover another one is
 * shown unmerged, so that no cell is hidden.
 */
export function designGridRows(template: ReportTemplate): DesignGridRow[] {
  const { rowCount, columnCount } = template
  const at = (row: number, column: number) => (row - 1) * columnCount + column - 1
  const cells: ReportCell[] = (Array.isArray(template.cells) ? template.cells : []).filter(
    (c) =>
      c && typeof c === 'object' && c.row >= 1 && c.row <= rowCount && c.column >= 1 && c.column <= columnCount,
  )
  const byPosition = new Map(cells.map((cell) => [at(cell.row, cell.column), cell]))
  const covered = new Uint8Array(rowCount * columnCount)
  const slotByPosition = new Map<number, DesignGridSlot>()

  for (const cell of sortCellsByPosition(cells)) {
    const { row, column } = cell
    let rowSpan = Math.min(spanOf(cell, 'rowSpan'), rowCount - row + 1)
    let columnSpan = Math.min(spanOf(cell, 'columnSpan'), columnCount - column + 1)
    const rest: number[] = []
    for (let r = row; r < row + rowSpan; r++) {
      for (let c = column; c < column + columnSpan; c++) {
        if (r !== row || c !== column) rest.push(at(r, c))
      }
    }
    if (rest.some((position) => covered[position] || byPosition.has(position))) {
      rowSpan = 1
      columnSpan = 1
    } else {
      for (const position of rest) covered[position] = 1
    }
    slotByPosition.set(at(row, column), { row, column, rowSpan, columnSpan, cell })
  }

  return Array.from({ length: rowCount }, (_, r) => {
    const row = r + 1
    const slots: DesignGridSlot[] = []
    for (let column = 1; column <= columnCount; column++) {
      const position = at(row, column)
      if (covered[position]) continue
      slots.push(slotByPosition.get(position) ?? { row, column, rowSpan: 1, columnSpan: 1 })
    }
    return { row, slots }
  })
}
