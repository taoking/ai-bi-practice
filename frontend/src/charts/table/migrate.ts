// Switching another chart type to a table (US-50 "切换类型").
// - From a table: kept as it is.
// - From BAR / LINE / PIE / KPI: summary mode; the X-axis dimension and the series dimension become
//   dimensions, measures stay measures (up to the R15 limits; the rest is reported in `dropped`).
//   Filters and sorts on kept items carry over. `limit` goes back to the table default (US-25
//   sets it per chart type, PR #120); style options do not carry over either (they
//   belong to the old type), and are not reported.
// - From a spec with no fields yet: detail mode, the usual way to start a table.
import type { ChartSpec, Dimension, Measure, Sort, TableChartSpec } from '../../api/types'
import { TABLE_CHANNEL_LIMITS } from '../../spec/rules'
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
    if (keeps(s)) sorts.push(s)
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
