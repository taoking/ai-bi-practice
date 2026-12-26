// Formatting and alignment for report result cells (架构 §3.7, openapi.yaml `ReportResultCell`,
// `ReportResultStyle`, PRD US-97).
// - Numbers are already rounded (up to 8 decimal places, trailing zeros stripped) by the backend;
//   without a number format the frontend must NOT round them again, and must never show scientific notation.
// - With a number format they look as in the exported file (`#,##0.00`, `0.0%`).
// - Dates with a `timeGrain` reuse the chart formatter `formatTimeGrain`.
// - All values are rendered as plain text (never v-html).
import type { CellValue, DataType, ReportNumberFormat, ReportResultStyle, ReportTextAlign } from '../api/types'
import { formatTimeGrain, UNSUPPORTED_CELL } from '../utils/format'
import { DEFAULT_DECIMAL_PLACES, DEFAULT_PERCENT_PLACES } from './styleLimits'

export type ReportCellAlign = 'left' | 'center' | 'right'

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
 * Rounds half away from zero to `places` after moving the point `shift` digits to the right. On the decimal
 * digits, not on the binary number: `1.005 * 100` is not 100.5, and `toFixed` would round it down.
 */
function roundDecimal(plain: string, places: number, shift: number): string {
  const [whole, fraction = ''] = plain.split('.')
  const kept = shift + places
  let scaled = BigInt(whole + fraction.slice(0, kept).padEnd(kept, '0'))
  if (fraction.length > kept && fraction[kept] >= '5') scaled += 1n
  const digits = scaled.toString().padStart(places + 1, '0')
  return places === 0 ? digits : `${digits.slice(0, -places)}.${digits.slice(-places)}`
}

function withGrouping(digits: string, format: ReportNumberFormat): string {
  if (format.grouping === false) return digits
  const [whole, fraction] = digits.split('.')
  const grouped = whole.replace(/\B(?=(\d{3})+$)/g, ',')
  return fraction === undefined ? grouped : `${grouped}.${fraction}`
}

/** A small negative number keeps its sign when it rounds to zero (`-0.0%`), as Excel shows it. */
export function formatWithNumberFormat(n: number, format: ReportNumberFormat | undefined): string {
  const plain = formatReportNumber(n)
  if (!format || !Number.isFinite(n)) return plain
  const negative = plain.startsWith('-')
  const magnitude = negative ? plain.slice(1) : plain
  const sign = negative ? '-' : ''
  switch (format.type) {
    case 'INTEGER':
      return sign + withGrouping(roundDecimal(magnitude, 0, 0), format)
    case 'DECIMAL':
      return sign + withGrouping(roundDecimal(magnitude, format.decimals ?? DEFAULT_DECIMAL_PLACES, 0), format)
    case 'PERCENT':
      return `${sign}${roundDecimal(magnitude, format.decimals ?? DEFAULT_PERCENT_PLACES, 2)}%`
    default:
      return plain
  }
}

/**
 * Formats a report result cell value according to its style (`ReportResultStyle`).
 * Null values render as blank `''` (empty report cells stay clean; PRD US-97).
 */
export function formatReportCell(value: CellValue, style?: ReportResultStyle): string {
  if (style?.dataType === 'UNKNOWN') return UNSUPPORTED_CELL
  if (value === null) return ''
  if (typeof value === 'number') return formatWithNumberFormat(value, style?.numberFormat)
  if (typeof value === 'boolean') return value ? '是' : '否'
  if (style?.timeGrain) return formatTimeGrain(value, style.timeGrain)
  if (style?.dataType === 'DATETIME') return value.replace('T', ' ')
  return value
}

const ALIGNS: Readonly<Record<ReportTextAlign, ReportCellAlign>> = { LEFT: 'left', CENTER: 'center', RIGHT: 'right' }

/** Horizontal alignment: `styles[].align`, or by `styles[].dataType` without one (架构 §3.7). */
export function reportCellAlign(dataType?: DataType, align?: ReportTextAlign): ReportCellAlign {
  if (align && ALIGNS[align]) return ALIGNS[align]
  if (dataType === 'INTEGER' || dataType === 'DECIMAL') return 'right'
  return 'left'
}
