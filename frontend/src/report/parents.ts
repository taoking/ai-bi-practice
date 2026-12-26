// Default left and up parents, anchor chains, expansion blocks and "text cell appears once" detection for the
// report designer (架构 §3.7, CR-008 §3.4, openapi.yaml `ReportTemplate`). Both directions follow the same rules
// with rows and columns swapped, so they are written once for an axis, like the backend's `Parents`.
//
// Used ONLY for designer UI hints ("currently follows ...", warning that a text cell inside a block
// has no anchors and will only appear once). Templates always persist parents as authored
// (`AUTO` stays `AUTO`, never overwritten with the resolved `CELL`).
import type { ReportCell, ReportCellContent, ReportTemplate } from '../api/types'
import {
  cellLabel,
  columnLabel,
  declaredParent,
  isMerged,
  sortCellsByPosition,
  spanOf,
  type ParentAxis,
} from './gridModel'

export const PARENT_AXES: readonly ParentAxis[] = ['left', 'up']

/** The template rows (`left`) or columns (`up`) an expanding cell and everything below it take, inclusive. */
export interface ExpansionBlock {
  expander: ReportCell
  first: number
  last: number
}

export interface CellParentInfo {
  /** Effective parent cell (after applying `AUTO` rules), or `null` when none. */
  parent: ReportCell | null
  /** Whether `parent` came from `AUTO` (default), explicit `NONE`, or explicit `CELL`. */
  mode: 'AUTO' | 'NONE' | 'CELL'
  /**
   * How an `AUTO` parent was found: `nearest`, the nearest expanding cell before it on the same row (column);
   * `bound`, borrowed by a text cell from the nearest bound cell after it.
   */
  autoSource?: 'nearest' | 'bound' | 'none'
  /**
   * Why the cell may not have a parent along this axis at all (openapi.yaml `CROSS_PARENT`): it expands the other
   * way, or it is a `VALUE` below a `DETAIL`, which belongs to the rows of that.
   */
  noParentReason?: 'expands-across' | 'value-under-detail'
  /** Valid expanding anchors from outermost to innermost (includes self if expanding). */
  anchors: readonly ReportCell[]
  /**
   * The blocks a `TEXT` cell without anchors sits in: it renders only once along this axis, not for every copy.
   * Empty for all other cells.
   */
  appearsOnceIn: readonly ReportCell[]
}

export interface TemplateParentAnalysis {
  /** Per-cell analysis keyed by `cell.id`. */
  byCellId: ReadonlyMap<string, Readonly<Record<ParentAxis, CellParentInfo>>>
  /** All valid expansion blocks in template `(row, column)` order of their expanders. */
  blocks: Readonly<Record<ParentAxis, readonly ExpansionBlock[]>>
  /** IDs of `TEXT` cells that appear only once along one axis or both. */
  textOnceCellIds: ReadonlySet<string>
}

interface AxisRules {
  expand: 'DOWN' | 'RIGHT'
  /** First and last line the cell takes: rows for left parents, columns for up parents. */
  first: (cell: ReportCell) => number
  last: (cell: ReportCell) => number
  /** Position within a line. */
  across: (cell: ReportCell) => number
}

const rowOf = (cell: ReportCell) => cell.row
const columnOf = (cell: ReportCell) => cell.column

const RULES: Readonly<Record<ParentAxis, AxisRules>> = {
  left: { expand: 'DOWN', first: rowOf, last: (c) => c.row + spanOf(c, 'rowSpan') - 1, across: columnOf },
  up: { expand: 'RIGHT', first: columnOf, last: (c) => c.column + spanOf(c, 'columnSpan') - 1, across: rowOf },
}

function contentTypeOf(cell: ReportCell): string | undefined {
  const content = cell?.content as ReportCellContent | { type?: unknown } | null | undefined
  if (!content || typeof content !== 'object' || typeof content.type !== 'string') return undefined
  return content.type
}

/** Whether a cell can be a parent along the axis. A `DETAIL` only expands `DOWN`. */
export function expandsAlong(axis: ParentAxis, cell: ReportCell): boolean {
  if (cell.expand !== RULES[axis].expand) return false
  const type = contentTypeOf(cell)
  return type === 'GROUP' || (axis === 'left' && type === 'DETAIL')
}

