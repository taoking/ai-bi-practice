// How a report table is put on paper (架构 §3.8.1): in one or two tables, how much smaller, and what to say about it.
import type { ReportResultPage } from '../../api/types'
import type { RenderReportRow } from '../tableGrid'
import { printableSize } from './pageCss'

/** Below this it is hard to read. */
export const MIN_READABLE_SCALE = 0.6
/** Of the printable height. Chromium does not repeat a header that is higher. */
export const MAX_REPEATED_HEADER_SHARE = 1 / 4

export interface PrintedRows {
  /** Before the header, a title for example: printed once, as a table of its own, since a `<thead>` always comes first. */
  above: readonly RenderReportRow[]
  /** Repeated on every page. */
  header: readonly RenderReportRow[]
  body: readonly RenderReportRow[]
}

/** The contract makes sure that no cell reaches from one part into another. */
export function splitRows(rows: readonly RenderReportRow[], headerRows: ReportResultPage['headerRows']): PrintedRows {
  if (!headerRows) return { above: [], header: [], body: rows }
  const { from, to } = headerRows
  return { above: rows.slice(0, from - 1), header: rows.slice(from - 1, to), body: rows.slice(to) }
}

/** To the width of a page: smaller when the table is wider, never larger. Rounded down, or it would not quite fit. */
export function printScale(tableWidth: number, page: ReportResultPage): number {
  return Math.min(1, Math.floor((printableSize(page).width / tableWidth) * 10_000) / 10_000)
}

/** @param headerHeight before scaling, in CSS pixels */
export function printWarnings(scale: number, headerHeight: number, page: ReportResultPage): string[] {
  const warnings: string[] = []
  if (scale < MIN_READABLE_SCALE) {
    const percent = Math.max(1, Math.floor(scale * 100))
    warnings.push(`表格较宽，会缩小到 ${percent}%，可能看不清。可以改成横向、换大一点的纸、减少列或列宽。`)
  }
  if (headerHeight * scale > printableSize(page).height * MAX_REPEATED_HEADER_SHARE) {
    warnings.push('表头太高，只会印在第一页。')
  }
  return warnings
}
