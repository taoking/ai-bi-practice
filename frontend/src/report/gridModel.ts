// Pure state model and operations for the report designer grid (架构 §3.7, openapi.yaml `ReportTemplate`).
// - Designer state is a `ReportTemplate` plus the selected coordinate.
// - Cell-to-cell references always use stable `cell.id` (`ReportItemId`); spreadsheet coordinates
//   like `C4` are computed on the fly from `row` and `column`, never persisted.
// - Inserting/deleting rows or columns updates `rowCount` / `columnCount` and shifts `row` / `column`
//   on surviving cells, in `columnWidths` and in `page.headerRows` while keeping parent `cellId`s intact; a merged cell the
//   line goes through grows or shrinks. When a removed cell (via row/column deletion or clearing a cell)
//   was referenced as another cell's `CELL` `leftParent` / `upParent`, that reference falls back to
//   `AUTO` and is reported back for user notification.
import type {
  Aggregation,
  ReportCell,
  ReportCellContent,
  ReportColumnWidth,
  ReportFormulaContent,
  ReportNumberFormat,
  ReportPageSettings,
  ReportParent,
  ReportTemplate,
  ReportTextContent,
} from '../api/types'
import { charCount } from '../views/datasources/validation'
import { SUPPORTED_TEMPLATE_VERSION } from './compatibility'
import { formulaReferences, replaceReferences, stripFormula } from './formula/parser'
import { DEFAULT_PAGE, MARGIN_SIDES, MAX_HEADER_ROWS } from './pageLimits'
import { DEFAULT_DECIMAL_PLACES, DEFAULT_PERCENT_PLACES } from './styleLimits'
import { formatTextParts, textPartsOf } from './textParts'

export const MIN_ROWS = 1
export const MAX_ROWS = 200
export const MIN_COLUMNS = 1
export const MAX_COLUMNS = 50
export const MAX_CELLS = 2000
export const MAX_TEXT_LENGTH = 1000
export const DEFAULT_NEW_ROWS = 8
export const DEFAULT_NEW_COLUMNS = 6

export const REPORT_ITEM_ID_PATTERN = /^[A-Za-z0-9_-]{1,64}$/

export interface CellCoord {
  /** 1-based template row index. */
  row: number
  /** 1-based template column index. */
  column: number
}

/** `left`: `leftParent`, cells expanding `DOWN`, rows. `up`: `upParent`, cells expanding `RIGHT`, columns. */
export type ParentAxis = 'left' | 'up'

export const PARENT_LABELS: Readonly<Record<ParentAxis, string>> = { left: '左父格', up: '上父格' }

/** The axis a cell expanding this way is a parent along. */
export function axisOfExpand(expand: ReportCell['expand']): ParentAxis | undefined {
  if (expand === 'DOWN') return 'left'
  return expand === 'RIGHT' ? 'up' : undefined
}

/** `undefined` is `AUTO`. */
export function declaredParent(cell: ReportCell, axis: ParentAxis): ReportParent | undefined {
  return axis === 'left' ? cell.leftParent : cell.upParent
}

export interface ParentResetNotice {
  /** Surviving cell whose explicit `CELL` parent was reset to `AUTO`. */
  cellId: string
  /** Which of its parents. */
  axis: ParentAxis
  /** The parent is still there, but does not expand that way any more, or the cell cannot follow it. */
  parentKept?: true
  /** Display coordinate of the surviving cell AFTER the mutation (e.g. `D3`). */
  cellLabel: string
  /** ID of the removed parent cell. */
  removedParentId: string
  /** Display coordinate of the removed parent cell BEFORE the mutation (e.g. `A3`). */
  removedParentLabel: string
}

export interface GridMutationResult {
  template: ReportTemplate
  /** Updated selection coordinate clamped within grid bounds. */
  selection: CellCoord
  /** Surviving cells whose `leftParent` or `upParent` fell back to `AUTO` because their parent cell was deleted. */
  resetParents: ParentResetNotice[]
  /**
   * What happened to `page.headerRows`, to be said: `reset`, all of its rows were deleted and it fell back to `AUTO`;
   * `too-many`, a row inserted between them made them more than can be repeated.
   */
  headerRowsChange?: 'reset' | 'too-many'
  /** Present when the operation could not be applied (e.g. grid size or cell count limit). */
  blockedReason?: string
}

