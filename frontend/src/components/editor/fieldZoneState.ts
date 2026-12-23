// State and rules of the chart editor's field zone (PRD US-48): the channels (detail columns,
// dimensions, series, measures) and filters of a spec, edited by dragging dataset fields into zones
// or through the field menu. Which channels a chart has comes from the registry (`ChannelDef`); the
// editor passes them in as zones (#146), and without them the zones are 维度、度量、筛选 (#102).
// Pure functions over an immutable value, so FieldZone.vue stays thin and this is unit-tested.
// Rules come from the contract tables (spec/rules.ts); the spec check runs through the chart type
// registry (`chartTypes.validate`), never spec/validate.ts directly.
import type {
  Aggregation,
  ChartType,
  ColumnRef,
  DatasetField,
  DataType,
  Dimension,
  Filter,
  FilterOperator,
  Measure,
  ScalarValue,
  TimeGrain,
} from '../../api/types'
import { withFilterOperator, withFilterValues } from './filterState'
import type { ChartTypeRegistry } from '../../charts/index'
import {
  AGGREGATIONS_BY_TYPE,
  OPERATORS_BY_TYPE,
  SPEC_VERSION,
  TIME_GRAIN_TYPES,
  TIME_GRAINS,
  type ChannelKey,
} from '../../spec/rules'
import type { SpecIssue } from '../../spec/validate'

/** A channel of the spec (`ChannelKey`), or the filters. */
export type ZoneKey = ChannelKey | 'filters'

/** The zones without a chart type's channels (#102): 维度、度量、筛选. */
export const ZONE_KEYS: readonly ZoneKey[] = ['dimensions', 'measures', 'filters']

/** Default zone names; a chart type's `ChannelDef.label` (e.g. "X 轴") replaces them. */
export const ZONE_LABELS: Readonly<Record<ZoneKey, string>> = {
  columns: '列',
  dimensions: '维度',
  series: '系列',
  measures: '度量',
  filters: '筛选',
}

/** A zone as the field zone shows it. */
export interface ZoneDef {
  key: ZoneKey
  label: string
}

export const DEFAULT_ZONES: readonly ZoneDef[] = ZONE_KEYS.map((key) => ({ key, label: ZONE_LABELS[key] }))

/**
 * What the field zone edits: the channel and filter parts of a chart spec. `series` and `columns`
 * are there only for chart types that have them.
 */
export interface FieldZoneValue {
  columns?: ColumnRef[]
  dimensions: Dimension[]
  series?: Dimension[]
  measures: Measure[]
  filters: Filter[]
}

export type ZoneItem = ColumnRef | Dimension | Measure | Filter

/** The items of a zone (`[]` when the value has no such list). */
export function itemsOf(value: FieldZoneValue, zone: ZoneKey): readonly ZoneItem[] {
  return value[zone] ?? []
}

/** Zones whose items are dimensions (R13: one set; R7: time grains; R14: no `UNKNOWN`). */
export function isDimensionZone(zone: ZoneKey): zone is 'dimensions' | 'series' {
  return zone === 'dimensions' || zone === 'series'
}

function withItems(value: FieldZoneValue, zone: ZoneKey, items: readonly ZoneItem[]): FieldZoneValue {
  return { ...value, [zone]: items }
}

/** What is being dragged: a field from the field list, or an item already in a zone. */
export type DragSource = { kind: 'field'; fieldId: number } | { kind: 'item'; zone: ZoneKey; index: number }

/** `DataTransfer` type set on drag start (Firefox starts a drag only when some data is set). */
export const DRAG_MIME = 'application/x-bi-field'

export function emptyFieldZone(): FieldZoneValue {
  return { dimensions: [], measures: [], filters: [] }
}

// ---------- labels ----------

/** Moved to utils/format.ts (shared with the schema tree and previews, #144); re-exported here. */
export { DATA_TYPE_LABELS } from '../../utils/format'

