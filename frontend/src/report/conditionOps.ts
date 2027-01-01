// Conditional formats in the designer (#671; PRD US-96, 架构 §2.15.15, openapi.yaml `ReportCondition`). Which one is met
// is never worked out here: only the backend knows the values, and the result has the styles already.
// A value that is not filled in yet, or cannot be stored, is `null` for a number and `''` for a text. It stays in the
// draft, is pointed out at its input, and keeps the draft from being sent (`unfinishedCondition`).
import type {
  DataType,
  ReportCell,
  ReportCondition,
  ReportConditionOperator,
  ReportConditionStyle,
  ReportProblem,
  ReportTemplate,
} from '../api/types'
import { decimalShape, inexactNumberMessage, isUnsafeInteger, parseExactNumber } from '../utils/exactNumber'
import { charCount } from '../views/datasources/validation'
import {
  MAX_CELL_CONDITIONS,
  MAX_CONDITION_DECIMALS,
  MAX_CONDITION_DIGITS,
  MAX_CONDITION_TEXT_LENGTH,
  MAX_TEMPLATE_CONDITIONS,
  totalConditions,
} from './conditionLimits'
import { cellLabel, cloneTemplate, sortCellsByPosition, type CellCoord, type GridMutationResult } from './gridModel'
import { isBoundContent, type DatasetFieldsLookup } from './templateOps'

/**
 * What a cell shows, as far as conditions are concerned. `formula`: a number, a text or anything else, which only the
 * backend finds out; `unknown`: the fields of its dataset are not there (yet).
 */
export type ConditionCellType = 'number' | 'text' | 'formula' | 'unknown' | 'date' | 'boolean'

export const CONDITION_CELL_TYPES: Readonly<Record<ConditionCellType, string>> = {
  number: '数字格',
  text: '文字格',
  formula: '公式格',
  unknown: '类型未知的格子',
  date: '日期格',
  boolean: '布尔格',
}

export const CONDITION_OPERATOR_LABELS: Readonly<Record<ReportConditionOperator, string>> = {
  GT: '大于',
  GTE: '大于等于',
  LT: '小于',
  LTE: '小于等于',
  EQ: '等于',
  NE: '不等于',
  BETWEEN: '介于',
  CONTAINS: '包含',
  NOT_CONTAINS: '不包含',
  IS_EMPTY: '为空',
  IS_NOT_EMPTY: '不为空',
}

export const CONDITION_OPERATORS = {
  number: ['GT', 'GTE', 'LT', 'LTE', 'EQ', 'NE', 'BETWEEN'],
  text: ['EQ', 'NE', 'CONTAINS', 'NOT_CONTAINS'],
  empty: ['IS_EMPTY', 'IS_NOT_EMPTY'],
} as const satisfies Record<string, readonly ReportConditionOperator[]>

/** What a condition compares with; `empty`: nothing. */
export type ConditionKind = keyof typeof CONDITION_OPERATORS
export const CONDITION_KINDS = ['number', 'text', 'empty'] as const satisfies readonly ConditionKind[]

export type ConditionValue = number | string | null

const FIELD_TYPES: Readonly<Record<DataType, ConditionCellType>> = {
  INTEGER: 'number',
  DECIMAL: 'number',
  STRING: 'text',
  DATE: 'date',
  DATETIME: 'date',
  BOOLEAN: 'boolean',
  UNKNOWN: 'unknown',
}

/** The same as `dataType` of its result. */
export function conditionCellType(
  template: ReportTemplate,
  cell: ReportCell,
  fieldsLookup: DatasetFieldsLookup,
): ConditionCellType {
  const { content } = cell
  if (content?.type === 'TEXT') return 'text'
  if (content?.type === 'FORMULA') return 'formula'
  if (!isBoundContent(content) || !Array.isArray(template.sources)) return 'unknown'
  if (content.type === 'AGGREGATE' && content.aggregation !== 'MIN' && content.aggregation !== 'MAX') return 'number'
  if (content.type === 'GROUP' && content.timeGrain) return 'date'
  const datasetId = template.sources.find((s) => s.id === content.sourceId)?.datasetId
  const field = datasetId === undefined ? undefined : fieldsLookup(datasetId)?.find((f) => f.id === content.fieldId)
  return field ? FIELD_TYPES[field.dataType] : 'unknown'
}

