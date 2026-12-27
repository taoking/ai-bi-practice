// Expands a sparse `ReportResult` into table rows ready for a plain `<table>` (架构 §3.7).
// Covered positions inside a merged cell's `rowSpan` / `columnSpan` are omitted so the table
// never emits overlapping `<td>` elements. Runs in O(rowCount * columnCount).
import { cellStyles } from './cellCss'
import type { DataType, ReportCellStyle, ReportBorders, ReportResult, ReportResultCell } from '../api/types'
import { formatReportCell, reportCellAlign, type ReportCellAlign } from './format'

export interface RenderReportCell {
  /** 1-based result row index. */
  row: number
  /** 1-based result column index. */
  column: number
  rowSpan: number
  columnSpan: number
  text: string
  align: ReportCellAlign
  empty: boolean
  dataType?: DataType
  /** Set in the template; without them the cell only has grid lines. */
  borders?: ReportBorders
  style?: ReportCellStyle
}

export interface RenderReportRow {
  /** 1-based result row index. */
  row: number
  cells: RenderReportCell[]
}

/**
 * Width of a column without one when others have one. Holds the 14 characters of the exported file
 * (`ExcelExporter.DEFAULT_COLUMN_WIDTH`, 98px) besides the padding, so that `1,234,567.89` stays on one line.
 */
export const DEFAULT_RESULT_COLUMN_WIDTH = 120

/** Widths of all columns, or `null` when none is set and the contents decide. */
export function resultColumnWidths(result: ReportResult): number[] | null {
  const { columnWidths, columnCount } = result
  if (!columnWidths?.some((width) => width !== null)) return null
  return Array.from({ length: columnCount }, (_, i) => columnWidths[i] ?? DEFAULT_RESULT_COLUMN_WIDTH)
}

/**
 * Builds the grid of `<td>` cells row by row from a sparse `ReportResult`.
 * - Positions not listed in `result.cells` become blank `1 × 1` cells unless covered by a merge.
 * - Cells outside `1..rowCount` × `1..columnCount` or whose anchor is already covered are ignored.
 * - Spans extending past the table bounds are clamped to the table edge.
 */
export function buildReportGrid(result: ReportResult): RenderReportRow[] {
  const rowCount = Math.max(0, Math.floor(result.rowCount))
  const columnCount = Math.max(0, Math.floor(result.columnCount))
  if (rowCount === 0 || columnCount === 0) return []

  const totalSlots = rowCount * columnCount
  /** 0 = empty, 1 = cell anchor placed here, 2 = covered by an earlier merged cell. */
  const occupancy = new Uint8Array(totalSlots)
  const anchors = new Map<number, ReportResultCell>()

  for (const cell of result.cells) {
    const r = cell.row
    const c = cell.column
    if (r < 1 || r > rowCount || c < 1 || c > columnCount) continue
    const idx = (r - 1) * columnCount + (c - 1)
    if (occupancy[idx] !== 0) continue

    const rawRowSpan = cell.rowSpan !== undefined && cell.rowSpan > 1 ? Math.floor(cell.rowSpan) : 1
    const rawColSpan = cell.columnSpan !== undefined && cell.columnSpan > 1 ? Math.floor(cell.columnSpan) : 1
    const rowSpan = Math.min(rawRowSpan, rowCount - r + 1)
    const columnSpan = Math.min(rawColSpan, columnCount - c + 1)

    // Ensure the span does not collide with an already occupied slot (defensive guard if backend
    // sends unsorted cells); shrink or skip if a collision is detected.
    let safeRowSpan = rowSpan
    let safeColSpan = columnSpan
    let collided = false
    for (let rr = 0; rr < safeRowSpan && !collided; rr++) {
      for (let cc = 0; cc < safeColSpan; cc++) {
        if (occupancy[(r - 1 + rr) * columnCount + (c - 1 + cc)] !== 0) {
          collided = true
          break
        }
      }
    }
    if (collided) {
      safeRowSpan = 1
      safeColSpan = 1
    }

    occupancy[idx] = 1
    for (let rr = 0; rr < safeRowSpan; rr++) {
      for (let cc = 0; cc < safeColSpan; cc++) {
        if (rr === 0 && cc === 0) continue
        occupancy[(r - 1 + rr) * columnCount + (c - 1 + cc)] = 2
      }
    }
    anchors.set(idx, {
      ...cell,
      rowSpan: safeRowSpan > 1 ? safeRowSpan : undefined,
      columnSpan: safeColSpan > 1 ? safeColSpan : undefined,
    })
  }

  const rows: RenderReportRow[] = new Array(rowCount)
  for (let r = 1; r <= rowCount; r++) {
    const rowCells: RenderReportCell[] = []
    const rowOffset = (r - 1) * columnCount
    for (let c = 1; c <= columnCount; c++) {
      const idx = rowOffset + (c - 1)
      const state = occupancy[idx]
      if (state === 2) continue

      if (state === 1) {
        const cell = anchors.get(idx)!
        const style = cell.style >= 0 && cell.style < result.styles.length ? result.styles[cell.style] : undefined
        const text = formatReportCell(cell.value, style)
        rowCells.push({
          row: r,
          column: c,
          rowSpan: cell.rowSpan ?? 1,
          columnSpan: cell.columnSpan ?? 1,
          text,
          align: reportCellAlign(style?.dataType, style?.align),
          empty: cell.value === null && style?.dataType !== 'UNKNOWN',
          dataType: style?.dataType,
          borders: style?.borders,
          style,
        })
      } else {
        rowCells.push({
          row: r,
          column: c,
          rowSpan: 1,
          columnSpan: 1,
          text: '',
          align: 'left',
          empty: true,
        })
      }
    }
    rows[r - 1] = { row: r, cells: rowCells }
  }

  return rows
}

export function resultCellStyles(rows: RenderReportRow[]) {
  return cellStyles(rows.map((row) => row.cells), (cell) => cell.style)
}
