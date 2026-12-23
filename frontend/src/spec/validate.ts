// Front-end check of a chart spec, the same rules R1～R19 as the backend (openapi.yaml `ChartSpec`,
// PRD US-40). It only improves the editing experience: the backend check is the one that counts.
//
// Order: issues are listed rule by rule, R1 → R19, like the backend checks them, so the first
// issue is the one the backend would report (架构 §5.3, spec-samples/README.md). Within a rule they
// follow the property order of the schema. Later rules skip some items that already failed an
// earlier rule (R10 and R18 skip filters whose field was not found or whose operator is not
// allowed, R6 / R7 skip unknown fields, R19 skips sort keys that failed R4 or R12, etc.), but not all: R9 and R17 count the values of every
// filter, so one filter can get an R8 issue (`filters[i].operator`) and an R9 issue
// (`filters[i].values`) at once. Issues with the same path and reason are reported once.
//
// UI code does not call this file directly: it calls `chartTypes.validate` (charts/index.ts),
// which also reports unregistered chart types and adds each module's own checks.
import type {
  ChartSpec,
  ChartSpecErrorReason,
  ChartType,
  ColumnRef,
  DatasetField,
  DataType,
  Dimension,
  Filter,
  FilterOperator,
  Measure,
  ScalarValue,
  Sort,
} from '../api/types'
import { DEFAULT_MAX_ROWS } from './defaults'
import {
  AGGREGATIONS,
  AGGREGATIONS_BY_TYPE,
  CHANNEL_LIMITS,
  CHART_TYPES,
  FILTER_OPERATORS,
  MAX_FILTERS,
  MAX_LIST_VALUES,
  MAX_STRING_VALUE_LENGTH,
  OPERATORS_BY_TYPE,
  SERIES_SINGLE_MEASURE_TYPES,
  SORT_DIRECTIONS,
  sortMatchesSelection,
  SPEC_SHAPES,
  SPEC_VERSION,
  TABLE_CHANNEL_LIMITS,
  TABLE_MODES,
  TIME_GRAIN_TYPES,
  TIME_GRAINS,
  type ChannelKey,
  type ChannelLimits,
  type SpecShape,
  type TableMode,
  valueCountFor,
} from './rules'

/** One problem in a spec: where (`ChartSpecInvalidDetails.path`), why (`reason`), and a message to show. */
export interface SpecIssue {
  path: string
  reason: ChartSpecErrorReason
  message: string
}

/** What the check needs to know about a dataset field. A full `DatasetField` fits. */
export type SpecField = Pick<DatasetField, 'id' | 'dataType'>

export interface SpecValidationContext {
  /** Fields of a dataset (hidden ones included), or `undefined` when there is no such dataset (R3). */
  fieldsOf(datasetId: number): readonly SpecField[] | undefined
  /** `BI_QUERY_MAX_ROWS` (R11); defaults to `DEFAULT_MAX_ROWS`. */
  maxRows?: number
  /**
   * Whether a chart type can be used now; other types are reported like unknown ones
   * (`INVALID_STRUCTURE` on `chartType`, e.g. `PIE` before Sprint 4). Defaults to `CHART_TYPES`.
   */
  isChartTypeAvailable?(type: ChartType): boolean
}

export interface SpecCheck {
  issues: SpecIssue[]
  /** The spec, once it passed R1 and R2 (the structure is valid). */
  spec: ChartSpec | null
  /** Fields of the spec's dataset, once it passed R3 as well. */
  fields: readonly SpecField[] | null
}

/**
 * Checks `input` against R1～R19 and lists the issues, the backend's first issue first. The
 * types in `CHART_TYPES` count as available unless `ctx.isChartTypeAvailable` says otherwise.
 *
 * Not for UI code (eslint.config.js forbids the import there): editors and renderers call
 * `chartTypes.validate` from charts/index.ts, which runs this with only the registered types
 * available (so `PIE` is reported before Sprint 4) and then the module's own checks.
 */
export function validateSpec(input: unknown, ctx: SpecValidationContext): SpecIssue[] {
  return checkSpec(input, ctx).issues
}

