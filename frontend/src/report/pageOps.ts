// Page settings in the designer (PRD US-96, openapi.yaml `ReportPageSettings`, 架构 §3.8.1). Defaults are left out of the
// template. How rows added or deleted move the header rows is in gridModel.ts.
import type { ReportHeaderRows, ReportPageSettings, ReportTemplate } from '../api/types'
import {
  cellLabel,
  cloneTemplate,
  compactPage,
  setPage,
  sortCellsByPosition,
  spanOf,
  type CellCoord,
  type GridMutationResult,
} from './gridModel'
import { DEFAULT_PAGE, MAX_HEADER_ROWS } from './pageLimits'
import type { ExpansionBlock, TemplateParentAnalysis } from './parents'

export interface RowRange {
  from: number
  to: number
}

/** With the defaults filled in. */
export function pageSettingsOf(template: ReportTemplate): Required<ReportPageSettings> {
  const page = template.page
  return {
    paper: page?.paper ?? DEFAULT_PAGE.paper,
    orientation: page?.orientation ?? DEFAULT_PAGE.orientation,
    margins: page?.margins ?? DEFAULT_PAGE.margins,
    headerRows: page?.headerRows ?? { mode: 'AUTO' },
  }
}

/** `null`: all of them back to the defaults. */
export function updatePage(
  template: ReportTemplate,
  patch: ReportPageSettings | null,
  selection: CellCoord,
): GridMutationResult {
  const next = cloneTemplate(template)
  setPage(next, patch ? compactPage({ ...next.page, ...patch }) : {})
  return { template: next, selection, resetParents: [] }
}

/** `第 2 行`, `第 1～2 行`. */
export function rowsText({ from, to }: RowRange): string {
  return from === to ? `第 ${from} 行` : `第 ${from}～${to} 行`
}

function blocksIn(blocks: readonly ExpansionBlock[], { from, to }: RowRange): ExpansionBlock[] {
  return blocks.filter((b) => b.first <= to && b.last >= from)
}

/** The first merged cell, by row and column, with some of its rows among these and some not. */
function crossingCell(template: ReportTemplate, { from, to }: RowRange): string | undefined {
  const cell = sortCellsByPosition(template.cells).find((c) => {
    const last = c.row + spanOf(c, 'rowSpan') - 1
    return c.row <= to && last >= from && (c.row < from || last > to)
  })
  return cell && cellLabel(cell.row, cell.column)
}

/** The rows repeated with `AUTO`: all above the first block that expands down. Or why there are none. */
export function autoHeaderRows(
  template: ReportTemplate,
  analysis: TemplateParentAnalysis,
): { rows: RowRange } | { reason: string } {
  const blocks = analysis.blocks.left
  if (blocks.length === 0) return { reason: '没有向下扩展的格子' }
  const to = Math.min(...blocks.map((b) => b.first)) - 1
  if (to < 1) return { reason: '向下扩展的格子从第 1 行就开始，上面没有表头' }
  if (to > MAX_HEADER_ROWS) return { reason: `向下扩展的格子上面有 ${to} 行，超过 ${MAX_HEADER_ROWS} 行` }
  const rows = { from: 1, to }
  const crossing = crossingCell(template, rows)
  return crossing ? { reason: `合并格 ${crossing} 从表头伸进了下面的行` } : { rows }
}

/** What the backend will refuse these rows for (`HEADER_ROWS_INVALID`, `OUT_OF_GRID`, more than 10 rows). */
export function headerRowsProblem(
  template: ReportTemplate,
  headerRows: ReportHeaderRows,
  analysis: TemplateParentAnalysis,
): string | null {
  const { from, to } = headerRows
  if (headerRows.mode !== 'ROWS' || from === undefined || to === undefined) return null
  if (to > template.rowCount) return `模板只有 ${template.rowCount} 行`
  if (to - from >= MAX_HEADER_ROWS) return `最多重复 ${MAX_HEADER_ROWS} 行，现在是 ${to - from + 1} 行`
  const [block] = blocksIn(analysis.blocks.left, { from, to })
  if (block) {
    const { row, column } = block.expander
    return `${rowsText({ from: block.first, to: block.last })}会随 ${cellLabel(row, column)} 向下扩展，不能作重复表头`
  }
  const crossing = crossingCell(template, { from, to })
  return crossing ? `合并格 ${crossing} 只有一部分在这几行里，不能作重复表头` : null
}

/** After one end was changed: the other one goes along when they would be the wrong way round. */
export function withHeaderRow(rows: RowRange, end: 'from' | 'to', row: number): RowRange {
  return end === 'from' ? { from: row, to: Math.max(row, rows.to) } : { from: Math.min(rows.from, row), to: row }
}
