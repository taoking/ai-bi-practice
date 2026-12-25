// Default left-parent resolution, anchor chains, expansion blocks and "text cell appears once"
// detection for the report designer (架构 §3.7, CR-008 §3.4, openapi.yaml `ReportTemplate`).
//
// Used ONLY for designer UI hints ("currently follows ...", warning that a text cell inside a block
// has no anchors and will only appear once). Templates always persist `leftParent` as authored
// (e.g. `{ mode: 'AUTO' }` stays `AUTO`, never overwritten with resolved `CELL`).
import type { ReportCell, ReportCellContent, ReportTemplate } from '../api/types'
import { cellLabel, sortCellsByPosition } from './gridModel'

export interface ExpansionBlock {
  expander: ReportCell
  startRow: number
  endRow: number
}

export interface CellParentInfo {
  cell: ReportCell
  /** Effective left parent cell (after applying `AUTO` rules), or `null` when none. */
  leftParent: ReportCell | null
  /** Whether `leftParent` came from `AUTO` (default), explicit `NONE`, or explicit `CELL`. */
  mode: 'AUTO' | 'NONE' | 'CELL'
  /**
   * For `TEXT` cells under `AUTO`: how the default left parent was chosen:
   * - `'left'`: nearest downward expander to the left on the same row
   * - `'right-bound'`: borrowed from the nearest bound cell to the right on the same row
   * - `'none'`: no default parent found
   */
  autoSource?: 'left' | 'right-bound' | 'none'
  /** Valid downward-expanding anchors from outermost to innermost (includes self if expanding). */
  anchors: readonly ReportCell[]
  /**
   * True when this is a `TEXT` cell with no anchors whose row falls inside at least one expansion
   * block. Per openapi.yaml `ReportTemplate` & CR-008 §3.4, such a cell renders only once.
   */
  textAppearsOnce: boolean
  /** The expansion block(s) containing this cell's row when `textAppearsOnce` is true. */
  enclosingBlockExpanders: readonly ReportCell[]
}

export interface TemplateParentAnalysis {
  /** Direct resolved left parent cell by `cell.id` (`null` when none). */
  leftParents: ReadonlyMap<string, ReportCell | null>
  /** Direct resolved left parent coordinate labels keyed by cell coordinate (e.g. `{ B3: 'A3', A1: null }`). */
  leftParentLabelsByCoord: Readonly<Record<string, string | null>>
  /** Per-cell analysis keyed by `cell.id`. */
  byCellId: ReadonlyMap<string, CellParentInfo>
  /** All valid downward expansion blocks in template `(row, column)` order. */
  blocks: readonly ExpansionBlock[]
  /** IDs of `TEXT` cells that sit inside a block without any anchors (appear only once). */
  textOnceCellIds: ReadonlySet<string>
}

function contentTypeOf(cell: ReportCell): string | undefined {
  const content = cell?.content as ReportCellContent | { type?: unknown } | null | undefined
  if (!content || typeof content !== 'object' || typeof content.type !== 'string') return undefined
  return content.type
}

/** Whether a cell's content type supports expansion in this version (`GROUP` or `DETAIL`). */
export function canCellExpand(cell: ReportCell): boolean {
  const type = contentTypeOf(cell)
  return type === 'GROUP' || type === 'DETAIL'
}

/** Whether a cell is a valid downward expander (`expand === 'DOWN'` and `GROUP` / `DETAIL`). */
export function isValidDownExpander(cell: ReportCell): boolean {
  return cell.expand === 'DOWN' && canCellExpand(cell)
}

/** Whether a cell is a bound (or future formula) cell that a `TEXT` cell to its left may follow. */
export function isBoundOrFormulaCell(cell: ReportCell): boolean {
  const type = contentTypeOf(cell)
  return (
    type === 'GROUP' ||
    type === 'DETAIL' ||
    type === 'VALUE' ||
    type === 'AGGREGATE' ||
    type === 'FORMULA'
  )
}

function nearestLeftDownExpander(target: ReportCell, rowCells: readonly ReportCell[]): ReportCell | null {
  let nearest: ReportCell | null = null
  for (const candidate of rowCells) {
    if (candidate.column >= target.column) break
    if (isValidDownExpander(candidate)) {
      nearest = candidate
    }
  }
  return nearest
}

function nearestRightBound(target: ReportCell, rowCells: readonly ReportCell[]): ReportCell | null {
  for (const candidate of rowCells) {
    if (candidate.column > target.column && isBoundOrFormulaCell(candidate)) {
      return candidate
    }
  }
  return null
}

/**
 * Resolves default and explicit left parents, anchor chains, expansion blocks and "text cell
 * appears once" hints for all cells in `template`.
 *
 * Safe on incomplete or invalid drafts (e.g. dangling `cellId`, parent cycles, non-expanding
 * explicit parents): never throws or loops infinitely.
 */
