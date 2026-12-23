// Contract tables for chart specs (openapi.yaml `ChartSpec` R1～R19, PRD US-40).
// Data only: spec/validate.ts applies them; chart type modules (charts/*) reuse the channel limits.
// Keep in step with openapi.yaml; when a rule changes there, change the samples first (架构 §5.3).
import type {
  Aggregation,
  ChartType,
  ColumnRef,
  DataType,
  Dimension,
  FilterOperator,
  Measure,
  Sort,
  TimeGrain,
} from '../api/types'

export const SPEC_VERSION = 1

/**
 * Types a spec may use now, when the caller of `checkSpec` does not say. `PIVOT` is in the contract
 * and in the tables below but not open yet (#434): like the backend, `validate.ts` reports it as
 * `chartType` / `INVALID_STRUCTURE` until it is added here, together with registering it (#440).
 */
export const CHART_TYPES: readonly ChartType[] = ['TABLE', 'BAR', 'LINE', 'KPI', 'PIE']
export const AGGREGATIONS: readonly Aggregation[] = ['SUM', 'AVG', 'MIN', 'MAX', 'COUNT', 'COUNT_DISTINCT']
export const TIME_GRAINS: readonly TimeGrain[] = ['DAY', 'WEEK', 'MONTH', 'QUARTER', 'YEAR']
export const FILTER_OPERATORS: readonly FilterOperator[] = [
  'EQ', 'NE', 'GT', 'GTE', 'LT', 'LTE', 'BETWEEN', 'IN', 'NOT_IN', 'CONTAINS', 'IS_NULL', 'IS_NOT_NULL',
]
export const SORT_DIRECTIONS = ['ASC', 'DESC'] as const
export const TABLE_MODES = ['DETAIL', 'AGGREGATE'] as const
export type TableMode = (typeof TABLE_MODES)[number]

/** R6: aggregations allowed per field type (`Aggregation`). */
export const AGGREGATIONS_BY_TYPE: Readonly<Record<DataType, readonly Aggregation[]>> = {
  INTEGER: AGGREGATIONS,
  DECIMAL: AGGREGATIONS,
  DATE: ['MIN', 'MAX', 'COUNT', 'COUNT_DISTINCT'],
  DATETIME: ['MIN', 'MAX', 'COUNT', 'COUNT_DISTINCT'],
  STRING: ['COUNT', 'COUNT_DISTINCT'],
  BOOLEAN: ['COUNT', 'COUNT_DISTINCT'],
  UNKNOWN: [],
}

/** R7: field types that accept a time grain. */
export const TIME_GRAIN_TYPES: readonly DataType[] = ['DATE', 'DATETIME']

/** R8: filter operators allowed per field type (`FilterOperator`). */
export const OPERATORS_BY_TYPE: Readonly<Record<DataType, readonly FilterOperator[]>> = {
  STRING: ['EQ', 'NE', 'IN', 'NOT_IN', 'CONTAINS', 'IS_NULL', 'IS_NOT_NULL'],
  INTEGER: ['EQ', 'NE', 'GT', 'GTE', 'LT', 'LTE', 'BETWEEN', 'IN', 'IS_NULL', 'IS_NOT_NULL'],
  DECIMAL: ['EQ', 'NE', 'GT', 'GTE', 'LT', 'LTE', 'BETWEEN', 'IN', 'IS_NULL', 'IS_NOT_NULL'],
  DATE: ['EQ', 'GT', 'GTE', 'LT', 'LTE', 'BETWEEN', 'IS_NULL', 'IS_NOT_NULL'],
  DATETIME: ['EQ', 'GT', 'GTE', 'LT', 'LTE', 'BETWEEN', 'IS_NULL', 'IS_NOT_NULL'],
  BOOLEAN: ['EQ', 'IS_NULL', 'IS_NOT_NULL'],
  UNKNOWN: [],
}

/** R17: at most this many filters. */
export const MAX_FILTERS = 20
/** R17: at most this many values for `IN` / `NOT_IN`. */
export const MAX_LIST_VALUES = 1000
/** R12: at most this many sort keys (pivot tables: `MAX_PIVOT_SORTS`). */
export const MAX_SORTS = 3
/** R12: at most this many sort keys of a pivot table, one per dimension (`PivotSorts`). */
export const MAX_PIVOT_SORTS = 5
/** R18: longest string filter value (UTF-16 code units, like Java `String.length()`). */
export const MAX_STRING_VALUE_LENGTH = 1000