/** Converts a 1-based column index to Excel-style column letters (`1 -> A`, `26 -> Z`, `27 -> AA`). */
export function columnLabel(column: number): string {
  if (!Number.isInteger(column) || column < 1) return ''
  let n = column
  let out = ''
  while (n > 0) {
    const rem = (n - 1) % 26
    out = String.fromCharCode(65 + rem) + out
    n = Math.floor((n - 1) / 26)
  }
  return out
}

/** Formats a 1-based `(row, column)` coordinate as spreadsheet notation (e.g. `(4, 3) -> C4`). */
export function cellLabel(row: number, column: number): string {
  return `${columnLabel(column)}${row}`
}

function clamp(value: number, min: number, max: number): number {
  return Math.max(min, Math.min(max, Math.floor(value)))
}

/** Creates a blank v1 template for `/reports/new`. */
export function createEmptyTemplate(
  rowCount = DEFAULT_NEW_ROWS,
  columnCount = DEFAULT_NEW_COLUMNS,
): ReportTemplate {
  return {
    templateVersion: SUPPORTED_TEMPLATE_VERSION,
    rowCount: clamp(rowCount, MIN_ROWS, MAX_ROWS),
    columnCount: clamp(columnCount, MIN_COLUMNS, MAX_COLUMNS),
    sources: [],
    cells: [],
  }
}

/** Deep-clones a JSON-serializable `ReportTemplate` (safe even if wrapped in a Vue Proxy). */
export function cloneTemplate(template: ReportTemplate): ReportTemplate {
  return JSON.parse(JSON.stringify(template)) as ReportTemplate
}

/** Returns cells sorted by `(row, column)` ascending as expected by `openapi.yaml`. */
export function sortCellsByPosition(cells: readonly ReportCell[]): ReportCell[] {
  return [...cells].sort((a, b) => (a.row !== b.row ? a.row - b.row : a.column - b.column))
}

/**
 * Produces a canonical template copy ready for saving: cells sorted by row then column, widths by column,
 * and nothing after Sprint 1 that says no more than leaving it out (openapi.yaml `ReportTemplate`): empty
 * `parameters`, `links`, `parts`, `columnWidths`, `page` and `style`, `upParent` and header rows AUTO, spans of 1, number format AUTO.
 * Empty `conditions` and `values` of a condition are left out as well.
 * `links` are in the order of their `cellId`, as the backend stores them.
 */
export function canonicalizeTemplate(template: ReportTemplate): ReportTemplate {
  const cloned = cloneTemplate(template)
  if (cloned.parameters?.length === 0) delete cloned.parameters
  if (cloned.columnWidths) setColumnWidths(cloned, cloned.columnWidths)
  if (cloned.page) setPage(cloned, cloned.page)
  for (const source of cloned.sources) {
    if (source.links?.length === 0) delete source.links
    source.links?.sort((a, b) => (a.cellId < b.cellId ? -1 : a.cellId > b.cellId ? 1 : 0))
  }
  cloned.cells = sortCellsByPosition(cloned.cells)
  for (const cell of cloned.cells) {
    if (cell.content?.type === 'TEXT' && cell.content.parts?.length === 0) delete cell.content.parts
    if (cell.upParent?.mode === 'AUTO') delete cell.upParent
    if (cell.rowSpan === 1) delete cell.rowSpan
    if (cell.columnSpan === 1) delete cell.columnSpan
    if (cell.style?.numberFormat?.type === 'AUTO') delete cell.style.numberFormat
    if (cell.style && Object.keys(cell.style).length === 0) delete cell.style
    if (cell.conditions?.length === 0) delete cell.conditions
    for (const condition of cell.conditions ?? []) if (condition.values?.length === 0) delete condition.values
  }
  return cloned
}

/** Sorts them in; an empty list is left out. */
function setColumnWidths(template: ReportTemplate, widths: readonly ReportColumnWidth[]): void {
  if (widths.length === 0) delete template.columnWidths
  else template.columnWidths = [...widths].sort((a, b) => a.column - b.column)
}

/** Without header rows AUTO; nothing at all is left out. */
export function setPage(template: ReportTemplate, page: ReportPageSettings): void {
  const next = { ...page }
  if (next.headerRows?.mode === 'AUTO') delete next.headerRows
  if (Object.keys(next).length === 0) delete template.page
  else template.page = next
}