/** Like `validateSpec`, also returning how far the spec got (for chart type modules' own checks). */
export function checkSpec(input: unknown, ctx: SpecValidationContext): SpecCheck {
  const issues: SpecIssue[] = []
  const result = (spec: ChartSpec | null, fields: readonly SpecField[] | null): SpecCheck => ({
    issues: dedupe(issues),
    spec,
    fields,
  })

  if (!isObject(input)) {
    issues.push(issue('', 'INVALID_STRUCTURE', '规格必须是一个对象'))
    return result(null, null)
  }

  // R1
  if (input.specVersion !== undefined && input.specVersion !== SPEC_VERSION) {
    issues.push(issue('specVersion', 'SPEC_VERSION_UNSUPPORTED', `不支持的规格版本，应为 ${SPEC_VERSION}`))
  }

  // R2
  const parsed = checkStructure(input, ctx, issues)
  if (!parsed || issues.length > 0) return result(null, null)
  const spec = input as unknown as ChartSpec

  // R3
  const fields = ctx.fieldsOf(parsed.datasetId)
  if (!fields) {
    issues.push(issue('datasetId', 'DATASET_NOT_FOUND', '数据集不存在'))
    return result(spec, null)
  }

  checkSemantics(parsed, fields, ctx.maxRows ?? DEFAULT_MAX_ROWS, issues)
  return result(spec, fields)
}

// ---------- R2: structure ----------

/** The spec after R2, with absent optional arrays as `[]` and properties outside the type's schema dropped. */
interface ParsedSpec {
  type: ChartType
  shape: SpecShape
  datasetId: number
  mode: TableMode | undefined
  channels: { columns: ColumnRef[]; dimensions: Dimension[]; series: Dimension[]; measures: Measure[] }
  filters: Filter[]
  sorts: Sort[]
  limit: number | undefined
}

type Json = Record<string, unknown>

/** Every chart type of the contract, open or not. */
const CONTRACT_TYPES = Object.keys(SPEC_SHAPES) as ChartType[]

function checkStructure(spec: Json, ctx: SpecValidationContext, out: SpecIssue[]): ParsedSpec | null {
  const bad = (path: string, message: string) => out.push(issue(path, 'INVALID_STRUCTURE', message))

  if (spec.specVersion === undefined) bad('specVersion', '缺少 specVersion')

  const type = spec.chartType
  const isAvailable = ctx.isChartTypeAvailable ?? ((t: ChartType) => CHART_TYPES.includes(t))
  if (!isOneOf(CONTRACT_TYPES, type) || !isAvailable(type)) {
    bad('chartType', '不支持的图表类型')
    return null
  }
  const shape = SPEC_SHAPES[type]

  if (!isId(spec.datasetId)) bad('datasetId', 'datasetId 必须是正整数')

  let mode: TableMode | undefined
  if (shape.hasMode) {
    if (isOneOf(TABLE_MODES, spec.mode)) mode = spec.mode
    else bad('mode', 'mode 必须是 DETAIL 或 AGGREGATE')
  }

  const channels: ParsedSpec['channels'] = { columns: [], dimensions: [], series: [], measures: [] }
  for (const key of shape.channels) {
    const value = spec[key]
    if (value === undefined) {
      if (shape.requiredChannels.includes(key)) bad(key, `缺少 ${key}`)
      continue
    }
    if (!Array.isArray(value)) {
      bad(key, `${key} 必须是数组`)
      continue
    }
    value.forEach((item, i) => checkChannelItem(key, item, `${key}[${i}]`, bad))
    // Item shapes were checked just above; a wrong one already made `out` non-empty.
    channels[key] = value as never
  }

  const filters = checkArray(spec.filters, 'filters', bad, (item, path) => {
    if (!isId(item.fieldId)) bad(`${path}.fieldId`, 'fieldId 必须是正整数')
    if (!isOneOf(FILTER_OPERATORS, item.operator)) bad(`${path}.operator`, '不支持的过滤运算符')
    if (item.values === undefined) return
    if (!Array.isArray(item.values)) {
      bad(`${path}.values`, 'values 必须是数组')
      return
    }
    item.values.forEach((v, j) => {
      if (!isScalar(v)) bad(`${path}.values[${j}]`, '过滤值必须是字符串、数字或布尔值')
    })
  })

  const sorts = shape.sorts
    ? checkArray(spec.sorts, 'sorts', bad, (item, path) => {
        if (!isId(item.fieldId)) bad(`${path}.fieldId`, 'fieldId 必须是正整数')
        if (item.aggregation !== undefined && !isOneOf(AGGREGATIONS, item.aggregation)) {
          bad(`${path}.aggregation`, '不支持的聚合方式')
        }
        if (!isOneOf(SORT_DIRECTIONS, item.direction)) bad(`${path}.direction`, 'direction 必须是 ASC 或 DESC')
      })
    : []

  const limit = spec.limit
  if (limit !== undefined && !(typeof limit === 'number' && Number.isInteger(limit) && limit >= 1)) {
    bad('limit', 'limit 必须是正整数')
  }

  const options = spec.options
  if (options !== undefined) {
    if (!isObject(options)) bad('options', 'options 必须是对象')
    else {
      for (const [name, rule] of Object.entries(shape.options)) {
        const v = options[name]
        if (v === undefined) continue
        const ok =
          rule.kind === 'enum'
            ? isOneOf(rule.values, v)
            : rule.kind === 'boolean'
              ? typeof v === 'boolean'
              : v === null || (typeof v === 'number' && Number.isFinite(v))
        if (!ok) bad(`options.${name}`, `options.${name} 的取值不对`)
      }
    }
  }

  return {
    type,
    shape,
    datasetId: spec.datasetId as number,
    mode,
    channels,
    filters: filters as Filter[],
    sorts: sorts as Sort[],
    limit: limit as number | undefined,
  }
}

