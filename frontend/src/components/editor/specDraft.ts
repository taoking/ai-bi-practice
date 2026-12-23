// The chart editor's spec draft (PRD US-48, US-50, #146): pure helpers over an immutable
// `ChartSpec`, so the editor page and the config panel stay thin and this is unit-tested.
// Chart types are reached only through the registry (US-41): no per-type branches here.
import type { Aggregation, ChartSpec, DatasetField, Sort, TimeGrain } from '../../api/types'
import {
  chartTypes,
  type ChannelDef,
  type ChartTypeRegistry,
  type StyleOptionDef,
  type StyleOptionValue,
} from '../../charts/index'
import {
  sortMatchesSelection,
  sortRuleOf,
  SPEC_VERSION,
  supportsSorts,
  type ChannelKey,
  type TableMode,
} from '../../spec/rules'
import type { SpecIssue } from '../../spec/validate'
import {
  AGGREGATION_LABELS,
  itemsOf,
  TIME_GRAIN_LABELS,
  ZONE_LABELS,
  type FieldZoneValue,
  type ZoneDef,
  type ZoneItem,
} from './fieldZoneState'

export const MODE_LABELS: Readonly<Record<TableMode, string>> = {
  DETAIL: '明细',
  AGGREGATE: '汇总',
}

/** The spec as a plain object, to read and write properties that only some chart types have. */
type Loose = Record<string, unknown>
const loose = (spec: ChartSpec): Loose => spec as unknown as Loose

/** `mode` of a spec whose type has modes (the table); `undefined` otherwise. */
export function specMode(spec: ChartSpec): TableMode | undefined {
  return loose(spec).mode as TableMode | undefined
}

/**
 * A new chart on a dataset: the first type of the registry (the type picker's first, US-50),
 * with its channels empty, no filters, its first mode if it has modes, and its default options.
 */
export function newSpec(datasetId: number, registry: ChartTypeRegistry = chartTypes): ChartSpec {
  const first = registry.list()[0]
  if (!first) throw new Error('没有注册任何图表类型')
  const spec: Loose = {
    specVersion: SPEC_VERSION,
    datasetId,
    chartType: first.type,
  }
  const modes = registry.modes(first.type)
  if (modes.length > 0) spec.mode = modes[0]
  for (const c of first.channels) spec[c.key] = []
  spec.filters = []
  spec.options = first.defaultOptions()
  return spec as unknown as ChartSpec
}

/** The spec type's channels in the spec's mode (all of them for types without modes). */
export function visibleChannels(spec: ChartSpec, registry: ChartTypeRegistry = chartTypes): readonly ChannelDef[] {
  const mode = specMode(spec)
  return registry.get(spec.chartType).channels.filter((c) => !c.modes || (mode !== undefined && c.modes.includes(mode)))
}

/** The field zone's zones for the spec: its visible channels, then "筛选". */
export function zonesOf(spec: ChartSpec, registry: ChartTypeRegistry = chartTypes): ZoneDef[] {
  return [
    ...visibleChannels(spec, registry).map((c) => ({ key: c.key, label: c.label })),
    { key: 'filters', label: ZONE_LABELS.filters },
  ]
}

/** The field zone's value of the spec (`series`, `columns` only when the spec has them). */
export function zoneValueOf(spec: ChartSpec): FieldZoneValue {
  const s = loose(spec) as Partial<FieldZoneValue>
  const value: FieldZoneValue = {
    dimensions: s.dimensions ?? [],
    measures: s.measures ?? [],
    filters: s.filters ?? [],
  }
  if (s.series) value.series = s.series
  if (s.columns) value.columns = s.columns
  return value
}

/**
 * Drops sort keys that no longer match a selected item (R12) and reports their paths (`sorts[i]`)
 * in `spec` so the editor can tell the user what was removed (#146 review) via `describeDropped`.
 */