export interface CountRange {
  min: number
  max: number
}

/**
 * R9: number of filter values per operator. `IN` / `NOT_IN` need at least one here; their upper
 * bound (`MAX_LIST_VALUES`) belongs to R17.
 */
export function valueCountFor(op: FilterOperator): CountRange {
  switch (op) {
    case 'IS_NULL':
    case 'IS_NOT_NULL':
      return { min: 0, max: 0 }
    case 'BETWEEN':
      return { min: 2, max: 2 }
    case 'IN':
    case 'NOT_IN':
      return { min: 1, max: Number.POSITIVE_INFINITY }
    default:
      return { min: 1, max: 1 }
  }
}

/** Field-list properties of a spec ("channels"). */
export type ChannelKey = 'columns' | 'dimensions' | 'series' | 'measures'

export type ChannelLimits = Partial<Record<ChannelKey, CountRange>>

/** One `options` property: allowed values (`enum`), or `boolean`, or `number | null`. */
export type OptionRule =
  | { kind: 'enum'; values: readonly (string | number)[] }
  | { kind: 'boolean' }
  | { kind: 'numberOrNull' }

/** R12: what `sorts` of a chart type may hold. */
export interface SortRule {
  /** At most this many sort keys. */
  max: number
  /**
   * `PivotSorts`: the keys only set the direction of a dimension. Always sorted by all rows, then all
   * columns, so the order of the keys means nothing; no measures, and each dimension at most once.
   */
  directionOnly: boolean
}

/**
 * The schema of each chart type, as far as validation needs it (R2). Properties not listed are
 * not part of that type's schema and are ignored when present ("—" in the channel table).
 * Channel order is the property order in openapi.yaml; issues follow it.
 */
export interface SpecShape {
  channels: readonly ChannelKey[]
  /** Channels that must be present (they may still be empty arrays, which R5 reports). */
  requiredChannels: readonly ChannelKey[]
  hasMode: boolean
  /** `null`: the type has no `sorts`. */
  sorts: SortRule | null
  options: Readonly<Record<string, OptionRule>>
  /** The `options` that change the query result, not only how it is drawn (absent: none do). */
  queryOptions?: readonly string[]
}

const BOOL: OptionRule = { kind: 'boolean' }
const SORTS: SortRule = { max: MAX_SORTS, directionOnly: false }

export const SPEC_SHAPES: Readonly<Record<ChartType, SpecShape>> = {
  TABLE: {
    channels: ['columns', 'dimensions', 'measures'],
    requiredChannels: [],
    hasMode: true,
    sorts: SORTS,
    options: { pageSize: { kind: 'enum', values: [20, 50, 100] } },
  },
  BAR: {
    channels: ['dimensions', 'measures', 'series'],
    requiredChannels: ['dimensions', 'measures'],
    hasMode: false,
    sorts: SORTS,
    options: {
      orientation: { kind: 'enum', values: ['VERTICAL', 'HORIZONTAL'] },
      stacking: { kind: 'enum', values: ['GROUPED', 'STACKED'] },
      showLegend: BOOL,
      showLabels: BOOL,
    },
  },
  LINE: {
    channels: ['dimensions', 'measures', 'series'],
    requiredChannels: ['dimensions', 'measures'],
    hasMode: false,
    sorts: SORTS,
    options: { area: BOOL, stacked: BOOL, smooth: BOOL, showPoints: BOOL, showLegend: BOOL },
  },
  KPI: {
    channels: ['measures'],
    requiredChannels: ['measures'],
    hasMode: false,
    sorts: null,
    options: { target: { kind: 'numberOrNull' } },
  },
  PIE: {
    channels: ['dimensions', 'measures'],
    requiredChannels: ['dimensions', 'measures'],
    hasMode: false,
    sorts: null,
    options: { donut: BOOL, showPercent: BOOL },
  },
  // Rows are `dimensions`, columns are `series`.
  PIVOT: {
    channels: ['dimensions', 'measures', 'series'],
    requiredChannels: ['dimensions', 'measures'],
    hasMode: false,
    sorts: { max: MAX_PIVOT_SORTS, directionOnly: true },
    options: {
      showRowTotals: BOOL,
      showColumnTotals: BOOL,
      showGrandTotal: BOOL,
      showSubtotals: BOOL,
      pageSize: { kind: 'enum', values: [20, 50, 100] },
    },
    queryOptions: ['showRowTotals', 'showColumnTotals', 'showGrandTotal', 'showSubtotals'],
  },
}

