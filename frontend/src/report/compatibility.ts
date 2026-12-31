// Forward-compatibility check for loaded ReportTemplate payloads (架构 §3.7, openapi.yaml `ReportTemplate`).
// When the backend is newer than this frontend (e.g. templateVersion > 1, a future content.type or line style),
// the designer switches to read-only mode and disables saving so unknown fields are never lost.
// What came in Sprint 2 is understood and checked level by level, an unknown field or value inside still
// means read-only: parameters, text `parts`, filter `parameterId` and `dateOffset` (#565); `columnWidths`,
// `upParent`, `rowSpan`, `columnSpan`, `style` and expanding `RIGHT` (#567). Sprint 3: several sources and their
// `links` (#592), `FORMULA` cells (#593). A function this version does not know does not mean read-only: the text of a
// formula is kept as it is unless it is edited. Sprint 4: `page` (#611); fonts, fill and borders (#612).
// Sprint 6: `conditions` (#671).
import type {
  Aggregation,
  FilterOperator,
  ReportCell,
  ReportConditionOperator,
  ReportDateOffset,
  ReportNumberFormatType,
  ReportParameterType,
  ReportParameterValueType,
  ReportTextAlign,
  SortDirection,
  TimeGrain,
} from '../api/types'
import { isUnsafeInteger } from '../utils/exactNumber'
import { MAX_CELL_CONDITIONS } from './conditionLimits'
import {
  MARGIN_SIDES,
  MAX_HEADER_ROW_NUMBER,
  MAX_HEADER_ROWS,
  MAX_MARGIN,
  MIN_MARGINS,
  ORIENTATIONS,
  PAPERS,
} from './pageLimits'
import { MAX_PARAMETERS, RELATIVE_PRESETS_BY_TYPE } from './parameterValues'
import { MAX_SOURCE_LINKS, MAX_SOURCES } from './sourceLimits'
import { BORDER_SIDES, isBorderStyle, isFontSize, isReportColor, MAX_COLUMN_WIDTH, MAX_NUMBER_DECIMALS, MIN_COLUMN_WIDTH } from './styleLimits'

export const SUPPORTED_TEMPLATE_VERSION = 1

const TEMPLATE_KEYS = new Set([
  'templateVersion',
  'rowCount',
  'columnCount',
  'parameters',
  'columnWidths',
  'page',
  'sources',
  'cells',
])
const PAGE_KEYS = new Set(['paper', 'orientation', 'margins', 'headerRows'])
const HEADER_ROWS_KEYS = new Set(['mode', 'from', 'to'])
const PARAMETER_KEYS = new Set(['id', 'name', 'type', 'valueType', 'required', 'optionSource', 'defaultValue'])
const OPTION_SOURCE_KEYS = new Set(['datasetId', 'fieldId'])
const FIXED_DEFAULT_KEYS = new Set(['mode', 'value'])
const RELATIVE_DEFAULT_KEYS = new Set(['mode', 'preset'])
const SOURCE_KEYS = new Set(['id', 'name', 'datasetId', 'filters', 'links'])
const LINK_KEYS = new Set(['fieldId', 'cellId'])
const FILTER_KEYS = new Set(['fieldId', 'operator', 'values', 'parameterId', 'dateOffset'])
const DATE_OFFSET_KEYS = new Set(['unit', 'amount'])
const COLUMN_WIDTH_KEYS = new Set(['column', 'width'])
const CELL_KEYS = new Set([
  'id',
  'row',
  'column',
  'rowSpan',
  'columnSpan',
  'expand',
  'leftParent',
  'upParent',
  'style',
  'conditions',
  'content',
])
const CONDITION_KEYS = new Set(['operator', 'values', 'style'])
const CONDITION_STYLE_KEYS = new Set(['color', 'backgroundColor', 'bold'])
const STYLE_KEYS = new Set(['numberFormat', 'align', 'bold', 'italic', 'fontSize', 'color', 'backgroundColor', 'borders'])
const BORDER_KEYS = new Set(['style', 'color'])
const BORDER_SIDE_KEYS = new Set<string>(BORDER_SIDES)
const NUMBER_FORMAT_KEYS = new Set(['type', 'decimals', 'grouping'])
const PARENT_KEYS = new Set(['mode', 'cellId'])
const SORT_KEYS = new Set(['fieldId', 'direction'])