export function pruneSortsWithDropped(spec: ChartSpec): { spec: ChartSpec; dropped: string[] } {
  const s = loose(spec)
  if (!Array.isArray(s.sorts)) return { spec, dropped: [] }
  const kept: Sort[] = []
  const dropped: string[] = []
  ;(s.sorts as Sort[]).forEach((sort, i) => {
    if (sortMatchesSelection(spec, sort)) kept.push(sort)
    else dropped.push(`sorts[${i}]`)
  })
  if (dropped.length === 0) return { spec, dropped }
  return { spec: { ...s, sorts: kept } as unknown as ChartSpec, dropped }
}

/** Drops sort keys that no longer match a selected item (R12). The spec itself when none. */
export function pruneSorts(spec: ChartSpec): ChartSpec {
  return pruneSortsWithDropped(spec).spec
}

/**
 * Applies the field zone's lists of `zones` from `value` and drops sorts left without the item
 * they sort by (R12), returning their `sorts[i]` paths in `spec` so the caller can notify the user
 * instead of discarding them silently (#146 review).
 */
export function applyZoneValue(
  spec: ChartSpec,
  value: FieldZoneValue,
  zones: readonly ZoneDef[],
): { spec: ChartSpec; dropped: string[] } {
  const next: Loose = { ...loose(spec) }
  for (const z of zones) next[z.key] = itemsOf(value, z.key)
  return pruneSortsWithDropped(next as unknown as ChartSpec)
}

/** Convenience wrapper around `applyZoneValue` when the caller only needs the updated spec. */
export function withZoneValue(spec: ChartSpec, value: FieldZoneValue, zones: readonly ZoneDef[]): ChartSpec {
  return applyZoneValue(spec, value, zones).spec
}

export interface MissingChannel {
  /** Channel key (`dimensions`, `measures`, `columns`, ...), matching `SpecIssue.path`. */
  path: ChannelKey
  /** Human-readable message using the chart type's channel label. */
  message: string
}

/**
 * Channels short of what the chart type requires, in the type's own words (e.g.
 * `「X 轴」还需要 1 个字段`). When every visible channel has `min === 0` (the aggregate table)
 * and none of them has any field, reports that at least one of them is needed.
 */
export function missingChannelEntries(spec: ChartSpec, registry: ChartTypeRegistry = chartTypes): MissingChannel[] {
  const s = loose(spec)
  const visible = visibleChannels(spec, registry)
  const count = (key: ChannelKey) => (Array.isArray(s[key]) ? (s[key] as unknown[]).length : 0)
  const missing = visible.flatMap<MissingChannel>((c) => {
    const n = count(c.key)
    return n < c.min ? [{ path: c.key, message: `「${c.label}」还需要 ${c.min - n} 个字段` }] : []
  })
  if (missing.length > 0) return missing
  if (visible.length > 0 && visible.every((c) => c.min === 0) && visible.every((c) => count(c.key) === 0)) {
    const names = visible.map((c) => `「${c.label}」`).join('或')
    return [{ path: visible[0].key, message: `至少需要 1 个${names}` }]
  }
  return []
}

/** "「X 轴」还需要 1 个字段" for each visible channel short of what the chart type requires. */
export function missingChannels(spec: ChartSpec, registry: ChartTypeRegistry = chartTypes): string[] {
  return missingChannelEntries(spec, registry).map((m) => m.message)
}

/**
 * User-facing reasons why `spec` cannot be saved or previewed, each stated once and in the chart
 * type's own channel names:
 * - Missing channels (`missingChannelEntries`) replace the contract's generic `CHANNEL_COUNT`
 *   wording ("维度必须恰好 1 个" → "「X 轴」还需要 1 个字段") instead of saying the same thing twice.
 * - A channel exceeding its maximum also uses the channel's label ("「X 轴」最多 1 个字段").
 * - Other issues keep their messages, deduplicated.
 */
