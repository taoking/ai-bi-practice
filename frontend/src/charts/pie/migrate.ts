// Switching another chart type to a pie / donut chart (US-50 "切换类型").
// - From a pie chart: kept as it is.
// - Otherwise: keeps the first dimension (or the first detail column of a table when there is no
//   dimension) and the first measure. Extra dimensions / columns / measures, series and sorts (a
//   pie chart has none) are listed in `dropped`. Filters carry over. `limit` goes back to the pie
//   default (50, US-25) and style options are not carried; neither is reported.
import type { ChartSpec, ColumnRef, Dimension, Measure, PieChartSpec } from '../../api/types'
import { CHANNEL_LIMITS } from '../../spec/rules'
import { PIE_DEFAULTS } from './render'

const MAX_DIMENSIONS = CHANNEL_LIMITS.PIE.dimensions?.max ?? 1
const MAX_MEASURES = CHANNEL_LIMITS.PIE.measures?.max ?? 1

interface Item<T> {
  item: T
  path: string
}

function items<T>(spec: ChartSpec, key: 'dimensions' | 'series' | 'measures' | 'columns' | 'sorts'): Item<T>[] {
  const value = (spec as Partial<Record<typeof key, T[]>>)[key] ?? []
  return value.map((item, i) => ({ item, path: `${key}[${i}]` }))
}

export function migrateToPie(prev: ChartSpec): { spec: PieChartSpec; dropped: string[] } {
  if (prev.chartType === 'PIE') return { spec: structuredClone(prev), dropped: [] }

  const dropped: string[] = []
  const dimCandidates: Item<Dimension>[] = [
    ...items<Dimension>(prev, 'dimensions'),
    ...items<ColumnRef>(prev, 'columns').map(({ item, path }) => ({ item: { fieldId: item.fieldId }, path })),
  ]
  const keptDimensions = dimCandidates.slice(0, MAX_DIMENSIONS)
  dimCandidates.slice(keptDimensions.length).forEach(({ path }) => dropped.push(path))

  items<Dimension>(prev, 'series').forEach(({ path }) => dropped.push(path))

  const measureItems = items<Measure>(prev, 'measures')
  const keptMeasures = measureItems.slice(0, MAX_MEASURES)
  measureItems.slice(keptMeasures.length).forEach(({ path }) => dropped.push(path))

  items(prev, 'sorts').forEach(({ path }) => dropped.push(path))

  const spec: PieChartSpec = {
    specVersion: prev.specVersion,
    datasetId: prev.datasetId,
    chartType: 'PIE',
    dimensions: structuredClone(keptDimensions.map(({ item }) => item)),
    measures: structuredClone(keptMeasures.map(({ item }) => item)),
    filters: structuredClone(prev.filters ?? []),
    options: { ...PIE_DEFAULTS },
  }
  return { spec, dropped }
}
