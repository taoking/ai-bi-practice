// Report parameters inside a `ReportTemplate`: adding, changing and removing them, and what refers to
// them (source filters, text cells). Pure functions, like templateOps.ts
// (openapi.yaml `ReportParameter`, `ReportFilter`, `ReportTextContent`; 架构 §3.7, #565).
import type {
  DatasetField,
  DataType,
  FilterOperator,
  ReportDateOffset,
  ReportFilter,
  ReportParameter,
  ReportParameterSummary,
  ReportParameterType,
  ReportParameterValueType,
  ReportTemplate,
  ReportTextContent,
  ReportTextPart,
} from '../api/types'
import { OPERATOR_LABELS } from '../components/editor/fieldZoneState'
import { OPERATORS_BY_TYPE } from '../spec/rules'
import { charCount } from '../views/datasources/validation'
import {
  cellLabel,
  cloneTemplate,
  findCellAt,
  MAX_TEXT_LENGTH,
  sortCellsByPosition,
  type CellCoord,
  type GridMutationResult,
} from './gridModel'
import { MAX_PARAMETERS } from './parameterValues'
import type { DatasetFieldsLookup } from './templateOps'
import { textPartsOf } from './textParts'

export const MAX_PARAMETER_NAME_LENGTH = 64
export const MAX_TEXT_PARTS = 50
export const MAX_OFFSET_AMOUNT = 3660

export const PARAMETER_TYPES: readonly ReportParameterType[] = ['SINGLE_SELECT', 'MULTI_SELECT', 'DATE_RANGE', 'MONTH']

export const PARAMETER_TYPE_LABELS: Readonly<Record<ReportParameterType, string>> = {
  SINGLE_SELECT: '单选',
  MULTI_SELECT: '多选',
  DATE_RANGE: '日期范围',
  MONTH: '月份',
}

export const OFFSET_UNIT_LABELS: Readonly<Record<ReportDateOffset['unit'], string>> = {
  DAY: '天',
  MONTH: '个月',
  YEAR: '年',
}

const VALUE_TYPES_BY_PARAMETER_TYPE: Readonly<Record<ReportParameterType, readonly ReportParameterValueType[]>> = {
  SINGLE_SELECT: ['STRING', 'INTEGER', 'DECIMAL', 'BOOLEAN'],
  MULTI_SELECT: ['STRING', 'INTEGER', 'DECIMAL'],
  DATE_RANGE: [],
  MONTH: [],
}

const FILTER_OPERATORS_BY_PARAMETER_TYPE: Readonly<Record<ReportParameterType, readonly FilterOperator[]>> = {
  SINGLE_SELECT: ['EQ', 'NE', 'GT', 'GTE', 'LT', 'LTE', 'CONTAINS'],
  MULTI_SELECT: ['IN', 'NOT_IN'],
  DATE_RANGE: ['BETWEEN'],
  MONTH: ['BETWEEN', 'GTE', 'LTE', 'GT', 'LT'],
}

const OFFSET_UNITS_BY_PARAMETER_TYPE: Readonly<Record<ReportParameterType, readonly ReportDateOffset['unit'][]>> = {
  SINGLE_SELECT: [],
  MULTI_SELECT: [],
  DATE_RANGE: ['DAY', 'MONTH', 'YEAR'],
  MONTH: ['MONTH', 'YEAR'],
}

/** A month stands for all its days, so the plain operator names would mislead. */
const MONTH_OPERATOR_LABELS: Readonly<Partial<Record<FilterOperator, string>>> = {
  BETWEEN: '在该月内',
  GTE: '从该月起',
  LTE: '到该月为止',
  GT: '晚于该月',
  LT: '早于该月',
}

export function isSelectType(type: ReportParameterType): boolean {
  return type === 'SINGLE_SELECT' || type === 'MULTI_SELECT'
}

export function allowedValueTypes(type: ReportParameterType): readonly ReportParameterValueType[] {
  return VALUE_TYPES_BY_PARAMETER_TYPE[type] ?? []
}

export function allowedOffsetUnits(type: ReportParameterType): readonly ReportDateOffset['unit'][] {
  return OFFSET_UNITS_BY_PARAMETER_TYPE[type] ?? []
}

/** The parameters of a template; `[]` for none, and for the malformed ones a read-only page may hold. */
export function parametersOf(template: ReportTemplate): readonly ReportParameter[] {
  const list: unknown = template?.parameters
  if (!Array.isArray(list)) return []
  return list.filter(
    (p): p is ReportParameter => typeof p === 'object' && p !== null && typeof (p as { id?: unknown }).id === 'string',
  )
}