export function specReasonMessages(
  spec: ChartSpec,
  issues: readonly SpecIssue[],
  registry: ChartTypeRegistry = chartTypes,
): string[] {
  const missing = missingChannelEntries(spec, registry)
  const missingPaths = new Set<string>(missing.map((m) => m.path))
  const visibleByKey = new Map(visibleChannels(spec, registry).map((c) => [c.key, c]))
  const s = loose(spec)
  const result: string[] = missing.map((m) => m.message)
  for (const issue of issues) {
    if (issue.reason === 'CHANNEL_COUNT') {
      if (missingPaths.has(issue.path)) continue
      const ch = visibleByKey.get(issue.path as ChannelKey)
      if (ch) {
        const n = Array.isArray(s[ch.key]) ? (s[ch.key] as unknown[]).length : 0
        if (n > ch.max) {
          result.push(`「${ch.label}」最多 ${ch.max} 个字段`)
          continue
        }
      }
    }
    result.push(issue.message)
  }
  return [...new Set(result)]
}

/**
 * Sets a single header sort on `spec`, or clears sorts when `sort` is `null`. Returns `spec`
 * unchanged when the chart type has no sorts or the spec already has that exact sort.
 */
export function withSort(spec: ChartSpec, sort: Sort | null): ChartSpec {
  if (!supportsSorts(spec.chartType)) return spec
  const s = loose(spec)
  const current = (s.sorts as Sort[] | undefined) ?? []
  if (sort === null) {
    if (current.length === 0) return spec
    return { ...s, sorts: [] } as unknown as ChartSpec
  }
  if (
    current.length === 1 &&
    current[0].fieldId === sort.fieldId &&
    current[0].aggregation === sort.aggregation &&
    current[0].direction === sort.direction
  ) {
    return spec
  }
  return { ...s, sorts: [sort] } as unknown as ChartSpec
}

/** Stable identifier for a sort key (`fieldId` or `fieldId:aggregation`). */
export function sortKeyOf(sort: Pick<Sort, 'fieldId' | 'aggregation'>): string {
  return sort.aggregation ? `${sort.fieldId}:${sort.aggregation}` : String(sort.fieldId)
}

export interface SortCandidate {
  key: string
  fieldId: number
  aggregation?: Aggregation
  label: string
  /** Measures default to DESC, dimensions / detail columns to ASC when newly added. */
  defaultDirection: 'ASC' | 'DESC'
}

/**
 * Sortable items currently selected in `spec` (US-52, R12, R19):
 * - DETAIL mode: non-UNKNOWN `columns` (UNKNOWN columns cannot be sorted and are omitted).
 * - Other sortable types: `dimensions`, `series`, and `measures` (by fieldId + aggregation). Pivot
 *   tables cannot be sorted by a measure (US-53).
 */
export function sortCandidates(spec: ChartSpec, fields: readonly DatasetField[]): SortCandidate[] {
  const rule = sortRuleOf(spec.chartType)
  if (!rule) return []
  const byId = new Map(fields.map((f) => [f.id, f]))
  const nameOf = (fieldId: number) => byId.get(fieldId)?.displayName ?? `字段 ${fieldId}`
  const s = loose(spec)
  const out: SortCandidate[] = []
  const seen = new Set<string>()
  const push = (candidate: SortCandidate) => {
    if (seen.has(candidate.key)) return
    seen.add(candidate.key)
    out.push(candidate)
  }

  if (specMode(spec) === 'DETAIL') {
    const columns = (s.columns as { fieldId: number }[] | undefined) ?? []
    for (const col of columns) {
      if (byId.get(col.fieldId)?.dataType === 'UNKNOWN') continue
      push({ key: String(col.fieldId), fieldId: col.fieldId, label: nameOf(col.fieldId), defaultDirection: 'ASC' })
    }
    return out
  }

  for (const key of ['dimensions', 'series'] as const) {
    const list = (s[key] as { fieldId: number; timeGrain?: TimeGrain }[] | undefined) ?? []
    for (const dim of list) {
      const grain = dim.timeGrain ? `（${TIME_GRAIN_LABELS[dim.timeGrain]}）` : ''
      push({
        key: String(dim.fieldId),
        fieldId: dim.fieldId,
        label: `${nameOf(dim.fieldId)}${grain}`,
        defaultDirection: 'ASC',
      })
    }
  }

  if (rule.directionOnly) return out

  const measures = (s.measures as { fieldId: number; aggregation: Aggregation }[] | undefined) ?? []
  for (const m of measures) {
    push({
      key: sortKeyOf(m),
      fieldId: m.fieldId,
      aggregation: m.aggregation,
      label: `${nameOf(m.fieldId)}（${AGGREGATION_LABELS[m.aggregation]}）`,
      defaultDirection: 'DESC',
    })
  }
  return out
}

