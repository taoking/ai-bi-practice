// Switching another chart type to a bar or line chart (US-50 "切换类型"); both have the same
// channels (R5: X dimension 1, measures 1～5, series 0～1, R16: one measure with a series).
// - X axis: the first dimension, or else the first detail column of a table.
// - Series: the previous series; or else a table's second dimension, when at most one measure
//   comes along (R16), so a two-dimension summary table keeps its breakdown.
// - Measures: in order, up to 5 (1 with a series).
// - Everything else of those channels, and sorts on what was not kept, is listed in `dropped`.
// - Filters and an explicit `limit` carry over. Style options do not, except `showLegend` between
//   bar and line (same meaning); they are not reported.
import type { BarChartSpec, ChartSpec, ColumnRef, Dimension, LineChartSpec, Measure, Sort } from '../../api/types'
import { CHANNEL_LIMITS } from '../../spec/rules'

type CartesianSpec = BarChartSpec | LineChartSpec

/** The channel fields, filters, sorts and limit a bar / line spec gets from `prev`. */
export interface CartesianFields {
  dimensions: Dimension[]
  series: Dimension[]
  measures: Measure[]
  sorts: Sort[]
  filters: NonNullable<ChartSpec['filters']>
  limit?: number
  /** `showLegend` of a previous bar / line chart. */
  showLegend?: boolean
}

interface Item<T> {
  item: T
  path: string
}

/** An optional field list of any spec type, with each item's path; `[]` when that type has none. */
function items<T>(spec: ChartSpec, key: 'dimensions' | 'series' | 'measures' | 'columns'): Item<T>[] {
  const value = (spec as Partial<Record<typeof key, T[]>>)[key] ?? []
  return value.map((item, i) => ({ item, path: `${key}[${i}]` }))
}

/** Same channel table for BAR and LINE (channels.spec.ts checks both modules against it). */
const LIMITS = CHANNEL_LIMITS.BAR

export function migrateToCartesian(prev: ChartSpec): { fields: CartesianFields; dropped: string[] } {
  const dropped: string[] = []

  const xCandidates: Item<Dimension>[] = [
    ...items<Dimension>(prev, 'dimensions'),
    ...items<ColumnRef>(prev, 'columns').map(({ item, path }) => ({ item: { fieldId: item.fieldId }, path })),
  ]
  const prevSeries = items<Dimension>(prev, 'series')
  const measureItems = items<Measure>(prev, 'measures')

  const x = xCandidates.slice(0, LIMITS.dimensions?.max ?? 1)
  let rest = xCandidates.slice(x.length)
  let series: Item<Dimension>[] = prevSeries.slice(0, LIMITS.series?.max ?? 1)
  prevSeries.slice(series.length).forEach(({ path }) => dropped.push(path))
  // A summary table's second dimension becomes the series when that keeps R16.
  if (series.length === 0 && rest.length > 0 && rest[0].path.startsWith('dimensions') && measureItems.length <= 1) {
    series = [rest[0]]
    rest = rest.slice(1)
  }
  rest.forEach(({ path }) => dropped.push(path))

  const maxMeasures = series.length > 0 ? 1 : (LIMITS.measures?.max ?? 5)
  const measures = measureItems.slice(0, maxMeasures)
  measureItems.slice(measures.length).forEach(({ path }) => dropped.push(path))

  const kept = {
    dimensions: x.map(({ item }) => item),
    series: series.map(({ item }) => item),
    measures: measures.map(({ item }) => item),
  }
  const keeps = (s: Sort) =>
    s.aggregation === undefined
      ? [...kept.dimensions, ...kept.series].some((d) => d.fieldId === s.fieldId)
      : kept.measures.some((m) => m.fieldId === s.fieldId && m.aggregation === s.aggregation)
  const sorts: Sort[] = []
  ;((prev as { sorts?: Sort[] }).sorts ?? []).forEach((s, i) => {
    if (keeps(s)) sorts.push(s)
    else dropped.push(`sorts[${i}]`)
  })

  const fields: CartesianFields = structuredClone({
    ...kept,
    sorts,
    filters: prev.filters ?? [],
  })
  if (prev.limit !== undefined) fields.limit = prev.limit
  const legend = (prev.options as { showLegend?: unknown } | undefined)?.showLegend
  if (typeof legend === 'boolean') fields.showLegend = legend
  return { fields, dropped }
}

/** `prev` itself (a copy) when it already has the target type. */
export function sameType<S extends CartesianSpec>(prev: ChartSpec, type: S['chartType']): S | null {
  return prev.chartType === type ? (structuredClone(prev) as S) : null
}
