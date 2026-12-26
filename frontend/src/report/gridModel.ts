// Pure state model and operations for the report designer grid (架构 §3.7, openapi.yaml `ReportTemplate`).
// - Designer state is a `ReportTemplate` plus the selected coordinate.
// - Cell-to-cell references always use stable `cell.id` (`ReportItemId`); spreadsheet coordinates
//   like `C4` are computed on the fly from `row` and `column`, never persisted.
// - Inserting/deleting rows or columns updates `rowCount` / `columnCount` and shifts `row` / `column`
//   on surviving cells while keeping `leftParent.cellId` intact. When a removed cell (via row/column
//   deletion or clearing a cell) was referenced as another cell's `CELL` `leftParent`, that reference
//   falls back to `{ mode: 'AUTO' }` and is reported back for user notification.
import type { Aggregation, ReportCell, ReportCellContent, ReportTemplate } from '../api/types'
import { charCount } from '../views/datasources/validation'
import { SUPPORTED_TEMPLATE_VERSION } from './compatibility'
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

export interface ParentResetNotice {
  /** Surviving cell whose explicit `CELL` leftParent was reset to `AUTO`. */
  cellId: string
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
  /** Surviving cells whose `leftParent` fell back to `AUTO` because their parent cell was deleted. */
  resetParents: ParentResetNotice[]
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
 * Produces a canonical template copy ready for saving: cells sorted by row then column, and no empty
 * `parameters` or `parts` (the same as leaving them out, openapi.yaml `ReportTemplate`).
 */
export function canonicalizeTemplate(template: ReportTemplate): ReportTemplate {
  const cloned = cloneTemplate(template)
  if (cloned.parameters?.length === 0) delete cloned.parameters
  cloned.cells = sortCellsByPosition(cloned.cells)
  for (const cell of cloned.cells) {
    if (cell.content?.type === 'TEXT' && cell.content.parts?.length === 0) delete cell.content.parts
  }
  return cloned
}

/** Builds a stable comparison string for dirty-state checks. */
export function snapshotReportDraft(name: string, description: string, template: ReportTemplate): string {
  return JSON.stringify({
    name: name.trim(),
    description: description.trim(),
    template: canonicalizeTemplate(template),
  })
}

export function findCellAt(template: ReportTemplate, row: number, column: number): ReportCell | undefined {
  if (!Array.isArray(template?.cells)) return undefined
  return template.cells.find((c) => c && typeof c === 'object' && c.row === row && c.column === column)
}

export function findCellById(template: ReportTemplate, id: string): ReportCell | undefined {
  if (!Array.isArray(template?.cells)) return undefined
  return template.cells.find((c) => c && typeof c === 'object' && c.id === id)
}

/** Generates a unique `ReportItemId` matching `^[A-Za-z0-9_-]{1,64}$` not present in `existingIds`. */
export function generateCellId(existingIds: ReadonlySet<string>): string {
  let seq = 1
  while (existingIds.has(`c-${seq}`)) {
    seq += 1
  }
  return `c-${seq}`
}

/** Validates text cell input against openapi.yaml `ReportTextContent.text` rules. */
export function validateTextCellValue(text: string): string | null {
  if (text.includes('\0')) return '文字内容不能包含空字符（NUL）'
  if (charCount(text) > MAX_TEXT_LENGTH) return `文字内容不超过 ${MAX_TEXT_LENGTH} 个字符`
  return null
}

/** Shown when plain text editing is tried on a cell with `parts`: it would throw the parameters away. */
export const TEXT_HAS_PARAMETERS_MESSAGE = '该文字格插入了参数，请在右侧「当前单元格」面板中编辑'

function resetDanglingParents(
  survivingCells: ReportCell[],
  removedById: ReadonlyMap<string, { label: string }>,
): { cells: ReportCell[]; resetParents: ParentResetNotice[] } {
  if (removedById.size === 0) {
    return { cells: survivingCells, resetParents: [] }
  }
  const resetParents: ParentResetNotice[] = []
  const nextCells = survivingCells.map((cell) => {
    const parentId = cell.leftParent?.mode === 'CELL' ? cell.leftParent.cellId : undefined
    if (parentId !== undefined && removedById.has(parentId)) {
      const removed = removedById.get(parentId)!
      resetParents.push({
        cellId: cell.id,
        cellLabel: cellLabel(cell.row, cell.column),
        removedParentId: parentId,
        removedParentLabel: removed.label,
      })
      return {
        ...cell,
        leftParent: { mode: 'AUTO' as const },
      }
    }
    return cell
  })
  return { cells: nextCells, resetParents }
}

/**
 * Sets or clears a `TEXT` cell at `coord`:
 * - Empty text on an empty coordinate: no-op.
 * - Empty text on an existing cell: removes the cell and resets any `CELL` leftParent pointing to it.
 * - A `TEXT` cell with `parts`: refused, plain text would drop them.
 * - Non-empty text on an existing `TEXT` cell: preserves `id` and `leftParent`, updates `text`.
 * - Non-empty text on an empty coordinate: allocates a new stable `cell.id` and creates a `TEXT` cell.
 * - Non-empty text on a non-TEXT cell: replaces content with `TEXT`, removes `expand`, and if other
 *   cells referenced it as a `CELL` leftParent (no longer expandable), resets them to `AUTO`.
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
    return clearCell(template, coord)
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
    const ids = new Set(next.cells.map((c) => c.id))
    const newCell: ReportCell = {
      id: generateCellId(ids),
      row: coord.row,
      column: coord.column,
      content: { type: 'TEXT', text },
    }
    next.cells = sortCellsByPosition([...next.cells, newCell])
    return { template: next, selection: coord, resetParents: [] }
  }

  const wasExpandable = existing.expand !== undefined
  const removedAsParent = new Map<string, { label: string }>()
  if (wasExpandable) {
    removedAsParent.set(existing.id, { label: cellLabel(existing.row, existing.column) })
  }

  const updatedCells: ReportCell[] = next.cells.map((c) => {
    if (c.id !== existing.id) return c
    const nextCell: ReportCell = {
      id: c.id,
      row: c.row,
      column: c.column,
      ...(c.leftParent ? { leftParent: c.leftParent } : {}),
      content: { type: 'TEXT', text },
    }
    return nextCell
  })

  const { cells, resetParents } = resetDanglingParents(updatedCells, removedAsParent)
  next.cells = sortCellsByPosition(cells)
  return { template: next, selection: coord, resetParents }
}

/**
 * Removes the cell at `coord` (if any). If other cells reference it via `leftParent.mode === 'CELL'`,
 * their `leftParent` is reset to `{ mode: 'AUTO' }` and returned in `resetParents`.
 */
export function clearCell(template: ReportTemplate, coord: CellCoord): GridMutationResult {
  const existing = findCellAt(template, coord.row, coord.column)
  if (!existing) {
    return { template, selection: coord, resetParents: [] }
  }
  const next = cloneTemplate(template)
  const removedById = new Map<string, { label: string }>([
    [existing.id, { label: cellLabel(existing.row, existing.column) }],
  ])
  const surviving = next.cells.filter((c) => c.id !== existing.id)
  const { cells, resetParents } = resetDanglingParents(surviving, removedById)
  next.cells = sortCellsByPosition(cells)
  return { template: next, selection: coord, resetParents }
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
    next.cells.map((c) => (c.row >= target ? { ...c, row: c.row + 1 } : c)),
  )
  return {
    template: next,
    selection: { row: target, column: clamp(selection.column, MIN_COLUMNS, next.columnCount) },
    resetParents: [],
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
    next.cells.map((c) => (c.row > target ? { ...c, row: c.row + 1 } : c)),
  )
  return {
    template: next,
    selection: { row: target + 1, column: clamp(selection.column, MIN_COLUMNS, next.columnCount) },
    resetParents: [],
  }
}

