// Runtime report parameter values (openapi.yaml `ReportParameterValues`, `ReportRelativePreset`,
// 架构 §2.15.4, §3.7). Values typed by the user are kept as *overrides*:
// - a parameter that was never touched has no key, so the backend applies its default;
// - a cleared parameter has an explicit `null` / `[]`, so the default is not applied.
import { DATE_ONLY_PATTERN, parseSelectValueForType } from '../components/dashboard/filters'
import type {
  CellValue,
  ReportParameterDefault,
  ReportParameterSummary,
  ReportParameterType,
  ReportParameterValues,
  ReportParameterValueType,
  ReportRelativePreset,
  ScalarValue,
} from '../api/types'
import { MAX_LIST_VALUES, MAX_STRING_VALUE_LENGTH } from '../spec/rules'
import { inexactNumberMessage, isNumericLiteral, isUnsafeInteger, parseExactNumber } from '../utils/exactNumber'
import type { CalendarDay } from '../utils/serverTimeZone'

/** One parameter's value as sent to the backend; `null` or `[]` = no value. */
export type ReportParameterValue = ReportParameterValues[string]

/** What the value controls and checks need to know; both `ReportParameterSummary` and a designer parameter give it. */
export type ParameterShape = Pick<ReportParameterSummary, 'type' | 'valueType'>

/** openapi.yaml `ReportTemplate.parameters`. */
export const MAX_PARAMETERS = 10

const MONTH_PATTERN = /^(\d{4})-(0[1-9]|1[0-2])$/

export const RELATIVE_PRESET_LABELS: Readonly<Record<ReportRelativePreset, string>> = {
  TODAY: '今天',
  YESTERDAY: '昨天',
  THIS_MONTH: '本月',
  LAST_MONTH: '上月',
  THIS_YEAR: '今年',
  LAST_YEAR: '去年',
  LAST_7_DAYS: '最近 7 天（含今天）',
  LAST_30_DAYS: '最近 30 天（含今天）',
}

export const RELATIVE_PRESETS_BY_TYPE: Readonly<Record<ReportParameterType, readonly ReportRelativePreset[]>> = {
  SINGLE_SELECT: [],
  MULTI_SELECT: [],
  DATE_RANGE: [
    'TODAY',
    'YESTERDAY',
    'THIS_MONTH',
    'LAST_MONTH',
    'THIS_YEAR',
    'LAST_YEAR',
    'LAST_7_DAYS',
    'LAST_30_DAYS',
  ],
  MONTH: ['THIS_MONTH', 'LAST_MONTH'],
}

export function valueTypeOf(shape: ParameterShape): ReportParameterValueType {
  return shape.valueType ?? 'STRING'
}

export function isValidMonth(value: unknown): value is string {
  if (typeof value !== 'string') return false
  const m = MONTH_PATTERN.exec(value)
  return m !== null && Number(m[1]) >= 1
}

/** A real calendar day, years 0001～9999. */
function isValidDate(value: unknown): value is string {
  if (typeof value !== 'string' || !DATE_ONLY_PATTERN.test(value)) return false
  const [y, m, d] = value.split('-').map(Number)
  const date = new Date(0)
  date.setUTCFullYear(y, m - 1, d) // not Date.UTC: it reads years 0～99 as 1900～1999
  return y >= 1 && date.getUTCFullYear() === y && date.getUTCMonth() === m - 1 && date.getUTCDate() === d
}

/**
 * `YYYY-MM-DD` of a calendar day. `month` is zero-based and may overflow, like `Date.UTC`, which only serves as a
 * calendar here: no time zone is involved, so there are no DST days.
 */
function isoDate(year: number, month: number, day: number): string {
  return new Date(Date.UTC(year, month, day)).toISOString().slice(0, 10)
}

/**
 * Same rules as the backend's `ParameterResolver.resolveRelative`. `today` is the date in the server's time zone,
 * see `calendarDay`.
 */
export function resolveRelativePreset(
  type: ReportParameterType,
  preset: ReportRelativePreset,
  today: CalendarDay,
): ReportParameterValue {
  const y = today.year
  const m = today.month - 1
  const d = today.day
  if (type === 'MONTH') {
    if (preset === 'THIS_MONTH') return isoDate(y, m, 1).slice(0, 7)
    if (preset === 'LAST_MONTH') return isoDate(y, m - 1, 1).slice(0, 7)
    return null
  }
  if (type !== 'DATE_RANGE') return null
  switch (preset) {
    case 'TODAY':
      return [isoDate(y, m, d), isoDate(y, m, d)]
    case 'YESTERDAY':
      return [isoDate(y, m, d - 1), isoDate(y, m, d - 1)]
    case 'THIS_MONTH':
      return [isoDate(y, m, 1), isoDate(y, m + 1, 0)]
    case 'LAST_MONTH':
      return [isoDate(y, m - 1, 1), isoDate(y, m, 0)]
    case 'THIS_YEAR':
      return [isoDate(y, 0, 1), isoDate(y, 11, 31)]
    case 'LAST_YEAR':
      return [isoDate(y - 1, 0, 1), isoDate(y - 1, 11, 31)]
    case 'LAST_7_DAYS':
      return [isoDate(y, m, d - 6), isoDate(y, m, d)]
    case 'LAST_30_DAYS':
      return [isoDate(y, m, d - 29), isoDate(y, m, d)]
    default:
      return null
  }
}

