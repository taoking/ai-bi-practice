// Shared by the bar and line modules (US-43, US-44): a query result as one category axis (the X
// dimension) and its series, either one per measure or one per value of the series dimension.
import type { CellValue, QueryResult, ResultColumn } from '../../api/types'
import { columnLabel, formatCell } from '../../utils/format'

export interface CartesianSeries {
  /** Legend / tooltip name: the measure header ("金额（求和）") or a series dimension value. */
  name: string
  /** The raw series dimension value; absent when the series is a measure. */
  key?: CellValue
  /** One value per category; `null` where the result has no row (a gap, never 0: US-44). */
  data: (number | null)[]
}

export interface CartesianData {
  /** Category labels, formatted like table cells (time grain, "—" for empty). */
  categories: string[]
  /** The raw X values behind `categories`. */
  keys: CellValue[]
  dimColumn: ResultColumn
  series: CartesianSeries[]
  /** Absent when the series are measures. */
  seriesColumn?: ResultColumn
}

const TIME_TYPES: readonly ResultColumn['dataType'][] = ['DATE', 'DATETIME']

/** A measure cell as a chart value: numbers only (MIN / MAX of a date field have no bar to draw). */
function toValue(cell: CellValue | undefined): number | null {
  return typeof cell === 'number' && Number.isFinite(cell) ? cell : null
}

/**
 * Time values (ISO strings) in time order, empty last; anything else as it is. ISO dates and
 * date-times compare correctly as strings.
 */
function compareTime(a: CellValue, b: CellValue): number {
  if (a === null || b === null) return a === b ? 0 : a === null ? 1 : -1
  const x = String(a)
  const y = String(b)
  return x < y ? -1 : x > y ? 1 : 0
}

/**
 * Pivots `result` (columns: dimension, optional series, measures; 架构 `QueryResult`).
 * - Categories keep the result order (the spec's sorts), unless `timeOrder` is set and the X
 *   dimension is a date / date-time: then they go in time order (US-44).
 * - Without a series dimension: one series per measure. With one: one series per distinct value of
 *   it (in order of first appearance) for the single measure (R16).
 * Throws when the result has no dimension or no measure column (the container shows a failure).
 */
export function pivot(result: QueryResult, { timeOrder }: { timeOrder: boolean }): CartesianData {
  const dimIndex = result.columns.findIndex((c) => c.kind === 'DIMENSION')
  const seriesIndex = result.columns.findIndex((c) => c.kind === 'SERIES')
  const measureIndexes = result.columns.flatMap((c, i) => (c.kind === 'MEASURE' ? [i] : []))
  if (dimIndex < 0 || measureIndexes.length === 0) {
    throw new Error('result has no dimension or measure column')
  }
  const dimColumn = result.columns[dimIndex]

  // Distinct X values (a Set keeps first-appearance order); `position` gives each its index.
  const seen = new Set<CellValue>()
  for (const row of result.rows) seen.add(row[dimIndex] ?? null)
  const keys = [...seen]
  if (timeOrder && TIME_TYPES.includes(dimColumn.dataType)) keys.sort(compareTime)
  const position = new Map(keys.map((key, i) => [key, i]))
  const categories = keys.map((key) => formatCell(key, dimColumn))
  const empty = () => keys.map((): number | null => null)

  if (seriesIndex < 0) {
    const series = measureIndexes.map((m) => ({ name: columnLabel(result.columns[m]), data: empty() }))
    for (const row of result.rows) {
      const at = position.get(row[dimIndex] ?? null) as number
      measureIndexes.forEach((m, s) => (series[s].data[at] = toValue(row[m])))
    }
    return { categories, keys, dimColumn, series }
  }

  const seriesColumn = result.columns[seriesIndex]
  const measure = measureIndexes[0]
  const byValue = new Map<CellValue, CartesianSeries>()
  for (const row of result.rows) {
    const value = row[seriesIndex] ?? null
    let series = byValue.get(value)
    if (!series) {
      series = { name: formatCell(value, seriesColumn), key: value, data: empty() }
      byValue.set(value, series)
    }
    series.data[position.get(row[dimIndex] ?? null) as number] = toValue(row[measure])
  }
  return { categories, keys, dimColumn, series: [...byValue.values()], seriesColumn }
}