const TEXT_CONTENT_KEYS = new Set(['type', 'text', 'parts'])
const LITERAL_PART_KEYS = new Set(['type', 'text'])
const PARAMETER_PART_KEYS = new Set(['type', 'parameterId'])
const GROUP_CONTENT_KEYS = new Set(['type', 'sourceId', 'fieldId', 'timeGrain', 'direction'])
const DETAIL_CONTENT_KEYS = new Set(['type', 'sourceId', 'fieldId', 'sorts'])
const VALUE_CONTENT_KEYS = new Set(['type', 'sourceId', 'fieldId'])
const AGGREGATE_CONTENT_KEYS = new Set(['type', 'sourceId', 'fieldId', 'aggregation'])

const FORMULA_CONTENT_KEYS = new Set(['type', 'expression'])

const SUPPORTED_EXPAND: ReadonlySet<string> = new Set<NonNullable<ReportCell['expand']>>(['DOWN', 'RIGHT'])
const SUPPORTED_ALIGNS: ReadonlySet<string> = new Set<ReportTextAlign>(['LEFT', 'CENTER', 'RIGHT'])
const SUPPORTED_PAPERS: ReadonlySet<unknown> = new Set(PAPERS)
const SUPPORTED_ORIENTATIONS: ReadonlySet<unknown> = new Set(ORIENTATIONS)
const SUPPORTED_NUMBER_FORMATS: ReadonlySet<string> = new Set<ReportNumberFormatType>([
  'AUTO',
  'INTEGER',
  'DECIMAL',
  'PERCENT',
])
const SUPPORTED_PARENT_MODES = new Set(['AUTO', 'NONE', 'CELL'])
const SUPPORTED_CONTENT_TYPES = new Set(['TEXT', 'GROUP', 'DETAIL', 'VALUE', 'AGGREGATE', 'FORMULA'])
const SUPPORTED_PARAMETER_TYPES: ReadonlySet<string> = new Set<ReportParameterType>([
  'SINGLE_SELECT',
  'MULTI_SELECT',
  'DATE_RANGE',
  'MONTH',
])
const SUPPORTED_VALUE_TYPES: ReadonlySet<string> = new Set<ReportParameterValueType>([
  'STRING',
  'INTEGER',
  'DECIMAL',
  'BOOLEAN',
])
const SUPPORTED_OFFSET_UNITS: ReadonlySet<string> = new Set<ReportDateOffset['unit']>(['DAY', 'MONTH', 'YEAR'])
const SUPPORTED_SORT_DIRECTIONS: ReadonlySet<string> = new Set<SortDirection>(['ASC', 'DESC'])
const SUPPORTED_TIME_GRAINS: ReadonlySet<string> = new Set<TimeGrain>(['DAY', 'WEEK', 'MONTH', 'QUARTER', 'YEAR'])
const SUPPORTED_AGGREGATIONS: ReadonlySet<string> = new Set<Aggregation>([
  'SUM',
  'AVG',
  'MIN',
  'MAX',
  'COUNT',
  'COUNT_DISTINCT',
])
const SUPPORTED_FILTER_OPERATORS: ReadonlySet<string> = new Set<FilterOperator>([
  'EQ',
  'NE',
  'GT',
  'GTE',
  'LT',
  'LTE',
  'BETWEEN',
  'IN',
  'NOT_IN',
  'CONTAINS',
  'IS_NULL',
  'IS_NOT_NULL',
])

const SUPPORTED_CONDITION_OPERATORS: ReadonlySet<unknown> = new Set<ReportConditionOperator>([
  'GT',
  'GTE',
  'LT',
  'LTE',
  'EQ',
  'NE',
  'BETWEEN',
  'CONTAINS',
  'NOT_CONTAINS',
  'IS_EMPTY',
  'IS_NOT_EMPTY',
])

export interface TemplateCompatibilityResult {
  supported: boolean
  /** Human-readable Chinese reasons explaining what is unsupported. */
  reasons: string[]
}