function toValueType(dataType: DataType | undefined): ReportParameterValueType | undefined {
  return dataType === 'STRING' || dataType === 'INTEGER' || dataType === 'DECIMAL' || dataType === 'BOOLEAN'
    ? dataType
    : undefined
}

/** Whether `field` can be the option source of a parameter of type `type`. */
export function isOptionField(type: ReportParameterType, field: Pick<DatasetField, 'dataType'>): boolean {
  const vt = toValueType(field.dataType)
  return vt !== undefined && allowedValueTypes(type).includes(vt)
}

/**
 * Value type of a select parameter: as written, else from its option field, else `STRING`.
 * `undefined` for date parameters.
 */
export function effectiveValueType(
  param: ReportParameter,
  fieldsLookup?: DatasetFieldsLookup,
): ReportParameterValueType | undefined {
  if (!isSelectType(param.type)) return undefined
  if (param.valueType) return param.valueType
  const source = param.optionSource
  const field = source ? fieldsLookup?.(source.datasetId)?.find((f) => f.id === source.fieldId) : undefined
  return toValueType(field?.dataType) ?? 'STRING'
}

/** What `GET /api/reports/{id}` would say about this parameter, so both pages share one parameter bar. */
export function toParameterSummary(
  param: ReportParameter,
  fieldsLookup?: DatasetFieldsLookup,
): ReportParameterSummary {
  const valueType = effectiveValueType(param, fieldsLookup)
  return {
    id: param.id,
    name: param.name,
    type: param.type,
    ...(valueType ? { valueType } : {}),
    required: param.required ?? false,
    hasOptions: param.optionSource !== undefined,
    ...(param.defaultValue ? { defaultValue: param.defaultValue } : {}),
  }
}

export function validateParameterName(
  raw: string,
  parameters: readonly ReportParameter[],
  excludeId?: string,
): string | null {
  if (raw.includes('\0')) return '参数名称不能包含空字符（NUL）'
  const trimmed = raw.trim()
  if (trimmed === '') return '请输入参数名称'
  if (charCount(trimmed) > MAX_PARAMETER_NAME_LENGTH) return `参数名称不超过 ${MAX_PARAMETER_NAME_LENGTH} 个字符`
  if (parameters.some((p) => p.id !== excludeId && p.name.trim() === trimmed)) return `参数名称「${trimmed}」已存在`
  return null
}

// ---- Filters that take their value from a parameter ----

/**
 * Operators for a filter on `field` with the value of `param`; `[]` when the two do not fit together.
 * Without `field` (not loaded) only the parameter type decides.
 */
export function parameterOperators(
  param: ReportParameter,
  field: Pick<DatasetField, 'dataType'> | undefined,
  fieldsLookup?: DatasetFieldsLookup,
): readonly FilterOperator[] {
  const byParameter = FILTER_OPERATORS_BY_PARAMETER_TYPE[param.type] ?? []
  if (!field) return byParameter
  const fits = isSelectType(param.type)
    ? field.dataType === effectiveValueType(param, fieldsLookup)
    : field.dataType === 'DATE' || field.dataType === 'DATETIME' // numbers have BETWEEN and GTE too
  if (!fits) return []
  return byParameter.filter((op) => OPERATORS_BY_TYPE[field.dataType].includes(op))
}

export function parameterOperatorLabel(type: ReportParameterType, operator: FilterOperator): string {
  return (type === 'MONTH' ? MONTH_OPERATOR_LABELS[operator] : undefined) ?? OPERATOR_LABELS[operator] ?? operator
}

/** Returns a filter on the same field that takes its value from `param`, keeping operator and offset when allowed. */
export function bindFilterToParameter(
  filter: ReportFilter,
  param: ReportParameter,
  operators: readonly FilterOperator[],
): ReportFilter {
  const offset = filter.dateOffset
  return {
    fieldId: filter.fieldId,
    operator: operators.includes(filter.operator) ? filter.operator : (operators[0] ?? filter.operator),
    parameterId: param.id,
    ...(offset && allowedOffsetUnits(param.type).includes(offset.unit) ? { dateOffset: offset } : {}),
  }
}

// ---- Mutations ----

export interface ParameterUsage {
  /** Readable filter fields, e.g. `订单 · 区域`. */
  filters: string[]
  /** Coordinates of the text cells, e.g. `A1`. */
  cells: string[]
}

export interface ParameterMutationResult extends GridMutationResult {
  /** What the mutation changed besides the parameter itself, to tell the user. */
  notice?: string
}

function unchanged(template: ReportTemplate, selection: CellCoord, blockedReason?: string): ParameterMutationResult {
  return { template, selection, resetParents: [], ...(blockedReason ? { blockedReason } : {}) }
}