function checkChannelItem(
  key: ChannelKey,
  item: unknown,
  path: string,
  bad: (path: string, message: string) => void,
): void {
  if (!isObject(item)) {
    bad(path, '必须是对象')
    return
  }
  if (!isId(item.fieldId)) bad(`${path}.fieldId`, 'fieldId 必须是正整数')
  if (key === 'dimensions' || key === 'series') {
    if (item.timeGrain !== undefined && !isOneOf(TIME_GRAINS, item.timeGrain)) {
      bad(`${path}.timeGrain`, '不支持的时间粒度')
    }
  } else if (key === 'measures') {
    if (!isOneOf(AGGREGATIONS, item.aggregation)) bad(`${path}.aggregation`, '不支持的聚合方式')
  }
}

/** An optional array of objects; returns it (or `[]` when absent). */
function checkArray(
  value: unknown,
  path: string,
  bad: (path: string, message: string) => void,
  checkItem: (item: Json, path: string) => void,
): unknown[] {
  if (value === undefined) return []
  if (!Array.isArray(value)) {
    bad(path, `${path} 必须是数组`)
    return []
  }
  value.forEach((item, i) => {
    if (isObject(item)) checkItem(item, `${path}[${i}]`)
    else bad(`${path}[${i}]`, '必须是对象')
  })
  return value
}

// ---------- R4～R19: meaning ----------