const BOUND_TYPES: ReadonlySet<string | undefined> = new Set(['GROUP', 'DETAIL', 'VALUE', 'AGGREGATE', 'FORMULA'])

/** Whether there is a `DETAIL` among the left parents of the cell, direct or not. */
function isUnderDetail(cell: ReportCell, leftParents: ReadonlyMap<string, ReportCell | null>): boolean {
  const seen = new Set([cell.id])
  let cursor = leftParents.get(cell.id) ?? null
  while (cursor !== null && expandsAlong('left', cursor) && !seen.has(cursor.id)) {
    if (contentTypeOf(cursor) === 'DETAIL') return true
    seen.add(cursor.id)
    cursor = leftParents.get(cursor.id) ?? null
  }
  return false
}

type DirectParent = Pick<CellParentInfo, 'parent' | 'mode' | 'autoSource' | 'noParentReason'>

function resolveDirect(
  axis: ParentAxis,
  ordered: readonly ReportCell[],
  byId: ReadonlyMap<string, ReportCell>,
  noParentReason: (cell: ReportCell) => CellParentInfo['noParentReason'],
): Map<string, DirectParent> {
  const { first, across } = RULES[axis]
  // Cells of one row (column) in the order of their columns (rows), as `ordered` has them.
  const byLine = new Map<number, ReportCell[]>()
  for (const cell of ordered) {
    const line = byLine.get(first(cell))
    if (line) line.push(cell)
    else byLine.set(first(cell), [cell])
  }

  // Pass 1: explicit parents, and the nearest expanding cell before it.
  const direct = new Map<string, DirectParent>()
  for (const cell of ordered) {
    const declared = declaredParent(cell, axis)
    const reason = noParentReason(cell)
    const base = reason ? { noParentReason: reason } : {}
    if (declared?.mode === 'NONE') {
      direct.set(cell.id, { ...base, mode: 'NONE', parent: null })
    } else if (declared?.mode === 'CELL') {
      const parent = declared.cellId ? (byId.get(declared.cellId) ?? null) : null
      direct.set(cell.id, { ...base, mode: 'CELL', parent })
    } else {
      let nearest: ReportCell | null = null
      if (!reason) {
        for (const candidate of byLine.get(first(cell)) ?? []) {
          if (across(candidate) >= across(cell)) break
          if (expandsAlong(axis, candidate)) nearest = candidate
        }
      }
      direct.set(cell.id, { ...base, mode: 'AUTO', parent: nearest, autoSource: nearest ? 'nearest' : 'none' })
    }
  }

  // Pass 2: AUTO texts with nothing before them follow the nearest bound cell after them, unless the parent
  // of that one comes after the text.
  for (const cell of ordered) {
    const own = direct.get(cell.id)!
    if (contentTypeOf(cell) !== 'TEXT' || own.mode !== 'AUTO' || own.parent !== null) continue
    const bound = byLine
      .get(first(cell))
      ?.find((candidate) => across(candidate) > across(cell) && BOUND_TYPES.has(contentTypeOf(candidate)))
    const candidate = bound ? direct.get(bound.id)!.parent : null
    if (candidate && expandsAlong(axis, candidate) && across(candidate) <= across(cell)) {
      own.parent = candidate
      own.autoSource = 'bound'
    }
  }
  return direct
}

/** Outermost to innermost, with cycle & non-expander guards for unsaved drafts. */
function anchorsOf(
  axis: ParentAxis,
  cell: ReportCell,
  direct: ReadonlyMap<string, DirectParent>,
): readonly ReportCell[] {
  const chain: ReportCell[] = expandsAlong(axis, cell) ? [cell] : []
  const seen = new Set([cell.id])
  let cursor = direct.get(cell.id)?.parent ?? null
  while (cursor !== null && !seen.has(cursor.id) && expandsAlong(axis, cursor)) {
    seen.add(cursor.id)
    chain.push(cursor)
    cursor = direct.get(cursor.id)?.parent ?? null
  }
  return chain.reverse()
}