export function resolveDefault(
  type: ReportParameterType,
  defaultValue: ReportParameterDefault | undefined,
  today: CalendarDay,
): ReportParameterValue {
  if (!defaultValue) return null
  if (defaultValue.mode === 'RELATIVE') return resolveRelativePreset(type, defaultValue.preset, today)
  return defaultValue.value
}

/** `null`, `[]` and `[null, null]` all mean "no value" to the backend. An empty string is a value. */
export function isEmptyParameterValue(value: ReportParameterValue | undefined): boolean {
  if (value === null || value === undefined) return true
  return Array.isArray(value) && value.every((v) => v === null)
}

/** The value the control shows: the user's, or else the default. */
export function effectiveValue(
  param: Pick<ReportParameterSummary, 'id' | 'type' | 'defaultValue'>,
  overrides: ReportParameterValues,
  today: CalendarDay,
): ReportParameterValue {
  if (Object.hasOwn(overrides, param.id)) return overrides[param.id]
  return resolveDefault(param.type, param.defaultValue, today)
}

/**
 * Parses typed text. Text of the wrong type, or a number JavaScript would change, is kept as is, so that the
 * check below can point at it.
 *
 * A DECIMAL that is an integer beyond the safe range, but exact (`1e20`), stays text too, in one spelling. That
 * tells it from the same number read from JSON (a candidate value), which may have been rounded on the way in.
 * `toRequestValue` turns it into a number.
 */
export function parseTypedScalar(raw: string, valueType: ReportParameterValueType): ScalarValue | null {
  if (valueType === 'STRING') return raw === '' ? null : raw
  if (raw.trim() === '') return null
  if (valueType === 'DECIMAL') {
    const n = parseExactNumber(raw)
    if (n === null) return raw
    return isUnsafeInteger(n) ? String(n) : n
  }
  return parseSelectValueForType(raw, valueType) ?? raw
}

/** A checked value as the backend takes it: a DECIMAL kept as text by `parseTypedScalar` becomes a number. */
export function toRequestValue(shape: ParameterShape, value: ReportParameterValue): ReportParameterValue {
  const isSelect = shape.type === 'SINGLE_SELECT' || shape.type === 'MULTI_SELECT'
  if (!isSelect || valueTypeOf(shape) !== 'DECIMAL') return value
  const toNumber = <T extends CellValue>(v: T): T | number => (typeof v === 'string' ? (parseExactNumber(v) ?? v) : v)
  return Array.isArray(value) ? (value.map(toNumber) as ReportParameterValue) : toNumber(value)
}

function checkScalar(value: CellValue, valueType: ReportParameterValueType): string | null {
  switch (valueType) {
    case 'STRING':
      if (typeof value !== 'string') return '请填写文字'
      if (value.includes('\0')) return '包含不允许的字符'
      return value.length > MAX_STRING_VALUE_LENGTH ? `最多 ${MAX_STRING_VALUE_LENGTH} 个字符` : null
    case 'INTEGER':
      if (typeof value === 'number' && Number.isSafeInteger(value)) return null
      return typeof value === 'number' || /^\s*-?\d+\s*$/.test(String(value))
        ? `“${value}”超出支持的整数范围`
        : `“${value}”不是整数`
    case 'DECIMAL':
      if (isUnsafeInteger(value)) {
        return `“${value}”读入时可能已被舍入，不能使用：整数不能超出 ±${Number.MAX_SAFE_INTEGER}`
      }
      if (typeof value === 'number' && Number.isFinite(value)) return null
      if (typeof value === 'string' && parseExactNumber(value) !== null) return null
      return isNumericLiteral(String(value)) ? inexactNumberMessage(value) : `“${value}”不是数字`
    case 'BOOLEAN':
      return typeof value === 'boolean' ? null : '请选择“是”或“否”'
  }
}

/** Checks the format of a value; an empty value is fine here, `required` is checked by the caller. */
export function checkParameterValue(shape: ParameterShape, value: ReportParameterValue): string | null {
  if (isEmptyParameterValue(value)) return null
  switch (shape.type) {
    case 'SINGLE_SELECT':
      return Array.isArray(value) ? '只能填一个值' : checkScalar(value, valueTypeOf(shape))
    case 'MULTI_SELECT': {
      if (!Array.isArray(value)) return '值的格式不对'
      if (value.length > MAX_LIST_VALUES) return `最多选择 ${MAX_LIST_VALUES} 项`
      for (const item of value) {
        const err = checkScalar(item, valueTypeOf(shape))
        if (err) return err
      }
      return null
    }
    case 'DATE_RANGE': {
      if (!Array.isArray(value) || value.length !== 2) return '值的格式不对'
      const [start, end] = value
      if ((start !== null && !isValidDate(start)) || (end !== null && !isValidDate(end))) {
        return '请填写有效的日期（YYYY-MM-DD）'
      }
      return start !== null && end !== null && start > end ? '开始日期不能晚于结束日期' : null
    }
    case 'MONTH':
      return isValidMonth(value) ? null : '请填写有效的月份（YYYY-MM）'
    default:
      return null
  }
}

/** Plain text of a value, e.g. for hints next to a relative default. */
export function formatParameterValue(value: ReportParameterValue): string {
  if (isEmptyParameterValue(value)) return ''
  if (!Array.isArray(value)) return String(value)
  if (value.length === 2 && value.every((v) => v === null || (typeof v === 'string' && DATE_ONLY_PATTERN.test(v)))) {
    return value[0] === value[1] ? String(value[0]) : `${value[0] ?? ''} ~ ${value[1] ?? ''}`
  }
  return value.map(String).join('、')
}