function isPlainObject(value: unknown): value is Record<string, unknown> {
  return typeof value === 'object' && value !== null && !Array.isArray(value)
}

function collectUnknownKeys(
  obj: Record<string, unknown>,
  allowed: ReadonlySet<string>,
  scope: string,
  reasons: string[],
): void {
  const unknown = Object.keys(obj).filter((k) => !allowed.has(k))
  if (unknown.length > 0) {
    reasons.push(`${scope}包含未识别字段：${unknown.join('、')}`)
  }
}

function isScalarValue(value: unknown): boolean {
  return typeof value === 'string' || typeof value === 'boolean' || (typeof value === 'number' && Number.isFinite(value))
}

/**
 * An integer beyond the safe range may have been rounded by `JSON.parse` already; saving would write the
 * rounded value. The original text is gone, so a value that happens to be exact goes read-only as well.
 */
function inspectNumbers(values: readonly unknown[], scope: string, reasons: string[]): void {
  if (values.some(isUnsafeInteger)) {
    reasons.push(`${scope}包含超出安全范围（±${Number.MAX_SAFE_INTEGER}）的整数，在这里保存可能改变它的值`)
  }
}

function inspectFilter(raw: unknown, path: string, reasons: string[]): void {
  if (!isPlainObject(raw)) {
    reasons.push(`${path}结构无法识别`)
    return
  }
  collectUnknownKeys(raw, FILTER_KEYS, path, reasons)
  if (raw.operator !== undefined && (typeof raw.operator !== 'string' || !SUPPORTED_FILTER_OPERATORS.has(raw.operator))) {
    reasons.push(`${path}包含不支持的筛选运算符：${String(raw.operator)}`)
  }
  if (raw.values !== undefined) {
    if (!Array.isArray(raw.values)) {
      reasons.push(`${path}的筛选值列表结构无法识别`)
    } else if (raw.values.some((v) => !isScalarValue(v))) {
      reasons.push(`${path}包含不支持的筛选值写法`)
    } else {
      inspectNumbers(raw.values, path, reasons)
    }
  }
  if (raw.parameterId !== undefined) {
    if (typeof raw.parameterId !== 'string') {
      reasons.push(`${path}引用的参数无法识别`)
    } else if (Array.isArray(raw.values) && raw.values.length > 0) {
      reasons.push(`${path}同时写了参数和筛选值`)
    }
  }
  if (raw.dateOffset !== undefined) inspectDateOffset(raw.dateOffset, raw.parameterId !== undefined, path, reasons)
}

function inspectDateOffset(raw: unknown, hasParameter: boolean, path: string, reasons: string[]): void {
  if (!isPlainObject(raw)) {
    reasons.push(`${path}的时间偏移结构无法识别`)
    return
  }
  collectUnknownKeys(raw, DATE_OFFSET_KEYS, `${path}的时间偏移`, reasons)
  if (typeof raw.unit !== 'string' || !SUPPORTED_OFFSET_UNITS.has(raw.unit)) {
    reasons.push(`${path}包含不支持的时间偏移单位：${String(raw.unit)}`)
  }
  if (!Number.isInteger(raw.amount)) reasons.push(`${path}的时间偏移量无法识别`)
  if (!hasParameter) reasons.push(`${path}没有引用参数却写了时间偏移`)
}

/** Whether a fixed default has a shape the default value control can show and write back. */
function isFixedDefaultShape(type: unknown, value: unknown): boolean {
  switch (type) {
    case 'SINGLE_SELECT':
      return isScalarValue(value)
    case 'MULTI_SELECT':
      return Array.isArray(value) && value.every(isScalarValue)
    case 'DATE_RANGE':
      return Array.isArray(value) && value.length === 2 && value.every((v) => v === null || typeof v === 'string')
    case 'MONTH':
      return typeof value === 'string'
    default:
      return false
  }
}

