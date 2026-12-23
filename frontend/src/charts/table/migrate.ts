// Switching another chart type to a table (US-50 "切换类型").
// - From a table: kept as it is.
// - From other types: summary mode; the X-axis dimension and the series dimension (rows and columns
//   of a pivot table) become dimensions, measures stay measures (up to the R15 limits; the rest is
//   reported in `dropped`).
//   Filters and sorts on kept items carry over, up to the R12 limit (a pivot table may have more).
//   `limit` goes back to the table default (US-25 sets it per chart type, PR #120); style options
//   do not carry over either (they belong to the old type), and are not reported.
// - From a spec with no fields yet: detail mode, the usual way to start a table.
// Below: switching the mode of a table in the editor (`switchTableMode`, #146).
import type { ChartSpec, ColumnRef, Dimension, Measure, Sort, TableChartSpec } from '../../api/types'
import { MAX_SORTS, TABLE_CHANNEL_LIMITS, type TableMode } from '../../spec/rules'
import type { SpecField } from '../../spec/validate'
import { DEFAULT_PAGE_SIZE } from './render'

const LIMITS = TABLE_CHANNEL_LIMITS.AGGREGATE

/** An optional field list of any spec type; `[]` when that type has none. */
function list<T>(spec: ChartSpec, key: 'dimensions' | 'series' | 'measures'): T[] {
  const value = (spec as Partial<Record<typeof key, T[]>>)[key]
  return value ?? []
}

export function migrateToTable(prev: ChartSpec): { spec: TableChartSpec; dropped: string[] } {
  if (prev.chartType === 'TABLE') return { spec: structuredClone(prev), dropped: [] }

  const dropped: string[] = []
  const take = <T>(items: { item: T; path: string }[], max: number): T[] => {
    items.slice(max).forEach(({ path }) => dropped.push(path))
    return items.slice(0, max).map(({ item }) => item)
  }

  const dimensions = take(
    [
      ...list<Dimension>(prev, 'dimensions').map((item, i) => ({ item, path: `dimensions[${i}]` })),
      ...list<Dimension>(prev, 'series').map((item, i) => ({ item, path: `series[${i}]` })),
    ],
    LIMITS.dimensions?.max ?? 0,
  )
  const measures = take(
    list<Measure>(prev, 'measures').map((item, i) => ({ item, path: `measures[${i}]` })),
    LIMITS.measures?.max ?? 0,
  )

  const keeps = (s: Sort) =>
    s.aggregation === undefined
      ? dimensions.some((d) => d.fieldId === s.fieldId)
      : measures.some((m) => m.fieldId === s.fieldId && m.aggregation === s.aggregation)
  const sorts: Sort[] = []
  ;((prev as { sorts?: Sort[] }).sorts ?? []).forEach((s, i) => {
    if (keeps(s) && sorts.length < MAX_SORTS) sorts.push(s)
    else dropped.push(`sorts[${i}]`)
  })

  const empty = dimensions.length + measures.length === 0
  const spec: TableChartSpec = {
    specVersion: prev.specVersion,
    datasetId: prev.datasetId,
    chartType: 'TABLE',
    mode: empty ? 'DETAIL' : 'AGGREGATE',
    columns: [],
    dimensions: structuredClone(dimensions),
    measures: structuredClone(measures),
    filters: structuredClone(prev.filters ?? []),
    sorts: structuredClone(sorts),
    options: { pageSize: DEFAULT_PAGE_SIZE },
  }
  return { spec, dropped }
}

/**
 * Switching a table between detail and summary mode in the editor (US-42, #146). Filters, `limit`
 * and style options stay.
 * - → summary: detail columns become dimensions (without time grain), up to the R15 limit;
 *   `UNKNOWN` columns cannot be dimensions (R14) and are dropped. Sorts on kept columns stay.
 * - → detail: dimensions, then measures, become columns, each field once (a second item on the same
 *   field is dropped), up to the R15 limit. Sorts on dimensions stay; sorts on measures are dropped
 *   (a detail column has no aggregation, R12).
 * - Same mode: kept as it is.
 */
export function switchTableMode(
  spec: TableChartSpec,
  mode: TableMode,
  fields: readonly SpecField[],
): { spec: TableChartSpec; dropped: string[] } {
  if (spec.mode === mode) return { spec: structuredClone(spec), dropped: [] }
  const dropped: string[] = []
  const typeOf = (fieldId: number) => fields.find((f) => f.id === fieldId)?.dataType
  const sortsKept = (keep: (s: Sort) => boolean): Sort[] => {
    const kept: Sort[] = []
    ;(spec.sorts ?? []).forEach((s, i) => {
      if (keep(s)) kept.push(s)
      else dropped.push(`sorts[${i}]`)
    })
    return kept
  }

  if (mode === 'AGGREGATE') {
    const max = TABLE_CHANNEL_LIMITS.AGGREGATE.dimensions?.max ?? 0
    const dimensions: Dimension[] = []
    ;(spec.columns ?? []).forEach((c, i) => {
      if (typeOf(c.fieldId) === 'UNKNOWN' || dimensions.length >= max) dropped.push(`columns[${i}]`)
      else dimensions.push({ fieldId: c.fieldId })
    })
    const sorts = sortsKept((s) => s.aggregation === undefined && dimensions.some((d) => d.fieldId === s.fieldId))
    return {
      spec: structuredClone({ ...spec, mode, columns: [], dimensions, measures: [], sorts }),
      dropped,
    }
  }

  const max = TABLE_CHANNEL_LIMITS.DETAIL.columns?.max ?? 0
  const columns: ColumnRef[] = []
  const items = [
    ...(spec.dimensions ?? []).map((d, i) => ({ fieldId: d.fieldId, path: `dimensions[${i}]` })),
    ...(spec.measures ?? []).map((m, i) => ({ fieldId: m.fieldId, path: `measures[${i}]` })),
  ]
  for (const { fieldId, path } of items) {
    if (columns.length >= max || columns.some((c) => c.fieldId === fieldId)) dropped.push(path)
    else columns.push({ fieldId })
  }
  const sorts = sortsKept((s) => s.aggregation === undefined && columns.some((c) => c.fieldId === s.fieldId))
  return {
    spec: structuredClone({ ...spec, mode, columns, dimensions: [], measures: [], sorts }),
    dropped,
  }
}
