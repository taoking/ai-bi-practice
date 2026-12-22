// Display formats (架构 §3.1).
import type { Aggregation, CellValue, DataType, ResultColumn, TimeGrain } from '../api/types'

function pad(n: number): string {
  return String(n).padStart(2, '0')
}

/** API timestamp (ISO 8601, UTC) → `YYYY-MM-DD HH:mm` in the browser's time zone. Unparsable input is returned as is. */
export function formatDateTime(iso: string): string {
  const d = new Date(iso)
  if (Number.isNaN(d.getTime())) return iso
  return `${d.getFullYear()}-${pad(d.getMonth() + 1)}-${pad(d.getDate())} ${pad(d.getHours())}:${pad(d.getMinutes())}`
}

/** Like `formatDateTime`, with seconds (`YYYY-MM-DD HH:mm:ss`), for records that can be close together. */
export function formatDateTimeSeconds(iso: string): string {
  const d = new Date(iso)
  return Number.isNaN(d.getTime()) ? iso : `${formatDateTime(iso)}:${pad(d.getSeconds())}`
}

// ---- Query result values (PRD US-23, US-24) ----

/** Plain digits (no grouping, no exponent), at most two decimals. */
const numberFormat = new Intl.NumberFormat('en-US', {
  maximumFractionDigits: 2,
  useGrouping: false,
})

/**
 * A number from a query result for display (US-24): integers as they are, decimals with at most
 * two places (`12890.5`, `7650.26`). Never uses scientific notation (ADR-007 rule 4). Non-finite
 * input is returned as `String(n)`.
 */
export function formatNumber(n: number): string {
  if (!Number.isFinite(n)) return String(n)
  const text = numberFormat.format(n)
  // -0 and small negatives such as -0.001 round to "-0": show them as 0.
  return text === '-0' ? '0' : text
}

const DATE = /^(\d{4})-(\d{2})-(\d{2})$/

/**
 * A time-grain group value (`YYYY-MM-DD`, the first day of the period, US-23) for display:
 * `DAY` → `2026-01-01`, `WEEK` → `2025-12-29 周`, `MONTH` → `2026-01`, `QUARTER` → `2026 Q1`,
 * `YEAR` → `2026`. Without a grain, or when the value is not `YYYY-MM-DD`, returns it unchanged.
 */
export function formatTimeGrain(value: string, grain: TimeGrain | undefined): string {
  const m = DATE.exec(value)
  if (!grain || !m) return value
  const [, year, month] = m
  switch (grain) {
    case 'DAY':
      return value
    case 'WEEK':
      return `${value} 周`
    case 'MONTH':
      return `${year}-${month}`
    case 'QUARTER':
      return `${year} Q${Math.floor((Number(month) - 1) / 3) + 1}`
    case 'YEAR':
      return year
  }
}

/** Display names of aggregations (editor menus, measure headers and legends). */
export const AGGREGATION_LABELS: Readonly<Record<Aggregation, string>> = {
  SUM: '求和',
  AVG: '平均值',
  MIN: '最小值',
  MAX: '最大值',
  COUNT: '计数',
  COUNT_DISTINCT: '去重计数',
}

/**
 * Header text of a result column: a measure's field name with its aggregation ("金额（求和）"), so
 * two measures on the same field can be told apart; other columns as they are.
 */
export function columnLabel(column: Pick<ResultColumn, 'label' | 'aggregation'>): string {
  return column.aggregation ? `${column.label}（${AGGREGATION_LABELS[column.aggregation]}）` : column.label
}

/** Display names of the system types (schema tree, preview headers, editor field list). */
export const DATA_TYPE_LABELS: Readonly<Record<DataType, string>> = {
  STRING: '文本',
  INTEGER: '整数',
  DECIMAL: '小数',
  DATE: '日期',
  DATETIME: '日期时间',
  BOOLEAN: '布尔',
  UNKNOWN: '未知类型',
}

/** Shown for an empty (`null`) cell. */
export const EMPTY_CELL = '—'

/** Shown for every cell of an `UNKNOWN` column, whose values are always null (US-17, PRD 已知限制 14). */
export const UNSUPPORTED_CELL = '[不支持的类型]'

/**
 * A query result cell for display (US-24, PRD §12.2 #14): `UNKNOWN` columns as `[不支持的类型]`,
 * numbers per `formatNumber`, time-grain groups per `formatTimeGrain`, date-times as
 * `YYYY-MM-DD HH:mm:ss`, booleans as 是 / 否, `null` as "—".
 */
export function formatCell(value: CellValue, column: Pick<ResultColumn, 'dataType' | 'timeGrain'>): string {
  if (column.dataType === 'UNKNOWN') return UNSUPPORTED_CELL
  if (value === null) return EMPTY_CELL
  if (typeof value === 'number') return formatNumber(value)
  if (typeof value === 'boolean') return value ? '是' : '否'
  if (column.timeGrain) return formatTimeGrain(value, column.timeGrain)
  if (column.dataType === 'DATETIME') return value.replace('T', ' ')
  return value
}