/** The page settings without what they would be anyway. See `compactNumberFormat` for when. */
export function compactPage(page: ReportPageSettings): ReportPageSettings {
  const next = { ...page }
  const { margins } = next
  if (next.paper === DEFAULT_PAGE.paper) delete next.paper
  if (next.orientation === DEFAULT_PAGE.orientation) delete next.orientation
  if (margins && MARGIN_SIDES.every((side) => margins[side] === DEFAULT_PAGE.margins[side])) delete next.margins
  return next
}

/**
 * The number format without what it would be anyway, `undefined` for AUTO. Templates are saved as they were
 * loaded; this is for formats set here, and for telling whether something changed.
 */
export function compactNumberFormat(format: ReportNumberFormat): ReportNumberFormat | undefined {
  const { type, decimals, grouping } = format
  if (type === 'AUTO') return undefined
  const compact: ReportNumberFormat = { type }
  if (type !== 'INTEGER' && decimals !== undefined) {
    const places = type === 'DECIMAL' ? DEFAULT_DECIMAL_PLACES : DEFAULT_PERCENT_PLACES
    if (decimals !== places) compact.decimals = decimals
  }
  if (type !== 'PERCENT' && grouping === false) compact.grouping = false
  return compact
}

/** Same content, same string: object keys do not come in the order they were set. */
function sortKeys(_key: string, value: unknown): unknown {
  if (typeof value !== 'object' || value === null || Array.isArray(value)) return value
  return Object.fromEntries(Object.entries(value).sort(([a], [b]) => (a < b ? -1 : 1)))
}

/** Builds a stable comparison string for dirty-state checks. */
export function snapshotReportDraft(name: string, description: string, template: ReportTemplate): string {
  const canonical = canonicalizeTemplate(template)
  if (canonical.page) setPage(canonical, compactPage(canonical.page))
  for (const cell of canonical.cells) {
    if (cell.style?.numberFormat) cell.style.numberFormat = compactNumberFormat(cell.style.numberFormat)
  }
  return JSON.stringify({ name: name.trim(), description: description.trim(), template: canonical }, sortKeys)
}

// ---- Merged cells: spans ----

type SpanKey = 'rowSpan' | 'columnSpan'

/** How many template rows (columns) a cell takes. Tolerates what a template shown read-only may have there. */
export function spanOf(cell: ReportCell, key: SpanKey): number {
  const span = cell[key]
  return Number.isInteger(span) && span! > 1 ? span! : 1
}

export function isMerged(cell: ReportCell): boolean {
  return spanOf(cell, 'rowSpan') > 1 || spanOf(cell, 'columnSpan') > 1
}

/** With spans of 1 left out. */
export function withSpans(cell: ReportCell, rowSpan: number, columnSpan: number): ReportCell {
  const next = { ...cell, rowSpan, columnSpan }
  if (rowSpan <= 1) delete (next as ReportCell).rowSpan
  if (columnSpan <= 1) delete (next as ReportCell).columnSpan
  return next
}

/** For a new empty line `at`: what is there or after it moves on, a merged cell around it grows. */
function insertLine(cell: ReportCell, key: 'row' | 'column', at: number): ReportCell {
  if (cell[key] >= at) return { ...cell, [key]: cell[key] + 1 }
  const spanKey = key === 'row' ? 'rowSpan' : 'columnSpan'
  const span = spanOf(cell, spanKey)
  return cell[key] + span > at ? { ...cell, [spanKey]: span + 1 } : cell
}

/** Without the line `at`: `null` when the cell was only there; a merged cell shrinks and keeps its content. */
function removeLine(cell: ReportCell, key: 'row' | 'column', at: number): ReportCell | null {
  if (cell[key] > at) return { ...cell, [key]: cell[key] - 1 }
  const rows = spanOf(cell, 'rowSpan')
  const columns = spanOf(cell, 'columnSpan')
  const span = key === 'row' ? rows : columns
  if (cell[key] + span <= at) return cell
  if (span === 1) return null
  return key === 'row' ? withSpans(cell, rows - 1, columns) : withSpans(cell, rows, columns - 1)
}

/**
 * The header rows of the page settings move and grow with a new empty row `at`, like a merged cell. Never cut off
 * when they get too many: which ones to leave out is for the user to say.
 */
function insertHeaderRow(template: ReportTemplate, at: number): Pick<GridMutationResult, 'headerRowsChange'> {
  const rows = template.page?.headerRows
  if (rows?.from === undefined || rows.to === undefined) return {}
  const before = rows.to - rows.from + 1
  if (rows.from >= at) rows.from += 1
  if (rows.to >= at) rows.to += 1
  const after = rows.to - rows.from + 1
  return before <= MAX_HEADER_ROWS && after > MAX_HEADER_ROWS ? { headerRowsChange: 'too-many' } : {}
}