function inspectParameterDefault(raw: unknown, type: ReportParameterType, scope: string, reasons: string[]): void {
  if (!isPlainObject(raw)) {
    reasons.push(`${scope}的默认值结构无法识别`)
    return
  }
  if (raw.mode === 'FIXED') {
    collectUnknownKeys(raw, FIXED_DEFAULT_KEYS, `${scope}的默认值`, reasons)
    if (!isFixedDefaultShape(type, raw.value)) reasons.push(`${scope}包含不支持的默认值写法`)
    inspectNumbers([raw.value].flat(), `${scope}的默认值`, reasons)
  } else if (raw.mode === 'RELATIVE') {
    collectUnknownKeys(raw, RELATIVE_DEFAULT_KEYS, `${scope}的默认值`, reasons)
    if (!(RELATIVE_PRESETS_BY_TYPE[type] as readonly unknown[]).includes(raw.preset)) {
      reasons.push(`${scope}包含不支持的相对默认值：${String(raw.preset)}`)
    }
  } else {
    reasons.push(`${scope}包含不支持的默认值方式：${String(raw.mode)}`)
  }
}

function inspectParameter(raw: unknown, index: number, reasons: string[]): void {
  const scope = `参数 #${index + 1}`
  if (!isPlainObject(raw) || typeof raw.id !== 'string' || typeof raw.name !== 'string') {
    reasons.push(`${scope}结构无法识别`)
    return
  }
  collectUnknownKeys(raw, PARAMETER_KEYS, scope, reasons)
  if (raw.required !== undefined && typeof raw.required !== 'boolean') {
    reasons.push(`${scope}的必填设置无法识别`)
  }
  if (typeof raw.type !== 'string' || !SUPPORTED_PARAMETER_TYPES.has(raw.type)) {
    reasons.push(`${scope}包含不支持的参数类型：${String(raw.type)}`)
    return
  }
  const type = raw.type as ReportParameterType
  const isDate = type === 'DATE_RANGE' || type === 'MONTH'
  if (raw.valueType !== undefined) {
    if (isDate || typeof raw.valueType !== 'string' || !SUPPORTED_VALUE_TYPES.has(raw.valueType)) {
      reasons.push(`${scope}包含不支持的值类型：${String(raw.valueType)}`)
    }
  }
  if (raw.optionSource !== undefined) {
    const source = raw.optionSource
    if (!isPlainObject(source) || typeof source.datasetId !== 'number' || typeof source.fieldId !== 'number') {
      reasons.push(`${scope}的候选值来源结构无法识别`)
    } else {
      collectUnknownKeys(source, OPTION_SOURCE_KEYS, `${scope}的候选值来源`, reasons)
      if (isDate) reasons.push(`${scope}是日期类参数，却写了候选值来源`)
    }
  }
  if (raw.defaultValue !== undefined) inspectParameterDefault(raw.defaultValue, type, scope, reasons)
}

function inspectTextParts(raw: unknown, text: unknown, scope: string, reasons: string[]): void {
  if (!Array.isArray(raw)) {
    reasons.push(`${scope}的文字分段结构无法识别`)
    return
  }
  if (raw.length > 0 && text !== '') reasons.push(`${scope}同时写了文字和文字分段`)
  raw.forEach((part: unknown, i) => {
    const partScope = `${scope}的文字分段 #${i + 1}`
    if (!isPlainObject(part)) {
      reasons.push(`${partScope}结构无法识别`)
    } else if (part.type === 'LITERAL') {
      collectUnknownKeys(part, LITERAL_PART_KEYS, partScope, reasons)
      if (typeof part.text !== 'string') reasons.push(`${partScope}结构无法识别`)
    } else if (part.type === 'PARAMETER') {
      collectUnknownKeys(part, PARAMETER_PART_KEYS, partScope, reasons)
      if (typeof part.parameterId !== 'string') reasons.push(`${partScope}结构无法识别`)
    } else {
      reasons.push(`${partScope}包含不支持的类型：${String(part.type)}`)
    }
  })
}

function inspectSource(raw: unknown, index: number, reasons: string[]): void {
  const scope = `来源 #${index + 1}`
  if (!isPlainObject(raw)) {
    reasons.push(`${scope}结构无法识别`)
    return
  }
  collectUnknownKeys(raw, SOURCE_KEYS, scope, reasons)
  if (raw.filters !== undefined) {
    if (!Array.isArray(raw.filters)) {
      reasons.push(`${scope}的筛选条件结构无法识别`)
    } else {
      raw.filters.forEach((f, i) => inspectFilter(f, `${scope}的筛选条件 #${i + 1}`, reasons))
    }
  }
  if (raw.links !== undefined) inspectLinks(raw.links, scope, reasons)
}