export function analyzeTemplateParents(template: ReportTemplate): TemplateParentAnalysis {
  const rawCells = Array.isArray(template?.cells)
    ? template.cells.filter((c): c is ReportCell => Boolean(c && typeof c === 'object' && typeof c.id === 'string'))
    : []
  const ordered = sortCellsByPosition(rawCells)

  const byId = new Map<string, ReportCell>()
  const byRow = new Map<number, ReportCell[]>()
  for (const cell of ordered) {
    byId.set(cell.id, cell)
    const rowList = byRow.get(cell.row)
    if (rowList) rowList.push(cell)
    else byRow.set(cell.row, [cell])
  }

  // Pass 1: explicit NONE / CELL parents and AUTO nearest-left downward expander.
  const direct = new Map<string, ReportCell | null>()
  const modeById = new Map<string, 'AUTO' | 'NONE' | 'CELL'>()
  const autoSourceById = new Map<string, 'left' | 'right-bound' | 'none'>()

  for (const cell of ordered) {
    const parent = cell.leftParent
    if (parent?.mode === 'NONE') {
      modeById.set(cell.id, 'NONE')
      direct.set(cell.id, null)
    } else if (parent?.mode === 'CELL') {
      modeById.set(cell.id, 'CELL')
      direct.set(cell.id, parent.cellId ? (byId.get(parent.cellId) ?? null) : null)
    } else {
      modeById.set(cell.id, 'AUTO')
      const found = nearestLeftDownExpander(cell, byRow.get(cell.row) ?? [])
      direct.set(cell.id, found)
      autoSourceById.set(cell.id, found ? 'left' : 'none')
    }
  }

  // Pass 2: AUTO TEXT cells with no parent to their left borrow the resolved left parent of the
  // nearest bound/formula cell to their right on the same row, provided that parent is a valid
  // downward expander not to the right of the text cell (`candidate.column <= cell.column`).
  for (const cell of ordered) {
    if (contentTypeOf(cell) !== 'TEXT') continue
    if (modeById.get(cell.id) !== 'AUTO') continue
    if (direct.get(cell.id) !== null) continue

    const rightBound = nearestRightBound(cell, byRow.get(cell.row) ?? [])
    if (!rightBound) continue
    const candidate = direct.get(rightBound.id) ?? null
    if (candidate !== null && isValidDownExpander(candidate) && candidate.column <= cell.column) {
      direct.set(cell.id, candidate)
      autoSourceById.set(cell.id, 'right-bound')
    }
  }

  // Build anchor chains (outermost to innermost) with cycle & non-expander guards for unsaved drafts.
  const anchorsById = new Map<string, ReportCell[]>()
  for (const cell of ordered) {
    const chain: ReportCell[] = []
    const seen = new Set<string>([cell.id])
    if (isValidDownExpander(cell)) {
      chain.push(cell)
    }
    let cursor = direct.get(cell.id) ?? null
    while (cursor !== null) {
      if (seen.has(cursor.id)) break
      seen.add(cursor.id)
      if (!isValidDownExpander(cursor)) break
      chain.push(cursor)
      cursor = direct.get(cursor.id) ?? null
    }
    chain.reverse()
    anchorsById.set(cell.id, chain)
  }

  // Compute each valid downward expander's block row span `[startRow, endRow]`.
  const spans = new Map<string, { startRow: number; endRow: number }>()
  for (const cell of ordered) {
    for (const anchor of anchorsById.get(cell.id) ?? []) {
      const span = spans.get(anchor.id)
      if (!span) {
        spans.set(anchor.id, { startRow: cell.row, endRow: cell.row })
      } else {
        if (cell.row < span.startRow) span.startRow = cell.row
        if (cell.row > span.endRow) span.endRow = cell.row
      }
    }
  }

  const blocks: ExpansionBlock[] = []
  for (const cell of ordered) {
    if (!isValidDownExpander(cell)) continue
    const span = spans.get(cell.id)
    if (span) {
      blocks.push({ expander: cell, startRow: span.startRow, endRow: span.endRow })
    }
  }

  // Assemble per-cell analysis and detect text cells that appear only once.
  const byCellId = new Map<string, CellParentInfo>()
  const leftParentLabelsByCoord: Record<string, string | null> = {}
  const textOnceCellIds = new Set<string>()

  for (const cell of ordered) {
    const leftParent = direct.get(cell.id) ?? null
    const anchors = anchorsById.get(cell.id) ?? []
    const mode = modeById.get(cell.id) ?? 'AUTO'
    const autoSource = autoSourceById.get(cell.id)

    const enclosingBlockExpanders =
      contentTypeOf(cell) === 'TEXT' && anchors.length === 0
        ? blocks
            .filter((b) => cell.row >= b.startRow && cell.row <= b.endRow)
            .map((b) => b.expander)
        : []
    const textAppearsOnce = enclosingBlockExpanders.length > 0
    if (textAppearsOnce) {
      textOnceCellIds.add(cell.id)
    }

    byCellId.set(cell.id, {
      cell,
      leftParent,
      mode,
      ...(mode === 'AUTO' ? { autoSource } : {}),
      anchors,
      textAppearsOnce,
      enclosingBlockExpanders,
    })

    leftParentLabelsByCoord[cellLabel(cell.row, cell.column)] = leftParent
      ? cellLabel(leftParent.row, leftParent.column)
      : null
  }

  return {
    leftParents: direct,
    leftParentLabelsByCoord,
    byCellId,
    blocks,
    textOnceCellIds,
  }
}

/** Convenience wrapper returning `{ [coord]: parentCoord | null }` matching sample `expect.leftParents`. */
export function resolveLeftParentLabels(template: ReportTemplate): Record<string, string | null> {
  return { ...analyzeTemplateParents(template).leftParentLabelsByCoord }
}
