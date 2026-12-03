// Switching another chart type to a KPI card (US-50 "切换类型").
// - From a KPI card: kept as it is.
// - Otherwise: the first measure stays; other measures, dimensions, series, detail columns and
//   sorts (a KPI card has none) are listed in `dropped`. Filters and an explicit `limit` carry
//   over; style options do not, and are not reported.
import type { ChartSpec, KpiChartSpec, Measure } from '../../api/types'
import { CHANNEL_LIMITS } from '../../spec/rules'

const MAX_MEASURES = CHANNEL_LIMITS.KPI.measures?.max ?? 1

/** An optional list of any spec type; `[]` when that type has none. */
function list<T>(spec: ChartSpec, key: 'dimensions' | 'series' | 'columns' | 'measures' | 'sorts'): T[] {
  return (spec as Partial<Record<typeof key, T[]>>)[key] ?? []
}

export const KPI_DEFAULTS: NonNullable<KpiChartSpec['options']> = { target: null }

export function migrateToKpi(prev: ChartSpec): { spec: KpiChartSpec; dropped: string[] } {
  if (prev.chartType === 'KPI') return { spec: structuredClone(prev), dropped: [] }

  const dropped: string[] = []
  const measures = list<Measure>(prev, 'measures')
  measures.slice(MAX_MEASURES).forEach((_, i) => dropped.push(`measures[${MAX_MEASURES + i}]`))
  for (const key of ['dimensions', 'series', 'columns', 'sorts'] as const) {
    list(prev, key).forEach((_, i) => dropped.push(`${key}[${i}]`))
  }

  const spec: KpiChartSpec = {
    specVersion: prev.specVersion,
    datasetId: prev.datasetId,
    chartType: 'KPI',
    measures: structuredClone(measures.slice(0, MAX_MEASURES)),
    filters: structuredClone(prev.filters ?? []),
    options: { ...KPI_DEFAULTS },
  }
  if (prev.limit !== undefined) spec.limit = prev.limit
  return { spec, dropped }
}