function inspectLinks(raw: unknown, scope: string, reasons: string[]): void {
  if (!Array.isArray(raw)) {
    reasons.push(`${scope}的来源关联结构无法识别`)
    return
  }
  if (raw.length > MAX_SOURCE_LINKS) {
    reasons.push(`${scope}包含 ${raw.length} 条来源关联（当前版本最多支持 ${MAX_SOURCE_LINKS} 条）`)
  }
  raw.forEach((link: unknown, i) => {
    const linkScope = `${scope}的来源关联 #${i + 1}`
    if (!isPlainObject(link) || !Number.isInteger(link.fieldId) || typeof link.cellId !== 'string') {
      reasons.push(`${linkScope}结构无法识别`)
      return
    }
    collectUnknownKeys(link, LINK_KEYS, linkScope, reasons)
  })
}

function isIntegerBetween(value: unknown, min: number, max: number): boolean {
  return Number.isInteger(value) && (value as number) >= min && (value as number) <= max
}

function inspectColumnWidths(raw: unknown, reasons: string[]): void {
  if (!Array.isArray(raw)) {
    reasons.push('模板列宽列表结构无法识别')
    return
  }
  raw.forEach((item: unknown, i) => {
    const scope = `列宽 #${i + 1}`
    if (!isPlainObject(item)) {
      reasons.push(`${scope}结构无法识别`)
      return
    }
    collectUnknownKeys(item, COLUMN_WIDTH_KEYS, scope, reasons)
    if (!isIntegerBetween(item.column, 1, Infinity)) reasons.push(`${scope}的列号无法识别`)
    if (!isIntegerBetween(item.width, MIN_COLUMN_WIDTH, MAX_COLUMN_WIDTH)) {
      reasons.push(`${scope}包含不支持的宽度：${String(item.width)}`)
    }
  })
}

function inspectPage(raw: unknown, reasons: string[]): void {
  if (!isPlainObject(raw)) {
    reasons.push('页面设置结构无法识别')
    return
  }
  collectUnknownKeys(raw, PAGE_KEYS, '页面设置', reasons)
  if (raw.paper !== undefined && !SUPPORTED_PAPERS.has(raw.paper)) {
    reasons.push(`页面设置包含不支持的纸张：${String(raw.paper)}`)
  }
  if (raw.orientation !== undefined && !SUPPORTED_ORIENTATIONS.has(raw.orientation)) {
    reasons.push(`页面设置包含不支持的方向：${String(raw.orientation)}`)
  }
  if (raw.margins !== undefined) inspectMargins(raw.margins, reasons)
  if (raw.headerRows !== undefined) inspectHeaderRows(raw.headerRows, reasons)
}

function inspectMargins(raw: unknown, reasons: string[]): void {
  if (!isPlainObject(raw)) {
    reasons.push('页边距结构无法识别')
    return
  }
  collectUnknownKeys(raw, new Set(MARGIN_SIDES), '页边距', reasons)
  if (MARGIN_SIDES.some((side) => !isIntegerBetween(raw[side], MIN_MARGINS[side], MAX_MARGIN))) {
    reasons.push('页边距缺少一边，或包含不支持的值')
  }
}

function inspectHeaderRows(raw: unknown, reasons: string[]): void {
  if (!isPlainObject(raw)) {
    reasons.push('重复表头行结构无法识别')
    return
  }
  collectUnknownKeys(raw, HEADER_ROWS_KEYS, '重复表头行', reasons)
  if (raw.mode === 'ROWS') {
    const from = raw.from as number
    const last = Math.min(from + MAX_HEADER_ROWS - 1, MAX_HEADER_ROW_NUMBER)
    if (!isIntegerBetween(from, 1, MAX_HEADER_ROW_NUMBER) || !isIntegerBetween(raw.to, from, last)) {
      reasons.push('重复表头行的行号无法识别')
    }
  } else if (raw.mode !== 'AUTO' && raw.mode !== 'NONE') {
    reasons.push(`页面设置包含不支持的重复表头方式：${String(raw.mode)}`)
  } else if (raw.from !== undefined || raw.to !== undefined) {
    reasons.push(`重复表头方式 ${raw.mode} 写了行号`)
  }
}