/** Without the row `at`. When there are none left, they are found automatically again. */
function removeHeaderRow(template: ReportTemplate, at: number): Pick<GridMutationResult, 'headerRowsChange'> {
  const { page } = template
  const rows = page?.headerRows
  if (rows?.from === undefined || rows.to === undefined) return {}
  if (rows.from === at && rows.to === at) {
    setPage(template, { ...page, headerRows: { mode: 'AUTO' } })
    return { headerRowsChange: 'reset' }
  }
  if (rows.from > at) rows.from -= 1
  if (rows.to >= at) rows.to -= 1
  return {}
}

export function findCellAt(template: ReportTemplate, row: number, column: number): ReportCell | undefined {
  if (!Array.isArray(template?.cells)) return undefined
  return template.cells.find((c) => c && typeof c === 'object' && c.row === row && c.column === column)
}

export function findCellById(template: ReportTemplate, id: string): ReportCell | undefined {
  if (!Array.isArray(template?.cells)) return undefined
  return template.cells.find((c) => c && typeof c === 'object' && c.id === id)
}

/** The stored text of a formula cell; `undefined` for all others. */
export function formulaOf(cell: ReportCell | undefined): string | undefined {
  const content = cell?.content as Partial<ReportFormulaContent> | null | undefined
  return content?.type === 'FORMULA' && typeof content.expression === 'string' ? content.expression : undefined
}

/**
 * Generates a unique `ReportItemId` matching `^[A-Za-z0-9_-]{1,64}$` for a new cell. Not one that a formula still
 * refers to after its cell was removed, or the formula would silently use the new cell instead.
 */
export function generateCellId(template: ReportTemplate): string {
  return cellIdAllocator(template)()
}

/** Allocate a batch without scanning all formula references once per new cell. */
export function cellIdAllocator(template: ReportTemplate): () => string {
  const existingIds = new Set(template.cells.map((c) => c.id))
  for (const cell of template.cells) {
    for (const { cellId } of formulaReferences(formulaOf(cell) ?? '')) existingIds.add(cellId)
  }
  let seq = 1
  return () => {
    while (existingIds.has(`c-${seq}`)) seq++
    return `c-${seq++}`
  }
}

/** Validates text cell input against openapi.yaml `ReportTextContent.text` rules. */
export function validateTextCellValue(text: string): string | null {
  if (text.includes('\0')) return '文字内容不能包含空字符（NUL）'
  if (charCount(text) > MAX_TEXT_LENGTH) return `文字内容不超过 ${MAX_TEXT_LENGTH} 个字符`
  return null
}

/** Shown when plain text editing is tried on a cell with `parts`: it would throw the parameters away. */
export const TEXT_HAS_PARAMETERS_MESSAGE = '该文字格插入了参数，请在右侧「当前单元格」面板中编辑'

function withAutoParent(cell: ReportCell, axis: ParentAxis): ReportCell {
  if (axis === 'left') return { ...cell, leftParent: { mode: 'AUTO' } }
  const next = { ...cell }
  delete next.upParent
  return next
}

/**
 * Sets explicit parents that are gone back to `AUTO`.
 * @param axes along which `parents` are none any more; both when the cells are removed
 */
export function resetDanglingParents(
  survivingCells: ReportCell[],
  parents: ReadonlyMap<string, { label: string }>,
  axes: readonly ParentAxis[] = ['left', 'up'],
): { cells: ReportCell[]; resetParents: ParentResetNotice[] } {
  if (parents.size === 0) {
    return { cells: survivingCells, resetParents: [] }
  }
  const kept = new Set(survivingCells.map((c) => c.id))
  const resetParents: ParentResetNotice[] = []
  const nextCells = survivingCells.map((cell) => {
    let next = cell
    for (const axis of axes) {
      const parent = declaredParent(cell, axis)
      const parentId = parent?.mode === 'CELL' ? parent.cellId : undefined
      const removed = parentId === undefined ? undefined : parents.get(parentId)
      if (parentId === undefined || !removed) continue
      resetParents.push({
        cellId: cell.id,
        cellLabel: cellLabel(cell.row, cell.column),
        axis,
        removedParentId: parentId,
        removedParentLabel: removed.label,
        ...(kept.has(parentId) ? { parentKept: true } : {}),
      })
      next = withAutoParent(next, axis)
    }
    return next
  })
  return { cells: nextCells, resetParents }
}