function checkSemantics(spec: ParsedSpec, fields: readonly SpecField[], maxRows: number, out: SpecIssue[]): void {
  const byId = new Map(fields.map((f) => [f.id, f]))
  const typeOf = (fieldId: number): DataType | undefined => byId.get(fieldId)?.dataType
  const { type, shape, channels, filters, sorts } = spec
  const add = (path: string, reason: ChartSpecErrorReason, message: string) =>
    out.push(issue(path, reason, message))

  // R4: every fieldId belongs to the dataset (hidden fields included).
  const refs: { path: string; fieldId: number }[] = [
    ...shape.channels.flatMap((key) =>
      channels[key].map((item, i) => ({ path: `${key}[${i}]`, fieldId: item.fieldId })),
    ),
    ...filters.map((f, i) => ({ path: `filters[${i}]`, fieldId: f.fieldId })),
    ...sorts.map((s, i) => ({ path: `sorts[${i}]`, fieldId: s.fieldId })),
  ]
  for (const ref of refs) {
    if (!byId.has(ref.fieldId)) add(`${ref.path}.fieldId`, 'FIELD_NOT_FOUND', '字段不属于该数据集')
  }

  // R5: channel counts (the table's are under R15).
  if (type !== 'TABLE') checkCounts(CHANNEL_LIMITS[type], shape, channels, add, type === 'PIVOT' ? PIVOT_CHANNEL_NAMES : CHANNEL_NAMES)

  // R6: aggregation vs field type.
  channels.measures.forEach((m, i) => {
    const t = typeOf(m.fieldId)
    if (t && !AGGREGATIONS_BY_TYPE[t].includes(m.aggregation)) {
      add(`measures[${i}].aggregation`, 'AGGREGATION_NOT_ALLOWED', `${t} 类型的字段不能用 ${m.aggregation}`)
    }
  })

  // R7: time grain only on DATE / DATETIME.
  for (const key of dimensionKeys(shape)) {
    channels[key].forEach((d, i) => {
      const t = typeOf(d.fieldId)
      if (d.timeGrain !== undefined && t && !TIME_GRAIN_TYPES.includes(t)) {
        add(`${key}[${i}].timeGrain`, 'TIME_GRAIN_NOT_ALLOWED', '只有日期和日期时间字段能选时间粒度')
      }
    })
  }

  // R8: operator vs field type. Filters that fail it are skipped by R10 and R18.
  const typedFilters: { f: Filter; i: number; t: DataType }[] = []
  filters.forEach((f, i) => {
    const t = typeOf(f.fieldId)
    if (!t) return
    if (OPERATORS_BY_TYPE[t].includes(f.operator)) typedFilters.push({ f, i, t })
    else add(`filters[${i}].operator`, 'OPERATOR_NOT_ALLOWED', `${t} 类型的字段不能用 ${f.operator}`)
  })

  // R9: number of values per operator.
  filters.forEach((f, i) => {
    const n = valuesOf(f).length
    const { min, max } = valueCountFor(f.operator)
    if (n < min || n > max) add(`filters[${i}].values`, 'VALUE_COUNT', valueCountMessage(f.operator))
  })

  // R10: value types and formats.
  for (const { f, i, t } of typedFilters) {
    const values = valuesOf(f)
    let allOk = true
    values.forEach((v, j) => {
      if (!valueMatches(t, v)) {
        allOk = false
        add(`filters[${i}].values[${j}]`, 'VALUE_TYPE_MISMATCH', valueTypeMessage(t))
      }
    })
    if (allOk && t === 'DATETIME' && f.operator === 'BETWEEN' && values.length === 2) {
      const [a, b] = values as string[]
      if (DATE_RE.test(a) !== DATE_RE.test(b)) {
        add(`filters[${i}].values`, 'VALUE_TYPE_MISMATCH', 'BETWEEN 的两个值必须同为日期或同为日期时间')
      }
    }
  }

  // R11
  if (spec.limit !== undefined && spec.limit > maxRows) {
    add('limit', 'LIMIT_EXCEEDED', `limit 不能超过 ${maxRows}`)
  }

  // R12: a limited number of sort keys, each matching a selected item; for pivot tables each
  // dimension once. Keys that pass R4 and R12 go on to R19.
  const matchedSorts: { s: Sort; i: number }[] = []
  if (shape.sorts) {
    const { max, directionOnly } = shape.sorts
    if (sorts.length > max) add('sorts', 'SORT_KEY_INVALID', `排序最多 ${max} 个`)
    const selection = { chartType: type, mode: spec.mode, ...channels }
    const sortedFields = new Set<number>()
    sorts.forEach((s, i) => {
      if (!byId.has(s.fieldId)) return
      if (!sortMatchesSelection(selection, s)) {
        const message = directionOnly ? '透视表只能按已选的行维度、列维度排序' : '排序键必须是已选的维度、度量或明细列'
        add(`sorts[${i}]`, 'SORT_KEY_INVALID', message)
      } else if (directionOnly && sortedFields.has(s.fieldId)) {
        add(`sorts[${i}]`, 'SORT_KEY_INVALID', '同一个维度只能设置一次排序')
      } else {
        sortedFields.add(s.fieldId)
        matchedSorts.push({ s, i })
      }
    })
  }

  // R13: no duplicates (dimensions + series share one set).
  const seenDims = new Set<number>()
  const seenMeasures = new Set<string>()
  const seenColumns = new Set<number>()
  for (const key of shape.channels) {
    channels[key].forEach((item, i) => {
      const [seen, k] =
        key === 'measures'
          ? [seenMeasures, `${item.fieldId}:${(item as Measure).aggregation}`]
          : key === 'columns'
            ? [seenColumns, item.fieldId]
            : [seenDims, item.fieldId]
      if ((seen as Set<unknown>).has(k)) add(`${key}[${i}]`, 'DUPLICATE_FIELD', '同一个字段重复了')
      ;(seen as Set<unknown>).add(k)
    })
  }

  // R14: UNKNOWN fields only as table detail columns. Measures and filters on them already fail R6 / R8.
  for (const key of dimensionKeys(shape)) {
    channels[key].forEach((d, i) => {
      if (typeOf(d.fieldId) === 'UNKNOWN') {
        add(`${key}[${i}].fieldId`, 'FIELD_TYPE_UNSUPPORTED', '未知类型的字段只能作为明细列')
      }
    })
  }

  // R15: table channel counts per mode.
  if (type === 'TABLE' && spec.mode) {
    checkCounts(TABLE_CHANNEL_LIMITS[spec.mode], shape, channels, add)
    if (spec.mode === 'AGGREGATE' && channels.dimensions.length + channels.measures.length === 0) {
      add('dimensions', 'CHANNEL_COUNT', '汇总模式至少要有一个维度或度量')
    }
  }

  // R16: with a series dimension, exactly one measure.
  if (SERIES_SINGLE_MEASURE_TYPES.includes(type) && channels.series.length > 0 && channels.measures.length !== 1) {
    add('measures', 'CHANNEL_COUNT', '有系列维度时只能有一个度量')
  }

  // R17: at most 20 filters; IN / NOT_IN at most 1000 values.
  if (filters.length > MAX_FILTERS) add('filters', 'VALUE_COUNT', `过滤条件最多 ${MAX_FILTERS} 个`)
  filters.forEach((f, i) => {
    if ((f.operator === 'IN' || f.operator === 'NOT_IN') && valuesOf(f).length > MAX_LIST_VALUES) {
      add(`filters[${i}].values`, 'VALUE_COUNT', `${f.operator} 最多 ${MAX_LIST_VALUES} 个值`)
    }
  })

  // R18: string values at most 1000 long.
  for (const { f, i, t } of typedFilters) {
    if (t !== 'STRING') continue
    valuesOf(f).forEach((v, j) => {
      if (typeof v === 'string' && v.length > MAX_STRING_VALUE_LENGTH) {
        add(`filters[${i}].values[${j}]`, 'VALUE_TYPE_MISMATCH', `字符串最长 ${MAX_STRING_VALUE_LENGTH} 个字符`)
      }
    })
  }

  // R19: no sorting by UNKNOWN fields. Only keys that passed R4 and R12, and only detail columns:
  // an UNKNOWN dimension or measure already failed R14 / R6 and is not reported again (contract).
  for (const { s, i } of matchedSorts) {
    if (spec.mode === 'DETAIL' && typeOf(s.fieldId) === 'UNKNOWN') {
      add(`sorts[${i}].fieldId`, 'SORT_FIELD_TYPE_UNSUPPORTED', '未知类型的字段不能用来排序')
    }
  }
}