function inspectParent(raw: unknown, label: string, scope: string, reasons: string[]): void {
  if (!isPlainObject(raw)) {
    reasons.push(`${scope}的${label}结构无法识别`)
    return
  }
  collectUnknownKeys(raw, PARENT_KEYS, `${scope}的${label}`, reasons)
  if (typeof raw.mode !== 'string' || !SUPPORTED_PARENT_MODES.has(raw.mode)) {
    reasons.push(`${scope}包含不支持的${label}模式：${String(raw.mode)}`)
  }
}

function inspectStyle(raw: unknown, scope: string, reasons: string[]): void {
  if (!isPlainObject(raw)) {
    reasons.push(`${scope}的样式结构无法识别`)
    return
  }
  collectUnknownKeys(raw, STYLE_KEYS, `${scope}的样式`, reasons)
  if (raw.align !== undefined && (typeof raw.align !== 'string' || !SUPPORTED_ALIGNS.has(raw.align))) {
    reasons.push(`${scope}包含不支持的对齐方式：${String(raw.align)}`)
  }
  for (const flag of ['bold', 'italic']) {
    if (raw[flag] !== undefined && typeof raw[flag] !== 'boolean') reasons.push(`${scope}的字体设置 ${flag} 无法识别`)
  }
  if (raw.fontSize !== undefined && !isFontSize(raw.fontSize)) reasons.push(`${scope}的字号无法识别`)
  if (raw.color !== undefined && !isReportColor(raw.color)) reasons.push(`${scope}的字色无法识别`)
  if (raw.backgroundColor !== undefined && !isReportColor(raw.backgroundColor)) reasons.push(`${scope}的底色无法识别`)
  if (raw.borders !== undefined) {
    if (!isPlainObject(raw.borders)) reasons.push(`${scope}的边框结构无法识别`)
    else {
      collectUnknownKeys(raw.borders, BORDER_SIDE_KEYS, `${scope}的边框`, reasons)
      for (const side of BORDER_SIDES) {
        const line = raw.borders[side]
        if (line === undefined) continue
        if (!isPlainObject(line) || !isBorderStyle(line.style) || (line.color !== undefined && !isReportColor(line.color))) {
          reasons.push(`${scope}的边框 ${side} 无法识别`)
        } else collectUnknownKeys(line, BORDER_KEYS, `${scope}的边框 ${side}`, reasons)
      }
    }
  }
  const format = raw.numberFormat
  if (format === undefined) return
  if (!isPlainObject(format)) {
    reasons.push(`${scope}的数字格式结构无法识别`)
    return
  }
  collectUnknownKeys(format, NUMBER_FORMAT_KEYS, `${scope}的数字格式`, reasons)
  if (typeof format.type !== 'string' || !SUPPORTED_NUMBER_FORMATS.has(format.type)) {
    reasons.push(`${scope}包含不支持的数字格式：${String(format.type)}`)
  } else if (format.decimals !== undefined) {
    if (format.type === 'AUTO' || format.type === 'INTEGER') {
      reasons.push(`${scope}的数字格式 ${format.type} 写了小数位数`)
    } else if (!isIntegerBetween(format.decimals, 0, MAX_NUMBER_DECIMALS)) {
      reasons.push(`${scope}包含不支持的小数位数：${String(format.decimals)}`)
    }
  }
  if (format.grouping !== undefined && typeof format.grouping !== 'boolean') {
    reasons.push(`${scope}的千分位设置无法识别`)
  }
}

function inspectConditions(raw: unknown, scope: string, reasons: string[]): void {
  if (!Array.isArray(raw)) {
    reasons.push(`${scope}的条件格式结构无法识别`)
    return
  }
  if (raw.length > MAX_CELL_CONDITIONS) {
    reasons.push(`${scope}包含 ${raw.length} 条条件格式（当前版本最多支持 ${MAX_CELL_CONDITIONS} 条）`)
  }
  raw.forEach((condition: unknown, i) => inspectCondition(condition, `${scope}的条件 #${i + 1}`, reasons))
}