/**
 * Puts `next` in the place of the cell with the same ID. When it does not expand the way it did, explicit
 * references to it go back to `AUTO`; so does its own parent along the other axis when it expands now, which
 * it may not have (openapi.yaml `CROSS_PARENT`).
 */
export function replaceCell(template: ReportTemplate, next: ReportCell): GridMutationResult {
  const selection = { row: next.row, column: next.column }
  const before = findCellById(template, next.id)
  if (!before) return { template, selection, resetParents: [] }
  const cloned = cloneTemplate(template)
  const own: ParentResetNotice[] = []
  let replacement = next
  const axis = axisOfExpand(next.expand)
  if (axis) {
    const cross = axis === 'left' ? 'up' : 'left'
    const parent = declaredParent(next, cross)
    if (parent?.mode === 'CELL' && parent.cellId !== undefined) {
      const target = findCellById(template, parent.cellId)
      own.push({
        cellId: next.id,
        cellLabel: cellLabel(next.row, next.column),
        axis: cross,
        removedParentId: parent.cellId,
        removedParentLabel: target ? cellLabel(target.row, target.column) : parent.cellId,
        parentKept: true,
      })
      replacement = withAutoParent(next, cross)
    }
  }
  const formerAxis = axisOfExpand(before.expand)
  const { cells, resetParents } = resetDanglingParents(
    cloned.cells.map((c) => (c.id === next.id ? replacement : c)),
    new Map([[before.id, { label: cellLabel(before.row, before.column) }]]),
    formerAxis && formerAxis !== axis ? [formerAxis] : [],
  )
  cloned.cells = sortCellsByPosition(cells)
  return { template: cloned, selection, resetParents: [...own, ...resetParents] }
}

/** The cell with a text instead of what it had: no expansion and no number format, which a text does not use. */
export function toTextCell(cell: ReportCell, content: ReportTextContent): ReportCell {
  const next: ReportCell = { ...cell, content }
  delete next.expand
  if (cell.content?.type !== 'TEXT' && cell.style) {
    next.style = { ...cell.style }
    delete next.style.numberFormat
    if (!Object.keys(next.style).length) delete next.style
  }
  return next
}

/**
 * Sets or clears a `TEXT` cell at `coord`:
 * - Empty text on an empty coordinate: no-op.
 * - Empty text on an existing cell: `clearCell`; one with conditional formats stays, with an empty text (#671).
 * - A `TEXT` cell with `parts`: refused, plain text would drop them.
 * - Non-empty text on an existing `TEXT` cell: updates `text`, everything else stays.
 * - Non-empty text on an empty coordinate: allocates a new stable `cell.id` and creates a `TEXT` cell.
 * - Non-empty text on a non-TEXT cell: replaces content with `TEXT`, removes `expand`, and if other
 *   cells referenced it as a `CELL` parent (no longer expandable), resets them to `AUTO`.
 */
export function setTextCell(
  template: ReportTemplate,
  coord: CellCoord,
  text: string,
): GridMutationResult {
  const validationError = validateTextCellValue(text)
  if (validationError) {
    return { template, selection: coord, resetParents: [], blockedReason: validationError }
  }

  const existing = findCellAt(template, coord.row, coord.column)
  if (existing && textPartsOf(existing.content).length > 0) {
    return { template, selection: coord, resetParents: [], blockedReason: TEXT_HAS_PARAMETERS_MESSAGE }
  }
  if (text === '') {
    if (!existing) {
      return { template, selection: coord, resetParents: [] }
    }
    if (!existing.conditions?.length) return clearCell(template, coord)
  }

  const next = cloneTemplate(template)
  if (!existing) {
    if (next.cells.length >= MAX_CELLS) {
      return {
        template,
        selection: coord,
        resetParents: [],
        blockedReason: `非空格子数已达上限（最多 ${MAX_CELLS} 个）`,
      }
    }
    const newCell: ReportCell = {
      id: generateCellId(next),
      row: coord.row,
      column: coord.column,
      content: { type: 'TEXT', text },
    }
    next.cells = sortCellsByPosition([...next.cells, newCell])
    return { template: next, selection: coord, resetParents: [] }
  }

  return { ...replaceCell(template, toTextCell(existing, { type: 'TEXT', text })), selection: coord }
}