/** Of a template shown read-only those that can be shown: it may have anything there. */
export function conditionsOf(cell: ReportCell): readonly ReportCondition[] {
  if (!Array.isArray(cell.conditions)) return []
  return cell.conditions.filter(
    (c) =>
      Object.hasOwn(CONDITION_OPERATOR_LABELS, c?.operator) &&
      (c.values === undefined || Array.isArray(c.values)) &&
      typeof c.style === 'object' &&
      c.style !== null,
  )
}

/** What cells of a type can be compared with. For formulas both: the backend refuses what does not fit. */
export function kindsFor(type: ConditionCellType): readonly ConditionKind[] {
  switch (type) {
    case 'number':
      return ['number', 'empty']
    case 'text':
      return ['text', 'empty']
    case 'date':
    case 'boolean':
      return []
    default:
      return CONDITION_KINDS
  }
}

export function valuesOf(condition: ReportCondition): readonly ConditionValue[] {
  return condition.values ?? []
}

/** `等于` and `不等于` are for both; which one it is depends on the value. */
export function kindOf(condition: ReportCondition): ConditionKind {
  return (
    CONDITION_KINDS.find((kind) => {
      const operators: readonly ReportConditionOperator[] = CONDITION_OPERATORS[kind]
      if (!operators.includes(condition.operator)) return false
      return kind !== 'number' || !isEquality(condition.operator) || typeof valuesOf(condition)[0] !== 'string'
    }) ?? 'empty'
  )
}

function isEquality(operator: ReportConditionOperator): boolean {
  return operator === 'EQ' || operator === 'NE'
}

function valueCount(operator: ReportConditionOperator): number {
  if (operator === 'BETWEEN') return 2
  return operator === 'IS_EMPTY' || operator === 'IS_NOT_EMPTY' ? 0 : 1
}

function build(
  operator: ReportConditionOperator,
  values: readonly ConditionValue[],
  style: ReportConditionStyle,
): ReportCondition {
  return { operator, ...(values.length > 0 ? { values: values as (number | string)[] } : {}), style }
}

/** With as many of its values as the new comparison takes. */
export function withComparison(
  condition: ReportCondition,
  kind: ConditionKind,
  operator: ReportConditionOperator,
): ReportCondition {
  const values = Array.from({ length: valueCount(operator) }, (_, i): ConditionValue => {
    const value = valuesOf(condition)[i] ?? null
    if (kind === 'text') return value === null ? '' : String(value)
    return typeof value === 'string' ? parseConditionNumber(value) : value
  })
  return build(operator, values, condition.style)
}

export function withValue(condition: ReportCondition, index: number, value: ConditionValue): ReportCondition {
  const missing = kindOf(condition) === 'text' ? '' : null
  const values = Array.from({ length: valueCount(condition.operator) }, (_, i) =>
    i === index ? value : (valuesOf(condition)[i] ?? missing),
  )
  return build(condition.operator, values, condition.style)
}

export function withEffect(
  condition: ReportCondition,
  effect: { color?: string | null; backgroundColor?: string | null; bold?: boolean },
): ReportCondition {
  const { color, backgroundColor, bold } = { ...condition.style, ...effect }
  return build(condition.operator, valuesOf(condition), {
    ...(color ? { color } : {}),
    ...(backgroundColor ? { backgroundColor } : {}),
    ...(bold ? { bold: true } : {}),
  })
}

export function newCondition(type: ConditionCellType): ReportCondition {
  const style = { color: '#C00000' }
  return type === 'text' ? build('EQ', [''], style) : build('LT', [null], style)
}