function checkCounts(
  limits: ChannelLimits,
  shape: SpecShape,
  channels: ParsedSpec['channels'],
  add: (path: string, reason: ChartSpecErrorReason, message: string) => void,
  names: Record<ChannelKey, string> = CHANNEL_NAMES,
): void {
  for (const key of shape.channels) {
    const range = limits[key]
    const n = channels[key].length
    if (range && (n < range.min || n > range.max)) {
      add(key, 'CHANNEL_COUNT', countMessage(names[key], range.min, range.max))
    }
  }
}

function dimensionKeys(shape: SpecShape): ('dimensions' | 'series')[] {
  return shape.channels.filter((k): k is 'dimensions' | 'series' => k === 'dimensions' || k === 'series')
}

function valuesOf(f: Filter): ScalarValue[] {
  return f.values ?? []
}

// ---------- values (R10) ----------

const DATE_RE = /^(\d{4})-(\d{2})-(\d{2})$/
const DATETIME_RE = /^(\d{4})-(\d{2})-(\d{2})T(\d{2}):(\d{2}):(\d{2})$/

/** A real calendar date with a year from 0001 to 9999 (year 0000 is rejected, as on the backend). */
function isCalendarDate(y: string, m: string, d: string): boolean {
  if (Number(y) < 1) return false
  const date = new Date(0)
  date.setUTCFullYear(Number(y), Number(m) - 1, Number(d))
  return (
    date.getUTCFullYear() === Number(y) && date.getUTCMonth() === Number(m) - 1 && date.getUTCDate() === Number(d)
  )
}