/**
 * Clears the cells with these IDs. Explicit parents of other cells that point to them are reset to `AUTO` and
 * returned in `resetParents`. A merged cell stays, with an empty text: emptying it to put something else there
 * must not undo the merge.
 */
export function clearCellsById(
  template: ReportTemplate,
  ids: ReadonlySet<string>,
): Pick<GridMutationResult, 'template' | 'resetParents'> {
  const next = cloneTemplate(template)
  const cleared = new Map<string, { label: string }>()
  const surviving: ReportCell[] = []
  for (const cell of next.cells) {
    if (!ids.has(cell.id)) {
      surviving.push(cell)
      continue
    }
    cleared.set(cell.id, { label: cellLabel(cell.row, cell.column) })
    if (isMerged(cell)) surviving.push(toTextCell(cell, { type: 'TEXT', text: '' }))
  }
  const { cells, resetParents } = resetDanglingParents(surviving, cleared)
  next.cells = sortCellsByPosition(cells)
  return { template: next, resetParents }
}

/** Clears the cell at `coord` (if any), see `clearCellsById`. */
export function clearCell(template: ReportTemplate, coord: CellCoord): GridMutationResult {
  const existing = findCellAt(template, coord.row, coord.column)
  if (!existing) return { template, selection: coord, resetParents: [] }
  return { ...clearCellsById(template, new Set([existing.id])), selection: coord }
}

/** Inserts an empty row above `row` (1-based). All cells at `r >= row` shift down by 1. */
export function insertRowAbove(
  template: ReportTemplate,
  row: number,
  selection: CellCoord = { row, column: 1 },
): GridMutationResult {
  if (template.rowCount >= MAX_ROWS) {
    return {
      template,
      selection,
      resetParents: [],
      blockedReason: `模板行数已达上限（最多 ${MAX_ROWS} 行）`,
    }
  }
  const target = clamp(row, MIN_ROWS, template.rowCount)
  const next = cloneTemplate(template)
  next.rowCount += 1
  next.cells = sortCellsByPosition(
    next.cells.map((c) => insertLine(c, 'row', target)),
  )
  const headerRows = insertHeaderRow(next, target)
  return {
    template: next,
    selection: { row: target, column: clamp(selection.column, MIN_COLUMNS, next.columnCount) },
    resetParents: [],
    ...headerRows,
  }
}

/** Inserts an empty row below `row` (1-based). All cells at `r > row` shift down by 1. */
export function insertRowBelow(
  template: ReportTemplate,
  row: number,
  selection: CellCoord = { row, column: 1 },
): GridMutationResult {
  if (template.rowCount >= MAX_ROWS) {
    return {
      template,
      selection,
      resetParents: [],
      blockedReason: `模板行数已达上限（最多 ${MAX_ROWS} 行）`,
    }
  }
  const target = clamp(row, MIN_ROWS, template.rowCount)
  const next = cloneTemplate(template)
  next.rowCount += 1
  next.cells = sortCellsByPosition(
    next.cells.map((c) => insertLine(c, 'row', target + 1)),
  )
  const headerRows = insertHeaderRow(next, target + 1)
  return {
    template: next,
    selection: { row: target + 1, column: clamp(selection.column, MIN_COLUMNS, next.columnCount) },
    resetParents: [],
    ...headerRows,
  }
}

/**
 * Deletes `row` (1-based). Cells only in that row are removed, cells below shift up by 1, and any
 * surviving cell whose `CELL` parent was in the deleted row falls back to `AUTO`.
 */
export function deleteRow(
  template: ReportTemplate,
  row: number,
  selection: CellCoord = { row, column: 1 },
): GridMutationResult {
  if (template.rowCount <= MIN_ROWS) {
    return {
      template,
      selection,
      resetParents: [],
      blockedReason: `模板至少保留 ${MIN_ROWS} 行`,
    }
  }
  const target = clamp(row, MIN_ROWS, template.rowCount)
  const next = cloneTemplate(template)
  const removedById = new Map<string, { label: string }>()
  const surviving: ReportCell[] = []
  for (const c of next.cells) {
    const moved = removeLine(c, 'row', target)
    if (moved) surviving.push(moved)
    else removedById.set(c.id, { label: cellLabel(c.row, c.column) })
  }
  const { cells, resetParents } = resetDanglingParents(surviving, removedById)
  next.rowCount -= 1
  next.cells = sortCellsByPosition(cells)
  const headerRows = removeHeaderRow(next, target)
  return {
    template: next,
    selection: {
      row: Math.min(target, next.rowCount),
      column: clamp(selection.column, MIN_COLUMNS, next.columnCount),
    },
    resetParents,
    ...headerRows,
  }
}