// ---- What is wrong with a condition ----

/** Why a typed number cannot be a condition value; `null` when it can. */
export function conditionNumberError(raw: string): string | null {
  const shape = decimalShape(raw)
  if (!shape) return '请填写数字'
  if (shape.decimals > MAX_CONDITION_DECIMALS) return `最多 ${MAX_CONDITION_DECIMALS} 位小数`
  if (shape.decimals > 0 && shape.digits > MAX_CONDITION_DIGITS) {
    return `带小数的数最多 ${MAX_CONDITION_DIGITS} 位有效数字`
  }
  const n = parseExactNumber(raw)
  return n === null || isUnsafeInteger(n) ? inexactNumberMessage(raw.trim()) : null
}

export function parseConditionNumber(raw: string): number | null {
  return conditionNumberError(raw) === null ? parseExactNumber(raw) : null
}

function valueError(kind: ConditionKind, value: ConditionValue): string | null {
  // What was typed is not in the template, so it may be missing or refused; the input itself says which.
  if (kind === 'number') return typeof value === 'number' ? conditionNumberError(String(value)) : '数字没填或不能用'
  if (typeof value !== 'string') return '请填写文字'
  if (value === '') return '请填写文字；要找空的格子请用“为空”'
  if (value.includes('\0')) return '文字不能包含空字符（NUL）'
  return charCount(value) > MAX_CONDITION_TEXT_LENGTH ? `文字不超过 ${MAX_CONDITION_TEXT_LENGTH} 个字符` : null
}

export interface ConditionErrors {
  /** By value; `null` for one that is right. */
  values: (string | null)[]
  /** Of the condition as a whole. */
  whole: string | null
}

/** What can be told without the type of the cell. */
export function conditionErrors(condition: ReportCondition): ConditionErrors {
  const kind = kindOf(condition)
  const values = valuesOf(condition)
  const count = valueCount(condition.operator)
  const errors = Array.from({ length: count }, (_, i) => valueError(kind, values[i] ?? null))
  let whole: string | null = null
  if (values.length > count) whole = '条件值多了'
  else if (condition.operator === 'BETWEEN' && errors.every((e) => e === null) && values[0]! > values[1]!) {
    whole = '前一个数不能大于后一个'
  } else if (Object.keys(condition.style).length === 0) whole = '字色、底色、加粗至少设一样'
  return { values: errors, whole }
}

/** Why the condition does not fit the cell (any more). Those of formulas are left to the backend. */
export function conditionMisfit(type: ConditionCellType, condition: ReportCondition): string | null {
  const kinds = kindsFor(type)
  if (kinds.length === 0) return `${CONDITION_CELL_TYPES[type]}不能设条件格式`
  if (kinds.includes(kindOf(condition))) return null
  const comparison = CONDITION_OPERATOR_LABELS[condition.operator]
  return type === 'number' ? `现在是数字格，不能用“${comparison}”文字` : `现在是文字格，不能用“${comparison}”数字`
}

/** Cells with a condition that does not fit them, to be pointed out: nothing is removed without being asked for. */
export function misfitCellIds(template: ReportTemplate, fieldsLookup: DatasetFieldsLookup): ReadonlySet<string> {
  const ids = new Set<string>()
  for (const cell of template.cells) {
    const conditions = conditionsOf(cell)
    if (conditions.length === 0) continue
    const type = conditionCellType(template, cell, fieldsLookup)
    if (conditions.some((c) => conditionMisfit(type, c) !== null)) ids.add(cell.id)
  }
  return ids
}

/** The first condition that cannot be sent like this, e.g. `B2 的第 1 条条件：数字没填或不能用`. */
export function unfinishedCondition(
  template: ReportTemplate,
): { cellId: string; index: number; message: string } | null {
  for (const cell of sortCellsByPosition(template.cells)) {
    for (const [index, condition] of (cell.conditions ?? []).entries()) {
      const { values, whole } = conditionErrors(condition)
      const error = values.find((e) => e !== null) ?? whole
      if (!error) continue
      return { cellId: cell.id, index, message: `${cellLabel(cell.row, cell.column)} 的第 ${index + 1} 条条件：${error}` }
    }
  }
  return null
}