/** R5: channel counts per chart type (the channel table). `TABLE` is in `TABLE_CHANNEL_LIMITS`. */
export const CHANNEL_LIMITS: Readonly<Record<Exclude<ChartType, 'TABLE'>, ChannelLimits>> = {
  BAR: { dimensions: { min: 1, max: 1 }, measures: { min: 1, max: 5 }, series: { min: 0, max: 1 } },
  LINE: { dimensions: { min: 1, max: 1 }, measures: { min: 1, max: 5 }, series: { min: 0, max: 1 } },
  KPI: { measures: { min: 1, max: 1 } },
  PIE: { dimensions: { min: 1, max: 1 }, measures: { min: 1, max: 1 } },
  PIVOT: { dimensions: { min: 1, max: 3 }, measures: { min: 1, max: 5 }, series: { min: 0, max: 2 } },
}

/**
 * R15: table channel counts per mode. In `AGGREGATE` mode dimensions + measures must also total
 * at least 1 (reported on `dimensions`).
 */
export const TABLE_CHANNEL_LIMITS: Readonly<Record<TableMode, ChannelLimits>> = {
  DETAIL: { columns: { min: 1, max: 50 }, dimensions: { min: 0, max: 0 }, measures: { min: 0, max: 0 } },
  AGGREGATE: { columns: { min: 0, max: 0 }, dimensions: { min: 0, max: 10 }, measures: { min: 0, max: 20 } },
}

/** What `sorts` of `type` may hold; `null` when the type has none. */
export function sortRuleOf(type: ChartType): SortRule | null {
  return SPEC_SHAPES[type].sorts
}

/** Whether `type` supports `sorts` in the contract. */
export function supportsSorts(type: ChartType): boolean {
  return sortRuleOf(type) !== null
}

/** The `options` of `type` that change the query result; `[]` when all are display-only. */
export function queryOptionsOf(type: ChartType): readonly string[] {
  return SPEC_SHAPES[type].queryOptions ?? []
}

/** R16: chart types where a series dimension requires exactly one measure. */
export const SERIES_SINGLE_MEASURE_TYPES: readonly ChartType[] = ['BAR', 'LINE']

/** The part of a chart spec that R12 checks sort keys against. */
export interface SortSelection {
  /** Absent: a type that can sort by measures. */
  chartType?: ChartType
  mode?: TableMode
  columns?: readonly Pick<ColumnRef, 'fieldId'>[]
  dimensions?: readonly Pick<Dimension, 'fieldId'>[]
  series?: readonly Pick<Dimension, 'fieldId'>[]
  measures?: readonly Pick<Measure, 'fieldId' | 'aggregation'>[]
}

/**
 * R12: whether `sort` matches an item selected in `selection`.
 * In `DETAIL` mode, only unaggregated detail columns match; otherwise measures match by
 * `(fieldId, aggregation)` and dimensions / series match by `fieldId`. Pivot tables cannot be sorted
 * by a measure. That a pivot dimension is sorted only once is not checked here (it takes all keys).
 */
export function sortMatchesSelection(
  selection: SortSelection,
  sort: Pick<Sort, 'fieldId' | 'aggregation'>,
): boolean {
  if (selection.mode === 'DETAIL') {
    return sort.aggregation === undefined && (selection.columns ?? []).some((c) => c.fieldId === sort.fieldId)
  }
  if (sort.aggregation !== undefined) {
    if (selection.chartType && sortRuleOf(selection.chartType)?.directionOnly) return false
    return (selection.measures ?? []).some((m) => m.fieldId === sort.fieldId && m.aggregation === sort.aggregation)
  }
  return [...(selection.dimensions ?? []), ...(selection.series ?? [])].some((d) => d.fieldId === sort.fieldId)
}