function inspectCondition(raw: unknown, scope: string, reasons: string[]): void {
  if (!isPlainObject(raw) || !isPlainObject(raw.style)) {
    reasons.push(`${scope}结构无法识别`)
    return
  }
  collectUnknownKeys(raw, CONDITION_KEYS, scope, reasons)
  if (!SUPPORTED_CONDITION_OPERATORS.has(raw.operator)) {
    reasons.push(`${scope}包含不支持的比较方式：${String(raw.operator)}`)
  }
  if (raw.values !== undefined) {
    if (!Array.isArray(raw.values) || raw.values.some((v) => typeof v !== 'string' && !Number.isFinite(v))) {
      reasons.push(`${scope}包含不支持的条件值写法`)
    } else {
      inspectNumbers(raw.values, scope, reasons)
    }
  }
  const { style } = raw
  collectUnknownKeys(style, CONDITION_STYLE_KEYS, `${scope}的效果`, reasons)
  if (style.color !== undefined && !isReportColor(style.color)) reasons.push(`${scope}的字色无法识别`)
  if (style.backgroundColor !== undefined && !isReportColor(style.backgroundColor)) {
    reasons.push(`${scope}的底色无法识别`)
  }
  if (style.bold !== undefined && style.bold !== true) reasons.push(`${scope}的加粗设置无法识别`)
}

function inspectContent(raw: unknown, scope: string, reasons: string[]): void {
  if (!isPlainObject(raw)) {
    reasons.push(`${scope}的内容结构无法识别`)
    return
  }
  const type = raw.type
  if (typeof type !== 'string' || !SUPPORTED_CONTENT_TYPES.has(type)) {
    reasons.push(`${scope}包含不支持的格子类型：${String(type)}`)
    return
  }
  switch (type) {
    case 'TEXT':
      collectUnknownKeys(raw, TEXT_CONTENT_KEYS, `${scope}文字内容`, reasons)
      if (raw.parts !== undefined) inspectTextParts(raw.parts, raw.text, scope, reasons)
      break
    case 'GROUP':
      collectUnknownKeys(raw, GROUP_CONTENT_KEYS, `${scope}分组内容`, reasons)
      if (raw.timeGrain !== undefined && (typeof raw.timeGrain !== 'string' || !SUPPORTED_TIME_GRAINS.has(raw.timeGrain))) {
        reasons.push(`${scope}包含不支持的时间粒度：${String(raw.timeGrain)}`)
      }
      if (raw.direction !== undefined && (typeof raw.direction !== 'string' || !SUPPORTED_SORT_DIRECTIONS.has(raw.direction))) {
        reasons.push(`${scope}包含不支持的排序方向：${String(raw.direction)}`)
      }
      break
    case 'DETAIL':
      collectUnknownKeys(raw, DETAIL_CONTENT_KEYS, `${scope}明细内容`, reasons)
      if (raw.sorts !== undefined) {
        if (!Array.isArray(raw.sorts)) {
          reasons.push(`${scope}的排序配置结构无法识别`)
        } else {
          raw.sorts.forEach((s, i) => {
            if (!isPlainObject(s)) {
              reasons.push(`${scope}的排序 #${i + 1} 结构无法识别`)
              return
            }
            collectUnknownKeys(s, SORT_KEYS, `${scope}的排序 #${i + 1}`, reasons)
            if (s.direction !== undefined && (typeof s.direction !== 'string' || !SUPPORTED_SORT_DIRECTIONS.has(s.direction))) {
              reasons.push(`${scope}的排序 #${i + 1} 包含不支持的排序方向：${String(s.direction)}`)
            }
          })
        }
      }
      break
    case 'VALUE':
      collectUnknownKeys(raw, VALUE_CONTENT_KEYS, `${scope}取值内容`, reasons)
      break
    case 'AGGREGATE':
      collectUnknownKeys(raw, AGGREGATE_CONTENT_KEYS, `${scope}汇总内容`, reasons)
      if (typeof raw.aggregation !== 'string' || !SUPPORTED_AGGREGATIONS.has(raw.aggregation)) {
        reasons.push(`${scope}包含不支持的汇总方式：${String(raw.aggregation)}`)
      }
      break
    case 'FORMULA':
      collectUnknownKeys(raw, FORMULA_CONTENT_KEYS, `${scope}公式内容`, reasons)
      if (typeof raw.expression !== 'string') reasons.push(`${scope}的公式无法识别`)
      break
  }
}