/** Short text of the type icon in the field list. */
export const DATA_TYPE_ICONS: Readonly<Record<DataType, string>> = {
  STRING: 'Abc',
  INTEGER: '123',
  DECIMAL: '1.5',
  DATE: '日',
  DATETIME: '时',
  BOOLEAN: '是否',
  UNKNOWN: '?',
}

export const AGGREGATION_LABELS: Readonly<Record<Aggregation, string>> = {
  SUM: '求和',
  AVG: '平均值',
  MIN: '最小值',
  MAX: '最大值',
  COUNT: '计数',
  COUNT_DISTINCT: '去重计数',
}

export const TIME_GRAIN_LABELS: Readonly<Record<TimeGrain, string>> = {
  DAY: '按日',
  WEEK: '按周',
  MONTH: '按月',
  QUARTER: '按季度',
  YEAR: '按年',
}

export const OPERATOR_LABELS: Readonly<Record<FilterOperator, string>> = {
  EQ: '等于',
  NE: '不等于',
  GT: '大于',
  GTE: '大于等于',
  LT: '小于',
  LTE: '小于等于',
  BETWEEN: '介于',
  IN: '属于',
  NOT_IN: '不属于',
  CONTAINS: '包含',
  IS_NULL: '为空',
  IS_NOT_NULL: '不为空',
}

// ---------- field list ----------

export interface FieldGroups {
  dimensions: DatasetField[]
  measures: DatasetField[]
}

/**
 * Fields the list shows, by role and in `ordinal` order: hidden fields left out (US-31), and when
 * `query` is not blank only those whose display name or column name contains it (any case).
 */
export function fieldGroups(fields: readonly DatasetField[], query = ''): FieldGroups {
  const q = query.trim().toLowerCase()
  const shown = fields
    .filter((f) => !f.hidden)
    .filter((f) => !q || f.displayName.toLowerCase().includes(q) || f.columnName.toLowerCase().includes(q))
    .sort((a, b) => a.ordinal - b.ordinal)
  return {
    dimensions: shown.filter((f) => f.role === 'DIMENSION'),
    measures: shown.filter((f) => f.role === 'MEASURE'),
  }
}

// ---------- per-type choices ----------

/** Aggregations a measure on this field may use (R6). */
export function aggregationsFor(field: Pick<DatasetField, 'dataType'>): readonly Aggregation[] {
  return AGGREGATIONS_BY_TYPE[field.dataType]
}

/** Time grains a dimension on this field may use (R7); empty for non-date fields. */
export function timeGrainsFor(field: Pick<DatasetField, 'dataType'>): readonly TimeGrain[] {
  return TIME_GRAIN_TYPES.includes(field.dataType) ? TIME_GRAINS : []
}

/** Filter operators this field allows (R8). */
export function operatorsFor(field: Pick<DatasetField, 'dataType'>): readonly FilterOperator[] {
  return OPERATORS_BY_TYPE[field.dataType]
}

// ---------- editing ----------

export type EditResult = { ok: true; value: FieldZoneValue } | { ok: false; reason: string }

/**
 * Adds `field` to `zone`, before position `index` (default: at the end).
 *
 * - Dimensions and series: once per field across both (R13); not for `UNKNOWN` fields (R14). A
 *   measure-role field is fine.
 * - Detail columns: once per field (R13); `UNKNOWN` fields too (R14 allows them only here).
 * - Measures: a dimension-role field gets `COUNT_DISTINCT`, a measure-role field its default
 *   aggregation; when that field already has a measure with it, the next allowed aggregation it
 *   does not have yet (R13 forbids the same field + aggregation twice).
 * - Filters: the first operator the type allows, no values yet (filled in by the filter editor,
 *   US-52). The same field may be filtered more than once (e.g. `GTE` and `LTE`).
 *
 * `zones` are the zones shown, to name them in the reason as the user sees them.
 */
export function addField(
  value: FieldZoneValue,
  field: DatasetField,
  zone: ZoneKey,
  index?: number,
  zones: readonly ZoneDef[] = DEFAULT_ZONES,
): EditResult {
  const labelOf = (key: ZoneKey) => zones.find((z) => z.key === key)?.label ?? ZONE_LABELS[key]
  const item = newItem(value, field, zone, labelOf)
  if (typeof item === 'string') return { ok: false, reason: item }
  return { ok: true, value: withItems(value, zone, insertAt(itemsOf(value, zone), item, index)) }
}

