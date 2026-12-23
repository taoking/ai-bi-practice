// Switching another chart type to a pivot table (US-50 "切换类型", US-53).
// - From a pivot table: kept as it is.
// - Rows: the previous dimensions, up to 3; or else the first detail column of a table.
// - Columns: the previous series; from a summary table, its 4th and 5th dimension.
// - Measures: in order, up to 5.
// - Sorts: those on a kept dimension, the first one for each. A pivot table has no sorts on measures.
// - Everything else of those is listed in `dropped`. Filters carry over. `limit` goes back to the
//   pivot default (US-25) and style options are not carried; neither is reported.
import type { ChartSpec, ColumnRef, Dimension, Measure, PivotChartSpec, Sort } from '../../api/types'
import { CHANNEL_LIMITS } from '../../spec/rules'
import { PIVOT_DEFAULTS } from './render'

const MAX_ROWS = CHANNEL_LIMITS.PIVOT.dimensions?.max ?? 0
const MAX_COLUMNS = CHANNEL_LIMITS.PIVOT.series?.max ?? 0
const MAX_MEASURES = CHANNEL_LIMITS.PIVOT.measures?.max ?? 0

interface Item<T> {
  item: T
  path: string
}

/** An optional list of any spec type, with each item's path; `[]` when that type has none. */
function items<T>(spec: ChartSpec, key: 'dimensions' | 'series' | 'measures' | 'columns' | 'sorts'): Item<T>[] {
  const value = (spec as Partial<Record<typeof key, T[]>>)[key] ?? []
  return value.map((item, i) => ({ item, path: `${key}[${i}]` }))
}

export function migrateToPivot(prev: ChartSpec): { spec: PivotChartSpec; dropped: string[] } {
  if (prev.chartType === 'PIVOT') return { spec: structuredClone(prev), dropped: [] }

  const dropped: string[] = []
  const take = <T>(list: Item<T>[], max: number): T[] => {
    list.slice(max).forEach(({ path }) => dropped.push(path))
    return list.slice(0, max).map(({ item }) => item)
  }

  const prevDimensions = items<Dimension>(prev, 'dimensions')
  const detailColumns = items<ColumnRef>(prev, 'columns').map(({ item, path }) => ({ item: { fieldId: item.fieldId }, path }))
  const rows = prevDimensions.length > 0 ? prevDimensions.slice(0, MAX_ROWS) : detailColumns.slice(0, 1)
  detailColumns.filter((c) => !rows.includes(c)).forEach(({ path }) => dropped.push(path))

  const dimensions = rows.map(({ item }) => item)
  const series = take([...items<Dimension>(prev, 'series'), ...prevDimensions.slice(MAX_ROWS)], MAX_COLUMNS)
  const measures = take(items<Measure>(prev, 'measures'), MAX_MEASURES)

  const sortable = new Set([...dimensions, ...series].map((d) => d.fieldId))
  const sorts: Sort[] = []
  for (const { item, path } of items<Sort>(prev, 'sorts')) {
    // `delete` is false for a dimension that is not kept or already has its sort.
    if (item.aggregation === undefined && sortable.delete(item.fieldId)) sorts.push(item)
    else dropped.push(path)
  }

  const spec: PivotChartSpec = {
    specVersion: prev.specVersion,
    datasetId: prev.datasetId,
    chartType: 'PIVOT',
    dimensions,
    series,
    measures,
    filters: prev.filters ?? [],
    sorts,
    options: { ...PIVOT_DEFAULTS },
  }
  return { spec: structuredClone(spec), dropped }
}
