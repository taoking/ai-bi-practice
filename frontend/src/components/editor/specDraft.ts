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
import { SPEC_VERSION, type TableMode } from '../../spec/rules'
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
 * The spec with the field zone's lists of `zones` taken from `value`. Sorts left without the item
 * they sort by (R12) are removed, as the editor has no sort editor yet (#148) and they would block
 * saving with nothing the user could do about them.
 */
export function withZoneValue(spec: ChartSpec, value: FieldZoneValue, zones: readonly ZoneDef[]): ChartSpec {
  const next: Loose = { ...loose(spec) }
  for (const z of zones) next[z.key] = itemsOf(value, z.key)
  return pruneSorts(next as unknown as ChartSpec)
}

/** Drops sort keys that no longer match a selected item (R12). The spec itself when none. */
export function pruneSorts(spec: ChartSpec): ChartSpec {
  const s = loose(spec)
  if (!Array.isArray(s.sorts)) return spec
  const list = (key: string) => (s[key] as { fieldId: number; aggregation?: string }[] | undefined) ?? []
  const keep = (sort: Sort): boolean => {
    if (specMode(spec) === 'DETAIL') {
      return sort.aggregation === undefined && list('columns').some((c) => c.fieldId === sort.fieldId)
    }
    if (sort.aggregation !== undefined) {
      return list('measures').some((m) => m.fieldId === sort.fieldId && m.aggregation === sort.aggregation)
    }
    return [...list('dimensions'), ...list('series')].some((d) => d.fieldId === sort.fieldId)
  }
  const sorts = (s.sorts as Sort[]).filter(keep)
  if (sorts.length === s.sorts.length) return spec
  return { ...s, sorts } as unknown as ChartSpec
}

/** "「X 轴」还需要 1 个字段" for each visible channel with fewer fields than its minimum. */
export function missingChannels(spec: ChartSpec, registry: ChartTypeRegistry = chartTypes): string[] {
  const s = loose(spec)
  return visibleChannels(spec, registry).flatMap((c) => {
    const n = Array.isArray(s[c.key]) ? (s[c.key] as unknown[]).length : 0
    return n < c.min ? [`「${c.label}」还需要 ${c.min - n} 个字段`] : []
  })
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