function inspectCell(raw: unknown, index: number, reasons: string[]): void {
  const scope = `格子 #${index + 1}`
  if (!isPlainObject(raw)) {
    reasons.push(`${scope}结构无法识别`)
    return
  }
  collectUnknownKeys(raw, CELL_KEYS, scope, reasons)
  if (raw.expand !== undefined && (typeof raw.expand !== 'string' || !SUPPORTED_EXPAND.has(raw.expand))) {
    reasons.push(`${scope}包含不支持的扩展方向：${String(raw.expand)}`)
  }
  for (const [key, label] of [['rowSpan', '合并行数'], ['columnSpan', '合并列数']] as const) {
    if (raw[key] !== undefined && !isIntegerBetween(raw[key], 1, Infinity)) {
      reasons.push(`${scope}的${label}无法识别`)
    }
  }
  if (raw.leftParent !== undefined) inspectParent(raw.leftParent, '左父格', scope, reasons)
  if (raw.upParent !== undefined) inspectParent(raw.upParent, '上父格', scope, reasons)
  if (raw.style !== undefined) inspectStyle(raw.style, scope, reasons)
  if (raw.conditions !== undefined) inspectConditions(raw.conditions, scope, reasons)
  inspectContent(raw.content, scope, reasons)
}

/**
 * Inspects a template object loaded from the server for unknown version, unknown content types,
 * unknown enum values or unrecognized fields. Returns `{ supported: true, reasons: [] }` when
 * every part is understood by this version of the frontend.
 */
export function inspectTemplateCompatibility(raw: unknown): TemplateCompatibilityResult {
  const reasons: string[] = []
  if (!isPlainObject(raw)) {
    return { supported: false, reasons: ['模板结构无法识别'] }
  }

  if (raw.templateVersion !== SUPPORTED_TEMPLATE_VERSION) {
    reasons.push(`不支持的模板版本（templateVersion = ${String(raw.templateVersion)}）`)
  }

  collectUnknownKeys(raw, TEMPLATE_KEYS, '模板', reasons)

  if (typeof raw.rowCount !== 'number' || !Number.isInteger(raw.rowCount) || raw.rowCount < 1) {
    reasons.push('模板行数无效')
  }
  if (typeof raw.columnCount !== 'number' || !Number.isInteger(raw.columnCount) || raw.columnCount < 1) {
    reasons.push('模板列数无效')
  }

  if (raw.parameters !== undefined) {
    if (!Array.isArray(raw.parameters)) {
      reasons.push('模板参数列表结构无法识别')
    } else {
      if (raw.parameters.length > MAX_PARAMETERS) {
        reasons.push(`模板包含 ${raw.parameters.length} 个参数（当前版本最多支持 ${MAX_PARAMETERS} 个）`)
      }
      raw.parameters.forEach((p, i) => inspectParameter(p, i, reasons))
    }
  }

  if (raw.columnWidths !== undefined) inspectColumnWidths(raw.columnWidths, reasons)
  if (raw.page !== undefined) inspectPage(raw.page, reasons)

  if (!Array.isArray(raw.sources)) {
    reasons.push('模板来源列表结构无法识别')
  } else {
    if (raw.sources.length > MAX_SOURCES) {
      reasons.push(`模板包含 ${raw.sources.length} 个数据来源（当前版本最多支持 ${MAX_SOURCES} 个）`)
    }
    raw.sources.forEach((s, i) => inspectSource(s, i, reasons))
  }

  if (!Array.isArray(raw.cells)) {
    reasons.push('模板格子列表结构无法识别')
  } else {
    raw.cells.forEach((c, i) => inspectCell(c, i, reasons))
  }

  return {
    supported: reasons.length === 0,
    reasons,
  }
}
