// Selected ranges, and merging, splitting and clearing the cells of one in the designer grid (PRD US-96, openapi.yaml `ReportCell`
// `rowSpan` / `columnSpan`). A merged cell is one cell at its top left corner; the positions it covers have none.
import type { ReportCell, ReportTemplate } from '../api/types'
import {
  cellLabel,
  clearCellsById,
  cloneTemplate,
  findCellAt,
  generateCellId,
  isMerged,
  MAX_CELLS,
  resetDanglingParents,
  sortCellsByPosition,
  spanOf,
  withSpans,
  type CellCoord,
  type GridMutationResult,
} from './gridModel'
import { textPartsOf } from './textParts'

/** Template rows and columns, 1-based and inclusive. */
export interface GridRange {
  top: number
  left: number
  bottom: number
  right: number
}

export function cellRange(cell: ReportCell): GridRange {
  return {
    top: cell.row,
    left: cell.column,
    bottom: cell.row + spanOf(cell, 'rowSpan') - 1,
    right: cell.column + spanOf(cell, 'columnSpan') - 1,
  }
}

function intersects(a: GridRange, b: GridRange): boolean {
  return a.top <= b.bottom && b.top <= a.bottom && a.left <= b.right && b.left <= a.right
}

function sameRange(a: GridRange, b: GridRange): boolean {
  return a.top === b.top && a.left === b.left && a.bottom === b.bottom && a.right === b.right
}

export function rangeLabel(range: GridRange): string {
  const from = cellLabel(range.top, range.left)
  const to = cellLabel(range.bottom, range.right)
  return from === to ? from : `${from}:${to}`
}

function mergedCells(template: ReportTemplate): ReportCell[] {
  return Array.isArray(template?.cells) ? template.cells.filter((c) => c && typeof c === 'object' && isMerged(c)) : []
}

/** Where the cell shown at a position has its content: the top left corner for one covered by a merged cell. */
export function anchorCoord(template: ReportTemplate, coord: CellCoord): CellCoord {
  const { row, column } = coord
  const position = { top: row, left: column, bottom: row, right: column }
  const covering = mergedCells(template).find((c) => intersects(cellRange(c), position))
  return covering ? { row: covering.row, column: covering.column } : coord
}

/** The rectangle from one position to the other, widened until no merged cell is only partly in it. */
export function selectedRange(template: ReportTemplate, from: CellCoord, to: CellCoord = from): GridRange {
  const range: GridRange = {
    top: Math.min(from.row, to.row),
    left: Math.min(from.column, to.column),
    bottom: Math.max(from.row, to.row),
    right: Math.max(from.column, to.column),
  }
  const merged = mergedCells(template).map(cellRange)
  for (let grown = true; grown; ) {
    const before = { ...range }
    for (const cell of merged) {
      if (!intersects(range, cell)) continue
      range.top = Math.min(range.top, cell.top)
      range.left = Math.min(range.left, cell.left)
      range.bottom = Math.max(range.bottom, cell.bottom)
      range.right = Math.max(range.right, cell.right)
    }
    grown = !sameRange(before, range)
  }
  return range
}

export function cellsIn(template: ReportTemplate, range: GridRange): ReportCell[] {
  return sortCellsByPosition(template.cells.filter((c) => intersects(cellRange(c), range)))
}

/** Whether there is more than one position, and not all of them one cell already. */
export function canMerge(template: ReportTemplate, range: GridRange): boolean {
  if (range.top === range.bottom && range.left === range.right) return false
  const cell = findCellAt(template, range.top, range.left)
  return !cell || !sameRange(cellRange(cell), range)
}

export function canSplit(template: ReportTemplate, range: GridRange): boolean {
  return mergedCells(template).some((c) => intersects(cellRange(c), range))
}

/** Cells of the range with something in them: a cell with an empty text and no conditions has nothing to lose. */
export function filledCells(template: ReportTemplate, range: GridRange): ReportCell[] {
  // The `text` of one with parameters is empty, too.
  return cellsIn(template, range).filter(
    ({ content, conditions }) =>
      content.type !== 'TEXT' || content.text !== '' || textPartsOf(content).length > 0 || Boolean(conditions?.length),
  )
}

/** Cells whose content merging the range throws away: all but the top left one. */
export function cellsClearedByMerge(template: ReportTemplate, range: GridRange): ReportCell[] {
  return filledCells(template, range).filter((c) => c.row !== range.top || c.column !== range.left)
}

export function canClear(template: ReportTemplate, range: GridRange): boolean {
  return cellsIn(template, range).length > 0
}

/** Clears all cells of the range; merged ones stay merged. */
export function clearRange(template: ReportTemplate, range: GridRange): GridMutationResult {
  const ids = new Set(cellsIn(template, range).map((c) => c.id))
  return { ...clearCellsById(template, ids), selection: { row: range.top, column: range.left } }
}

/**
 * Makes one cell of the range. It keeps what the top left one is (an empty text when there is none); all others
 * are removed, and explicit parents that pointed to them go back to `AUTO`.
 */
export function mergeCells(template: ReportTemplate, range: GridRange): GridMutationResult {
  const selection = { row: range.top, column: range.left }
  if (!canMerge(template, range)) return { template, selection, resetParents: [] }
  const next = cloneTemplate(template)
  const removed = cellsIn(next, range).filter((c) => c.row !== range.top || c.column !== range.left)
  const removedById = new Map(removed.map((c) => [c.id, { label: cellLabel(c.row, c.column) }]))
  const { cells, resetParents } = resetDanglingParents(
    next.cells.filter((c) => !removedById.has(c.id)),
    removedById,
  )
  const existing = cells.find((c) => c.row === range.top && c.column === range.left)
  if (!existing && cells.length >= MAX_CELLS) {
    return { template, selection, resetParents: [], blockedReason: `非空格子数已达上限（最多 ${MAX_CELLS} 个）` }
  }
  const target: ReportCell = existing ?? {
    id: generateCellId(template),
    ...selection,
    content: { type: 'TEXT', text: '' },
  }
  const merged = withSpans(target, range.bottom - range.top + 1, range.right - range.left + 1)
  next.cells = sortCellsByPosition([...cells.filter((c) => c !== existing), merged])
  return { template: next, selection, resetParents }
}

/** Splits every merged cell in the range; each keeps its content in its top left corner. */
export function splitCells(template: ReportTemplate, range: GridRange): GridMutationResult {
  const next = cloneTemplate(template)
  next.cells = next.cells.map((c) => (intersects(cellRange(c), range) ? withSpans(c, 1, 1) : c))
  return { template: next, selection: { row: range.top, column: range.left }, resetParents: [] }
}