function newItem(
  value: FieldZoneValue,
  field: DatasetField,
  zone: ZoneKey,
  labelOf: (key: ZoneKey) => string,
): ZoneItem | string {
  const name = `「${field.displayName}」`
  switch (zone) {
    case 'dimensions':
    case 'series': {
      if (field.dataType === 'UNKNOWN') return `${name}是未知类型，不能作为维度`
      const taken = (['dimensions', 'series'] as const).find((z) =>
        itemsOf(value, z).some((d) => d.fieldId === field.id),
      )
      if (taken) return `${name}已在「${labelOf(taken)}」区`
      return { fieldId: field.id }
    }
    case 'columns':
      if (itemsOf(value, 'columns').some((c) => c.fieldId === field.id)) return `${name}已在「${labelOf('columns')}」区`
      return { fieldId: field.id }
    case 'measures': {
      const allowed = aggregationsFor(field)
      if (allowed.length === 0) return `${name}是未知类型，不能作为度量`
      const preferred: Aggregation | null =
        field.role === 'DIMENSION' ? 'COUNT_DISTINCT' : field.defaultAggregation ?? null
      const used = new Set(value.measures.filter((m) => m.fieldId === field.id).map((m) => m.aggregation))
      const candidates = preferred && allowed.includes(preferred) ? [preferred, ...allowed] : allowed
      const aggregation = candidates.find((a) => !used.has(a))
      if (!aggregation) return `${name}的每种聚合方式都已在「${labelOf('measures')}」区`
      return { fieldId: field.id, aggregation }
    }
    case 'filters': {
      const operator = operatorsFor(field)[0]
      if (!operator) return `${name}是未知类型，不能用来筛选`
      return { fieldId: field.id, operator, values: [] }
    }
  }
}

function insertAt<T>(list: readonly T[], item: T, index?: number): T[] {
  const at = index === undefined ? list.length : Math.max(0, Math.min(index, list.length))
  return [...list.slice(0, at), item, ...list.slice(at)]
}

export function removeItem(value: FieldZoneValue, zone: ZoneKey, index: number): FieldZoneValue {
  return withItems(value, zone, itemsOf(value, zone).filter((_, i) => i !== index))
}

/**
 * Moves item `from` of `zone` so it lands before the item now at `before` (`before` = length:
 * to the end). Out-of-range positions are clamped; a no-op returns `value` itself.
 */
export function moveItem(value: FieldZoneValue, zone: ZoneKey, from: number, before: number): FieldZoneValue {
  const list = itemsOf(value, zone)
  if (from < 0 || from >= list.length) return value
  const target = Math.max(0, Math.min(before, list.length))
  const to = target > from ? target - 1 : target
  if (to === from) return value
  const rest = list.filter((_, i) => i !== from)
  return withItems(value, zone, [...rest.slice(0, to), list[from], ...rest.slice(to)])
}

/**
 * Moves item `from` of zone `source` into zone `target` (before position `before`), turning it into
 * that zone's kind of item as `addField` does. Fails, leaving both zones alone, when `addField` would.
 */
export function moveBetweenZones(
  value: FieldZoneValue,
  source: ZoneKey,
  from: number,
  target: ZoneKey,
  before: number | undefined,
  field: DatasetField,
  zones: readonly ZoneDef[] = DEFAULT_ZONES,
): EditResult {
  if (source === target) {
    return { ok: true, value: moveItem(value, source, from, before ?? itemsOf(value, source).length) }
  }
  const removed = removeItem(value, source, from)
  return addField(removed, field, target, before, zones)
}

export function setAggregation(value: FieldZoneValue, index: number, aggregation: Aggregation): FieldZoneValue {
  return {
    ...value,
    measures: value.measures.map((m, i) => (i === index ? { ...m, aggregation } : m)),
  }
}