/** Widths move with their columns; the new one has the default. */
function insertWidthColumn(template: ReportTemplate, at: number): void {
  if (!template.columnWidths) return
  template.columnWidths = template.columnWidths.map((w) => (w.column >= at ? { ...w, column: w.column + 1 } : w))
}

/** Inserts an empty column to the left of `column` (1-based). Cells at `c >= column` shift right by 1. */
export function insertColumnLeft(
  template: ReportTemplate,
  column: number,
  selection: CellCoord = { row: 1, column },
): GridMutationResult {
  if (template.columnCount >= MAX_COLUMNS) {
    return {
      template,
      selection,
      resetParents: [],
      blockedReason: `模板列数已达上限（最多 ${MAX_COLUMNS} 列）`,
    }
  }
  const target = clamp(column, MIN_COLUMNS, template.columnCount)
  const next = cloneTemplate(template)
  next.columnCount += 1
  next.cells = sortCellsByPosition(
    next.cells.map((c) => insertLine(c, 'column', target)),
  )
  insertWidthColumn(next, target)
  return {
    template: next,
    selection: { row: clamp(selection.row, MIN_ROWS, next.rowCount), column: target },
    resetParents: [],
  }
}

/** Inserts an empty column to the right of `column` (1-based). Cells at `c > column` shift right by 1. */
export function insertColumnRight(
  template: ReportTemplate,
  column: number,
  selection: CellCoord = { row: 1, column },
): GridMutationResult {
  if (template.columnCount >= MAX_COLUMNS) {
    return {
      template,
      selection,
      resetParents: [],
      blockedReason: `模板列数已达上限（最多 ${MAX_COLUMNS} 列）`,
    }
  }
  const target = clamp(column, MIN_COLUMNS, template.columnCount)
  const next = cloneTemplate(template)
  next.columnCount += 1
  next.cells = sortCellsByPosition(
    next.cells.map((c) => insertLine(c, 'column', target + 1)),
  )
  insertWidthColumn(next, target + 1)
  return {
    template: next,
    selection: { row: clamp(selection.row, MIN_ROWS, next.rowCount), column: target + 1 },
    resetParents: [],
  }
}

/**
 * Deletes `column` (1-based). Cells only in that column are removed, cells to the right shift left by 1,
 * and any surviving cell whose `CELL` parent was in the deleted column falls back to `AUTO`.
 */
export function deleteColumn(
  template: ReportTemplate,
  column: number,
  selection: CellCoord = { row: 1, column },
): GridMutationResult {
  if (template.columnCount <= MIN_COLUMNS) {
    return {
      template,
      selection,
      resetParents: [],
      blockedReason: `模板至少保留 ${MIN_COLUMNS} 列`,
    }
  }
  const target = clamp(column, MIN_COLUMNS, template.columnCount)
  const next = cloneTemplate(template)
  const removedById = new Map<string, { label: string }>()
  const surviving: ReportCell[] = []
  for (const c of next.cells) {
    const moved = removeLine(c, 'column', target)
    if (moved) surviving.push(moved)
    else removedById.set(c.id, { label: cellLabel(c.row, c.column) })
  }
  const { cells, resetParents } = resetDanglingParents(surviving, removedById)
  next.columnCount -= 1
  if (next.columnWidths) {
    setColumnWidths(
      next,
      next.columnWidths
        .filter((w) => w.column !== target)
        .map((w) => (w.column > target ? { ...w, column: w.column - 1 } : w)),
    )
  }
  next.cells = sortCellsByPosition(cells)
  return {
    template: next,
    selection: {
      row: clamp(selection.row, MIN_ROWS, next.rowCount),
      column: Math.min(target, next.columnCount),
    },
    resetParents,
  }
}

/** Formats a clear Chinese notice when explicit parents were reset to AUTO. */
export function formatParentResetMessage(resets: readonly ParentResetNotice[]): string {
  if (resets.length === 0) return ''
  const groups = new Map<string, { of: ParentResetNotice; cells: string[] }>()
  for (const item of resets) {
    const key = `${item.axis}:${item.parentKept ?? false}:${item.removedParentLabel}`
    const group = groups.get(key)
    if (group) group.cells.push(item.cellLabel)
    else groups.set(key, { of: item, cells: [item.cellLabel] })
  }
  const parts = [...groups.values()].map(({ of, cells }) => {
    const label = PARENT_LABELS[of.axis]
    const names = cells.join('、')
    return of.parentKept
      ? `格子 ${names} 不能再用 ${of.removedParentLabel} 作${label}，已自动改回默认（自动）`
      : `父格 ${of.removedParentLabel} 已移除，格子 ${names} 的${label}已自动改回默认（自动）`
  })
  return `${parts.join('；')}。`
}