/** Where in the conditions of its cell a problem is; `index`: `null` when it is about all of them. */
export function conditionPlace(problem: Pick<ReportProblem, 'path'>): { index: number | null } | null {
  const match = /^cells\[\d+\]\.conditions(?:\[(\d+)\])?/.exec(problem.path)
  return match && { index: match[1] === undefined ? null : Number(match[1]) }
}

/** After the name of the cell, e.g. ` 的第 2 条条件`; empty when it is about something else. */
export function conditionPlaceText(problem: Pick<ReportProblem, 'path'>): string {
  const index = conditionPlace(problem)?.index
  return typeof index === 'number' ? ` 的第 ${index + 1} 条条件` : ''
}

// ---- Several cells ----

/** The same text for the same conditions, whatever the order of their properties. */
function conditionsKey(conditions: readonly ReportCondition[]): string {
  return JSON.stringify(
    conditions.map((c) => [c.operator, valuesOf(c), c.style.color, c.style.backgroundColor, c.style.bold]),
  )
}

export interface ConditionSet {
  conditions: readonly ReportCondition[]
  cells: ReportCell[]
}

/** Cells by the conditions they have; none at all is a set, too. */
export function conditionSets(cells: readonly ReportCell[]): ConditionSet[] {
  const sets = new Map<string, ConditionSet>()
  for (const cell of cells) {
    const conditions = conditionsOf(cell)
    const key = conditionsKey(conditions)
    const set = sets.get(key)
    if (set) set.cells.push(cell)
    else sets.set(key, { conditions, cells: [cell] })
  }
  return [...sets.values()]
}

/** Gives all these cells exactly these conditions. */
export function setConditions(
  template: ReportTemplate,
  selection: CellCoord,
  cellIds: readonly string[],
  conditions: readonly ReportCondition[],
): GridMutationResult {
  const refused = (blockedReason: string) => ({ template, selection, resetParents: [], blockedReason })
  if (conditions.length > MAX_CELL_CONDITIONS) return refused(`每个格子最多 ${MAX_CELL_CONDITIONS} 条条件`)
  const next = cloneTemplate(template)
  const ids = new Set(cellIds)
  for (const cell of next.cells) {
    if (!ids.has(cell.id)) continue
    if (conditions.length > 0) cell.conditions = copyConditions(conditions)
    else delete cell.conditions
  }
  const total = totalConditions(next.cells)
  if (total > MAX_TEMPLATE_CONDITIONS && total > totalConditions(template.cells)) {
    return refused(`整份报表最多 ${MAX_TEMPLATE_CONDITIONS} 条条件，这样改会有 ${total} 条`)
  }
  return { template: next, selection, resetParents: [] }
}

/** Also of what is wrapped in a Vue proxy. */
function copyConditions(conditions: readonly ReportCondition[]): ReportCondition[] {
  return JSON.parse(JSON.stringify(conditions)) as ReportCondition[]
}

/** In one line, e.g. `小于 0：字色 #C00000、加粗`. */
export function describeCondition(condition: ReportCondition): string {
  const quote = kindOf(condition) === 'text' ? (v: ConditionValue) => `“${v ?? ''}”` : (v: ConditionValue) => v ?? '（没填）'
  const values = valuesOf(condition).map(quote).join(' ～ ')
  const { color, backgroundColor, bold } = condition.style
  const effects = [color && `字色 ${color}`, backgroundColor && `底色 ${backgroundColor}`, bold && '加粗'].filter(Boolean)
  const comparison = `${CONDITION_OPERATOR_LABELS[condition.operator]}${values && ` ${values}`}`
  return `${comparison}：${effects.join('、') || '（没有效果）'}`
}