/**
 * Deletes `row` (1-based). Cells in that row are removed, cells below shift up by 1, and any
 * surviving cell whose `CELL` leftParent was in the deleted row falls back to `{ mode: 'AUTO' }`.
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
    if (c.row === target) {
      removedById.set(c.id, { label: cellLabel(c.row, c.column) })
    } else {
      surviving.push(c.row > target ? { ...c, row: c.row - 1 } : c)
    }
  }
  const { cells, resetParents } = resetDanglingParents(surviving, removedById)
  next.rowCount -= 1
  next.cells = sortCellsByPosition(cells)
  return {
    template: next,
    selection: {
      row: Math.min(target, next.rowCount),
      column: clamp(selection.column, MIN_COLUMNS, next.columnCount),
    },
    resetParents,
  }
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
    next.cells.map((c) => (c.column >= target ? { ...c, column: c.column + 1 } : c)),
  )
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
    next.cells.map((c) => (c.column > target ? { ...c, column: c.column + 1 } : c)),
  )
  return {
    template: next,
    selection: { row: clamp(selection.row, MIN_ROWS, next.rowCount), column: target + 1 },
    resetParents: [],
  }
}

/**
 * Deletes `column` (1-based). Cells in that column are removed, cells to the right shift left by 1,
 * and any surviving cell whose `CELL` leftParent was in the deleted column falls back to `AUTO`.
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
    if (c.column === target) {
      removedById.set(c.id, { label: cellLabel(c.row, c.column) })
    } else {
      surviving.push(c.column > target ? { ...c, column: c.column - 1 } : c)
    }
  }
  const { cells, resetParents } = resetDanglingParents(surviving, removedById)
  next.columnCount -= 1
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

/** Formats a clear Chinese notice when deleting a row, column or cell resets child leftParents to AUTO. */
export function formatParentResetMessage(resets: readonly ParentResetNotice[]): string {
  if (resets.length === 0) return ''
  const byParent = new Map<string, string[]>()
  for (const item of resets) {
    const list = byParent.get(item.removedParentLabel)
    if (list) list.push(item.cellLabel)
    else byParent.set(item.removedParentLabel, [item.cellLabel])
  }
  const parts: string[] = []
  for (const [parentLabel, childLabels] of byParent) {
    parts.push(`父格 ${parentLabel} 已移除，格子 ${childLabels.join('、')} 的左父格已自动改回默认（自动）`)
  }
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
    default:
      return `未知类型（${content.type}）`
  }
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
      return `↓分组 · 字段 #${c.fieldId}`
    }
    case 'DETAIL': {
      const c = content as Extract<ReportCellContent, { type: 'DETAIL' }>
      return `↓明细 · 字段 #${c.fieldId}`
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