const AGGREGATION_LABELS: Readonly<Record<Aggregation, string>> = {
  SUM: '求和',
  AVG: '平均',
  MIN: '最小',
  MAX: '最大',
  COUNT: '计数',
  COUNT_DISTINCT: '去重计数',
}

export function cellTypeLabel(content: ReportCellContent | { type?: unknown } | null | undefined): string {
  if (!content || typeof content !== 'object' || typeof content.type !== 'string') {
    return '未知类型'
  }
  switch (content.type) {
    case 'TEXT':
      return '文字格'
    case 'GROUP':
      return '分组格'
    case 'DETAIL':
      return '明细格'
    case 'VALUE':
      return '取值格'
    case 'AGGREGATE':
      return '汇总格'
    case 'FORMULA':
      return '公式格'
    default:
      return `未知类型（${content.type}）`
  }
}

export function expandArrow(cell: ReportCell): string {
  if (cell.expand === 'DOWN') return '↓'
  return cell.expand === 'RIGHT' ? '→' : ''
}

/** What a formula shows for a cell that is gone, as spreadsheets do. */
export const LOST_REFERENCE = '#REF!'

/** A formula for reading, e.g. `=C3 / D3 - 1`, with the places of the cells as they are now. */
export function describeFormula(template: ReportTemplate, cell: ReportCell): string {
  const expression = formulaOf(cell)
  if (expression === undefined) return '公式'
  if (stripFormula(expression) === '') return '（空公式）'
  return `=${replaceReferences(expression, (cellId) => {
    const target = findCellById(template, cellId)
    return target ? cellLabel(target.row, target.column) : LOST_REFERENCE
  })}`
}

/**
 * Default display label inside a designer grid cell. Extension point: #537 can pass a richer
 * `cellDisplayLabel` formatter with dataset field display names.
 */
export function describeCellContent(cell: ReportCell, template?: ReportTemplate): string {
  const content = (cell && typeof cell === 'object' ? cell.content : undefined) as
    | ReportCellContent
    | { type?: unknown }
    | null
    | undefined
  if (!content || typeof content !== 'object' || typeof content.type !== 'string') {
    return '[不支持的格子]'
  }
  switch (content.type) {
    case 'TEXT': {
      const parts = textPartsOf(content)
      if (parts.length > 0) return formatTextParts(parts, template)
      const text = (content as Partial<Extract<ReportCellContent, { type: 'TEXT' }>>).text
      return typeof text === 'string' ? text : ''
    }
    case 'GROUP': {
      const c = content as Extract<ReportCellContent, { type: 'GROUP' }>
      return `${expandArrow(cell) || '↓'}分组 · 字段 #${c.fieldId}`
    }
    case 'DETAIL': {
      const c = content as Extract<ReportCellContent, { type: 'DETAIL' }>
      return `${expandArrow(cell) || '↓'}明细 · 字段 #${c.fieldId}`
    }
    case 'VALUE': {
      const c = content as Extract<ReportCellContent, { type: 'VALUE' }>
      return `取值 · 字段 #${c.fieldId}`
    }
    case 'AGGREGATE': {
      const c = content as Extract<ReportCellContent, { type: 'AGGREGATE' }>
      const agg = AGGREGATION_LABELS[c.aggregation] ?? c.aggregation
      return `${agg} · 字段 #${c.fieldId}`
    }
    case 'FORMULA':
      return template ? describeFormula(template, cell) : '公式'
    default:
      return `[不支持的类型: ${content.type}]`
  }
}

/** Resolves the current coordinate label of an explicit `CELL` leftParent, or `null` if none / AUTO / NONE. */
export function explicitLeftParentLabel(template: ReportTemplate, cell: ReportCell): string | null {
  if (cell.leftParent?.mode !== 'CELL' || !cell.leftParent.cellId) return null
  const parent = findCellById(template, cell.leftParent.cellId)
  return parent ? cellLabel(parent.row, parent.column) : `未知(${cell.leftParent.cellId})`
}
