// Formatting and alignment for report result cells (架构 §3.7, openapi.yaml `ReportResultCell`,
// `ReportResultStyle`, PRD US-97).
// - Numbers are already rounded (up to 8 decimal places, trailing zeros stripped) by the backend;
//   the frontend must NOT round them again, and must never show scientific notation.
// - Dates with a `timeGrain` reuse the chart formatter `formatTimeGrain`.
// - All values are rendered as plain text (never v-html).
import type { CellValue, DataType, ReportResultStyle } from '../api/types'
import { formatTimeGrain, UNSUPPORTED_CELL } from '../utils/format'

export type ReportCellAlign = 'left' | 'right'

/**
 * Plain digits without grouping or scientific notation, keeping up to 20 fractional digits so
 * backend-rounded numbers (up to 8 decimal places) are never rounded again.
 */
const reportNumberFormat = new Intl.NumberFormat('en-US', {
  maximumFractionDigits: 20,
  useGrouping: false,
})

/**
 * Formats a numeric report cell without rounding and without scientific notation.
 * Non-finite inputs fall back to `String(n)`; `-0` displays as `'0'`.
 */
export function formatReportNumber(n: number): string {
  if (!Number.isFinite(n)) return String(n)
  const text = reportNumberFormat.format(n)
  return text === '-0' ? '0' : text
}

/**
 * Formats a report result cell value according to its style (`ReportResultStyle`).
 * Null values render as blank `''` (empty report cells stay clean; PRD US-97).
 */
export function formatReportCell(value: CellValue, style?: ReportResultStyle): string {
  if (style?.dataType === 'UNKNOWN') return UNSUPPORTED_CELL
  if (value === null) return ''
  if (typeof value === 'number') return formatReportNumber(value)
  if (typeof value === 'boolean') return value ? '是' : '否'
  if (style?.timeGrain) return formatTimeGrain(value, style.timeGrain)
  if (style?.dataType === 'DATETIME') return value.replace('T', ' ')
  return value
}

/** Horizontal alignment derived from `styles[].dataType` (架构 §3.7). */
export function reportCellAlign(dataType?: DataType): ReportCellAlign {
  if (dataType === 'INTEGER' || dataType === 'DECIMAL') return 'right'
  return 'left'
}