/** Sets or (with `null`) clears the time grain of item `index` of a dimension zone (dimensions by default). */
export function setTimeGrain(
  value: FieldZoneValue,
  index: number,
  timeGrain: TimeGrain | null,
  zone: 'dimensions' | 'series' = 'dimensions',
): FieldZoneValue {
  return withItems(
    value,
    zone,
    (value[zone] ?? []).map((d, i) => {
      if (i !== index) return d
      return timeGrain ? { ...d, timeGrain } : { fieldId: d.fieldId }
    }),
  )
}

/** Changes the operator of filter `index`, adjusting its values to the new operator's shape (US-52). */
export function setFilterOperator(
  value: FieldZoneValue,
  index: number,
  operator: FilterOperator,
): FieldZoneValue {
  return {
    ...value,
    filters: value.filters.map((f, i) => (i === index ? withFilterOperator(f, operator) : f)),
  }
}

/** Replaces the values of filter `index` (US-52). */
export function setFilterValues(
  value: FieldZoneValue,
  index: number,
  values: ScalarValue[],
): FieldZoneValue {
  return {
    ...value,
    filters: value.filters.map((f, i) => (i === index ? withFilterValues(f, values) : f)),
  }
}

// ---------- validation ----------

export interface FieldZoneContext {
  registry: ChartTypeRegistry
  chartType: ChartType
  datasetId: number
  /** All fields of the dataset, hidden ones included (a spec may reference them, US-31). */
  fields: readonly DatasetField[]
  /** The rest of the spec (e.g. `mode`, `sorts`, `limit`), so the check sees the whole spec. */
  specRest?: Readonly<Record<string, unknown>>
  maxRows?: number
}

/** The spec the field zone's value belongs to (lists the value does not have are left out). */
export function buildSpec(value: FieldZoneValue, ctx: FieldZoneContext): Record<string, unknown> {
  const lists = Object.fromEntries(Object.entries(value).filter(([, list]) => list !== undefined))
  return {
    ...ctx.specRest,
    specVersion: SPEC_VERSION,
    chartType: ctx.chartType,
    datasetId: ctx.datasetId,
    ...lists,
  }
}

/** Checks the spec with the field zone's value through the registry (contract rules + the type's own). */
export function validateFieldZone(value: FieldZoneValue, ctx: FieldZoneContext): SpecIssue[] {
  return ctx.registry.validate(buildSpec(value, ctx), {
    fieldsOf: (id) => (id === ctx.datasetId ? ctx.fields : undefined),
    maxRows: ctx.maxRows,
  })
}

export interface PlacedIssues {
  /** Issues about a zone as a whole, e.g. `measures` (count). */
  zones: Record<ZoneKey, SpecIssue[]>
  /** Issues about one item, by zone and index, e.g. `measures[0].aggregation`. */
  items: Record<ZoneKey, Map<number, SpecIssue[]>>
  /** Everything else (`chartType`, `datasetId`, `sorts[0]`, ...). */
  other: SpecIssue[]
}

const ISSUE_PATH = /^(columns|dimensions|series|measures|filters)(?:\[(\d+)\])?(?:[.[]|$)/

/** Sorts issues by where the field zone shows them. */
export function placeIssues(issues: readonly SpecIssue[]): PlacedIssues {
  const placed: PlacedIssues = {
    zones: { columns: [], dimensions: [], series: [], measures: [], filters: [] },
    items: { columns: new Map(), dimensions: new Map(), series: new Map(), measures: new Map(), filters: new Map() },
    other: [],
  }
  for (const issue of issues) {
    const m = ISSUE_PATH.exec(issue.path)
    if (!m) {
      placed.other.push(issue)
      continue
    }
    const zone = m[1] as ZoneKey
    if (m[2] === undefined) {
      placed.zones[zone].push(issue)
      continue
    }
    const index = Number(m[2])
    const list = placed.items[zone].get(index) ?? []
    list.push(issue)
    placed.items[zone].set(index, list)
  }
  return placed
}