function isDate(v: string): boolean {
  const m = DATE_RE.exec(v)
  return m !== null && isCalendarDate(m[1], m[2], m[3])
}

function isDateTime(v: string): boolean {
  const m = DATETIME_RE.exec(v)
  return (
    m !== null && isCalendarDate(m[1], m[2], m[3]) && Number(m[4]) < 24 && Number(m[5]) < 60 && Number(m[6]) < 60
  )
}

function valueMatches(t: DataType, v: ScalarValue): boolean {
  switch (t) {
    case 'STRING':
      return typeof v === 'string'
    case 'INTEGER':
      return typeof v === 'number' && Number.isInteger(v)
    case 'DECIMAL':
      return typeof v === 'number' && Number.isFinite(v)
    case 'BOOLEAN':
      return typeof v === 'boolean'
    case 'DATE':
      return typeof v === 'string' && isDate(v)
    case 'DATETIME':
      return typeof v === 'string' && (isDate(v) || isDateTime(v))
    case 'UNKNOWN':
      return false
  }
}

// ---------- messages ----------

const CHANNEL_NAMES: Record<ChannelKey, string> = {
  columns: '明细列',
  dimensions: '维度',
  series: '系列维度',
  measures: '度量',
}

const PIVOT_CHANNEL_NAMES: Record<ChannelKey, string> = { ...CHANNEL_NAMES, dimensions: '行维度', series: '列维度' }

function countMessage(name: string, min: number, max: number): string {
  if (max === 0) return `不能有${name}`
  if (min === max) return `${name}必须恰好 ${min} 个`
  return `${name}应为 ${min}～${max} 个`
}

function valueCountMessage(op: FilterOperator): string {
  const { min, max } = valueCountFor(op)
  if (max === 0) return `${op} 不需要值`
  if (min === max) return `${op} 需要 ${min} 个值`
  return `${op} 至少需要 ${min} 个值`
}

const TYPE_HINTS: Record<DataType, string> = {
  STRING: '字符串',
  INTEGER: '整数',
  DECIMAL: '数字',
  BOOLEAN: '布尔值',
  DATE: 'YYYY-MM-DD 格式的日期',
  DATETIME: 'YYYY-MM-DD 或 YYYY-MM-DDTHH:mm:ss',
  UNKNOWN: '—',
}

function valueTypeMessage(t: DataType): string {
  return `值应为${TYPE_HINTS[t]}`
}

// ---------- helpers ----------

function issue(path: string, reason: ChartSpecErrorReason, message: string): SpecIssue {
  return { path, reason, message }
}

/** Drops repeats of the same path and reason (e.g. R5 and R16 both on `measures`), keeping the first. */
function dedupe(issues: SpecIssue[]): SpecIssue[] {
  const seen = new Set<string>()
  return issues.filter((i) => {
    const key = `${i.path}\u0000${i.reason}`
    if (seen.has(key)) return false
    seen.add(key)
    return true
  })
}

function isObject(v: unknown): v is Json {
  return typeof v === 'object' && v !== null && !Array.isArray(v)
}

function isId(v: unknown): v is number {
  return typeof v === 'number' && Number.isSafeInteger(v) && v >= 1
}

function isScalar(v: unknown): v is ScalarValue {
  return typeof v === 'string' || typeof v === 'boolean' || (typeof v === 'number' && Number.isFinite(v))
}

function isOneOf<T>(values: readonly T[], v: unknown): v is T {
  return (values as readonly unknown[]).includes(v)
}