export function parameterUsage(
  template: ReportTemplate,
  parameterId: string,
  fieldsLookup?: DatasetFieldsLookup,
): ParameterUsage {
  const filters: string[] = []
  for (const source of template.sources) {
    const fields = fieldsLookup?.(source.datasetId)
    for (const f of source.filters ?? []) {
      if (f.parameterId !== parameterId) continue
      filters.push(`${source.name} · ${fields?.find((x) => x.id === f.fieldId)?.displayName ?? `字段 #${f.fieldId}`}`)
    }
  }
  const cells = sortCellsByPosition(template.cells)
    .filter((c) => textPartsOf(c.content).some((p) => p.type === 'PARAMETER' && p.parameterId === parameterId))
    .map((c) => cellLabel(c.row, c.column))
  return { filters, cells }
}

/** Adds a parameter with a free name and ID, ready to be edited. */
export function addParameter(template: ReportTemplate, selection: CellCoord): ParameterMutationResult {
  const current = parametersOf(template)
  if (current.length >= MAX_PARAMETERS) {
    return unchanged(template, selection, `每份报表最多配置 ${MAX_PARAMETERS} 个参数`)
  }
  const ids = new Set(current.map((p) => p.id))
  const names = new Set(current.map((p) => p.name.trim()))
  let idSeq = 1
  while (ids.has(`p${idSeq}`)) idSeq += 1
  let nameSeq = 1
  while (names.has(`参数${nameSeq}`)) nameSeq += 1
  const next = cloneTemplate(template)
  next.parameters = [
    ...(next.parameters ?? []),
    { id: `p${idSeq}`, name: `参数${nameSeq}`, type: 'SINGLE_SELECT', valueType: 'STRING', required: false },
  ]
  return { template: next, selection, resetParents: [] }
}

/** Parts of a parameter the panel can change. `null` removes an optional part. */
export interface ParameterPatch {
  name?: string
  type?: ReportParameterType
  valueType?: ReportParameterValueType
  required?: boolean
  optionSource?: ReportParameter['optionSource'] | null
  defaultValue?: ReportParameter['defaultValue'] | null
}

function applyPatch(
  param: ReportParameter,
  patch: ParameterPatch,
  fieldsLookup: DatasetFieldsLookup | undefined,
): ReportParameter {
  const before = effectiveValueType(param, fieldsLookup)
  const next: ReportParameter = { ...param }
  if (patch.name !== undefined) next.name = patch.name.trim()
  if (patch.required !== undefined) next.required = patch.required
  if (patch.optionSource === null) {
    // The type came from the field; write it down before the field is gone.
    if (before) next.valueType = before
    delete next.optionSource
  } else if (patch.optionSource) {
    const { datasetId, fieldId } = patch.optionSource
    next.optionSource = { datasetId, fieldId }
    const vt = toValueType(fieldsLookup?.(datasetId)?.find((f) => f.id === fieldId)?.dataType)
    if (vt) next.valueType = vt
    else delete next.valueType
  }
  if (patch.valueType !== undefined) next.valueType = patch.valueType
  if (patch.type !== undefined && patch.type !== param.type) {
    next.type = patch.type
    if (!isSelectType(patch.type)) {
      delete next.valueType
      delete next.optionSource
    } else if (!before || !allowedValueTypes(patch.type).includes(before)) {
      next.valueType = 'STRING'
      delete next.optionSource
    }
  }
  // A fixed default is written in the old type.
  if (next.type !== param.type || effectiveValueType(next, fieldsLookup) !== before) delete next.defaultValue
  if (patch.defaultValue === null) delete next.defaultValue
  else if (patch.defaultValue) next.defaultValue = patch.defaultValue
  return next
}

/**
 * Changes one parameter. When its type changes, filters that refer to it get an operator the new type allows
 * and lose an offset it does not allow. A filter whose field no longer fits keeps the reference: the source
 * panel marks it, and saving is refused until it is fixed.
 */
export function updateParameter(
  template: ReportTemplate,
  parameterId: string,
  patch: ParameterPatch,
  selection: CellCoord,
  fieldsLookup?: DatasetFieldsLookup,
): ParameterMutationResult {
  const current = parametersOf(template).find((p) => p.id === parameterId)
  if (!current) return unchanged(template, selection)
  if (patch.name !== undefined) {
    const err = validateParameterName(patch.name, parametersOf(template), parameterId)
    if (err) return unchanged(template, selection, err)
  }
  const updated = applyPatch(current, patch, fieldsLookup)
  const next = cloneTemplate(template)
  next.parameters = parametersOf(next).map((p) => (p.id === parameterId ? updated : p))

  let adjusted = 0
  let misfits = 0
  if (
    updated.type !== current.type ||
    effectiveValueType(updated, fieldsLookup) !== effectiveValueType(current, fieldsLookup)
  ) {
    next.sources = next.sources.map((source) => {
      if (!source.filters) return source
      const filters = source.filters.map((f) => {
        if (f.parameterId !== parameterId) return f
        const field = fieldsLookup?.(source.datasetId)?.find((x) => x.id === f.fieldId)
        const operators = parameterOperators(updated, field, fieldsLookup)
        if (operators.length === 0) misfits += 1
        const bound = bindFilterToParameter(f, updated, operators)
        if (bound.operator !== f.operator || (f.dateOffset && !bound.dateOffset)) adjusted += 1
        return bound
      })
      return { ...source, filters }
    })
  }
  const notices: string[] = []
  if (adjusted > 0) notices.push(`已按新类型调整 ${adjusted} 条引用「${updated.name}」的筛选条件`)
  if (misfits > 0) notices.push(`有 ${misfits} 条引用「${updated.name}」的筛选条件与新类型不符，请在「数据来源」中修改`)
  return { template: next, selection, resetParents: [], ...(notices.length > 0 ? { notice: notices.join('；') } : {}) }
}

/** Removes a parameter together with the filters and the text parts that refer to it. */
export function removeParameter(
  template: ReportTemplate,
  parameterId: string,
  selection: CellCoord,
): ParameterMutationResult {
  const target = parametersOf(template).find((p) => p.id === parameterId)
  if (!target) return unchanged(template, selection)
  const usage = parameterUsage(template, parameterId)
  const next = cloneTemplate(template)
  const remaining = parametersOf(next).filter((p) => p.id !== parameterId)
  if (remaining.length > 0) next.parameters = [...remaining]
  else delete next.parameters
  next.sources = next.sources.map((s) =>
    s.filters ? { ...s, filters: s.filters.filter((f) => f.parameterId !== parameterId) } : s,
  )
  next.cells = next.cells.map((c) => {
    const parts = textPartsOf(c.content)
    if (!parts.some((p) => p.type === 'PARAMETER' && p.parameterId === parameterId)) return c
    return {
      ...c,
      content: textContentFromParts(parts.filter((p) => p.type !== 'PARAMETER' || p.parameterId !== parameterId)),
    }
  })
  const removed: string[] = []
  if (usage.filters.length > 0) removed.push(`删除 ${usage.filters.length} 条引用它的筛选条件`)
  if (usage.cells.length > 0) removed.push(`从格子 ${usage.cells.join('、')} 的文字里移除该参数`)
  return {
    template: next,
    selection,
    resetParents: [],
    ...(removed.length > 0 ? { notice: `已删除参数「${target.name}」，并${removed.join('，')}` } : {}),
  }
}

// ---- Text cells with parameters ----

/** Joins neighbouring literals; without any parameter left the cell goes back to plain `text`, without `parts`. */
export function textContentFromParts(parts: readonly ReportTextPart[]): ReportTextContent {
  const merged: ReportTextPart[] = []
  for (const part of parts) {
    const last = merged[merged.length - 1]
    if (part.type === 'LITERAL' && last?.type === 'LITERAL') {
      merged[merged.length - 1] = { type: 'LITERAL', text: last.text + part.text }
    } else {
      merged.push(part)
    }
  }
  if (merged.some((p) => p.type === 'PARAMETER')) return { type: 'TEXT', text: '', parts: merged }
  return { type: 'TEXT', text: merged.map((p) => (p.type === 'LITERAL' ? p.text : '')).join('') }
}

export function validateTextParts(parts: readonly ReportTextPart[]): string | null {
  if (parts.length > MAX_TEXT_PARTS) return `文字和参数合计最多 ${MAX_TEXT_PARTS} 段`
  let length = 0
  for (const part of parts) {
    if (part.type !== 'LITERAL') continue
    if (part.text.includes('\0')) return '文字内容不能包含空字符（NUL）'
    length += charCount(part.text)
  }
  return length > MAX_TEXT_LENGTH ? `各段文字合计不超过 ${MAX_TEXT_LENGTH} 个字符` : null
}

/** Replaces the content of a `TEXT` cell that has, or is about to get, `parts`. */
export function setTextCellContent(
  template: ReportTemplate,
  coord: CellCoord,
  content: ReportTextContent,
): GridMutationResult {
  const existing = findCellAt(template, coord.row, coord.column)
  if (!existing || existing.content.type !== 'TEXT') return unchanged(template, coord)
  const err = validateTextParts(content.parts ?? [])
  if (err) return unchanged(template, coord, err)
  const next = cloneTemplate(template)
  next.cells = next.cells.map((c) => (c.id === existing.id ? { ...c, content } : c))
  return { template: next, selection: coord, resetParents: [] }
}