function analyzeAxis(
  axis: ParentAxis,
  ordered: readonly ReportCell[],
  direct: ReadonlyMap<string, DirectParent>,
): { infos: Map<string, CellParentInfo>; blocks: ExpansionBlock[] } {
  const { first, last } = RULES[axis]
  const anchorsById = new Map(ordered.map((cell) => [cell.id, anchorsOf(axis, cell, direct)]))

  const blockById = new Map<string, ExpansionBlock>()
  for (const cell of ordered) {
    for (const anchor of anchorsById.get(cell.id)!) {
      const block = blockById.get(anchor.id)
      if (block) {
        block.first = Math.min(block.first, first(cell))
        block.last = Math.max(block.last, last(cell))
      } else {
        blockById.set(anchor.id, { expander: anchor, first: first(cell), last: last(cell) })
      }
    }
  }
  const blocks = ordered.flatMap((cell) => blockById.get(cell.id) ?? [])

  const infos = new Map<string, CellParentInfo>()
  for (const cell of ordered) {
    const anchors = anchorsById.get(cell.id)!
    const appearsOnceIn =
      contentTypeOf(cell) === 'TEXT' && anchors.length === 0
        ? blocks
            .filter((b) => first(cell) <= b.last && last(cell) >= b.first)
            // A merged cell with the whole block in it is around the block, not in it.
            .filter((b) => !(isMerged(cell) && first(cell) <= b.first && last(cell) >= b.last))
            .map((b) => b.expander)
        : []
    infos.set(cell.id, { ...direct.get(cell.id)!, anchors, appearsOnceIn })
  }
  return { infos, blocks }
}

/**
 * Resolves default and explicit parents, anchor chains, expansion blocks and "text cell appears once" hints for all
 * cells in `template`.
 *
 * Safe on incomplete or invalid drafts (e.g. dangling `cellId`, parent cycles, non-expanding
 * explicit parents): never throws or loops infinitely.
 */
export function analyzeTemplateParents(template: ReportTemplate): TemplateParentAnalysis {
  const rawCells = Array.isArray(template?.cells)
    ? template.cells.filter((c): c is ReportCell => Boolean(c && typeof c === 'object' && typeof c.id === 'string'))
    : []
  const ordered = sortCellsByPosition(rawCells)
  const byId = new Map(ordered.map((cell) => [cell.id, cell]))

  const directLeft = resolveDirect('left', ordered, byId, (cell) =>
    cell.expand === 'RIGHT' ? 'expands-across' : undefined,
  )
  const leftParents = new Map([...directLeft].map(([id, info]) => [id, info.parent]))
  const directUp = resolveDirect('up', ordered, byId, (cell) => {
    if (cell.expand === 'DOWN') return 'expands-across'
    return contentTypeOf(cell) === 'VALUE' && isUnderDetail(cell, leftParents) ? 'value-under-detail' : undefined
  })

  const left = analyzeAxis('left', ordered, directLeft)
  const up = analyzeAxis('up', ordered, directUp)

  const byCellId = new Map<string, Record<ParentAxis, CellParentInfo>>()
  const textOnceCellIds = new Set<string>()
  for (const cell of ordered) {
    const info = { left: left.infos.get(cell.id)!, up: up.infos.get(cell.id)! }
    byCellId.set(cell.id, info)
    if (info.left.appearsOnceIn.length > 0 || info.up.appearsOnceIn.length > 0) textOnceCellIds.add(cell.id)
  }
  return { byCellId, blocks: { left: left.blocks, up: up.blocks }, textOnceCellIds }
}

/** `{ [coord]: parentCoord | null }` as in `expect.leftParents` / `expect.upParents` of the samples. */
export function resolveParentLabels(template: ReportTemplate, axis: ParentAxis): Record<string, string | null> {
  const labels: Record<string, string | null> = {}
  const { byCellId } = analyzeTemplateParents(template)
  for (const cell of sortCellsByPosition(template.cells)) {
    const parent = byCellId.get(cell.id)![axis].parent
    labels[cellLabel(cell.row, cell.column)] = parent ? cellLabel(parent.row, parent.column) : null
  }
  return labels
}

/** `第 3～5 行`, `C～D 列`. */
export function blockLinesText(axis: ParentAxis, block: Pick<ExpansionBlock, 'first' | 'last'>): string {
  const name = (line: number) => (axis === 'left' ? String(line) : columnLabel(line))
  const lines = block.first === block.last ? name(block.first) : `${name(block.first)}～${name(block.last)}`
  return axis === 'left' ? `第 ${lines} 行` : `${lines} 列`
}