/** Replaces `spec.sorts` (no-op for chart types without `sorts`). */
export function withSorts(spec: ChartSpec, sorts: Sort[]): ChartSpec {
  if (!supportsSorts(spec.chartType)) return spec
  return { ...loose(spec), sorts } as unknown as ChartSpec
}

/** Sets `spec.limit`, or removes it when `null` / `undefined` (restores chart-type default). */
export function withLimit(spec: ChartSpec, limit: number | null | undefined): ChartSpec {
  const next: Loose = { ...loose(spec) }
  if (limit === null || limit === undefined) {
    if (!('limit' in next)) return spec
    delete next.limit
    return next as unknown as ChartSpec
  }
  if (next.limit === limit) return spec
  next.limit = limit
  return next as unknown as ChartSpec
}

const DROPPED_PATH = /^(columns|dimensions|series|measures|filters|sorts)\[(\d+)\]$/

/**
 * What a `dropped` path of `migrateFrom` / `switchMode` was in `prev`, for the user: e.g.
 * `度量「金额（求和）」`, `系列「下单日期（按月）」`, `排序「金额（求和）」`. Channel names are those of
 * `prev`'s type ("X 轴", "列", ...).
 */
export function describeDropped(
  prev: ChartSpec,
  path: string,
  fields: readonly DatasetField[],
  registry: ChartTypeRegistry = chartTypes,
): string {
  const m = DROPPED_PATH.exec(path)
  const key = m?.[1]
  const item = m ? ((loose(prev)[m[1]] as ZoneItem[] | Sort[] | undefined)?.[Number(m[2])] ?? null) : null
  if (!key || !item) return path
  const field = fields.find((f) => f.id === item.fieldId)
  const name = field?.displayName ?? `字段 ${item.fieldId}`
  const { aggregation, timeGrain } = item as { aggregation?: Aggregation; timeGrain?: TimeGrain }
  const detail = aggregation ? AGGREGATION_LABELS[aggregation] : timeGrain ? TIME_GRAIN_LABELS[timeGrain] : null
  const what = `「${name}${detail ? `（${detail}）` : ''}」`
  if (key === 'sorts') return `排序${what}`
  const channel = registry.has(prev.chartType)
    ? registry.get(prev.chartType).channels.find((c) => c.key === key)
    : undefined
  const label = channel?.label ?? ZONE_LABELS[key as keyof typeof ZONE_LABELS]
  return `${label}${what}`
}

/** The value a style option has in the spec: set there, or else the type's default (`null` if none). */
export function optionValue(
  spec: ChartSpec,
  key: string,
  registry: ChartTypeRegistry = chartTypes,
): StyleOptionValue {
  const set = (spec.options as Loose | undefined)?.[key]
  if (set !== undefined) return set as StyleOptionValue
  const fallback = (registry.get(spec.chartType).defaultOptions() as Loose)[key]
  return fallback === undefined ? null : (fallback as StyleOptionValue)
}

/** Whether the config panel shows the option now (`shownWhen`). */
export function isOptionShown(spec: ChartSpec, def: StyleOptionDef, registry: ChartTypeRegistry = chartTypes): boolean {
  return !def.shownWhen || optionValue(spec, def.shownWhen.key, registry) === def.shownWhen.value
}

/** The spec with style option `key` set to `value`. */
export function withOption(spec: ChartSpec, key: string, value: StyleOptionValue): ChartSpec {
  return { ...loose(spec), options: { ...(spec.options as Loose | undefined), [key]: value } } as unknown as ChartSpec
}
