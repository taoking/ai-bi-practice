// Pure template mutation and display helpers for report sources, filters, cell bindings,
// detail sorts and parent editing (PRD US-96, CR-008 §3.4, openapi.yaml `ReportTemplate`).
import type {
  Aggregation,
  DatasetField,
  ReportCell,
  ReportCellContent,
  ReportDetailSort,
  ReportFilter,
  ReportParent,
  ReportSource,
  ReportTemplate,
  SortDirection,
  TimeGrain,
} from '../api/types'
import { AGGREGATIONS_BY_TYPE, MAX_FILTERS, MAX_SORTS, OPERATORS_BY_TYPE, TIME_GRAIN_TYPES } from '../spec/rules'
import { charCount } from '../views/datasources/validation'
import {
  cellLabel,
  clearCell,
  clearCellsById,
  cloneTemplate,
  describeFormula,
  expandArrow,
  findCellAt,
  formulaOf,
  generateCellId,
  MAX_CELLS,
  replaceCell,
  sortCellsByPosition,
  TEXT_HAS_PARAMETERS_MESSAGE,
  toTextCell,
  validateTextCellValue,
  type CellCoord,
  type GridMutationResult,
  type ParentAxis,
} from './gridModel'
import { lostLinks, withoutLinks } from './lostLinks'
import { MAX_SOURCES } from './sourceLimits'
import { formatTextParts, textPartsOf } from './textParts'

export const MAX_SOURCE_NAME_LENGTH = 64
export const MAX_SOURCE_FILTERS = MAX_FILTERS
export const MAX_DETAIL_SORTS = MAX_SORTS

export type CellEditorKind = 'EMPTY' | 'TEXT' | 'GROUP' | 'DETAIL' | 'VALUE' | 'AGGREGATE' | 'FORMULA'
export type ExpandOption = 'DOWN' | 'RIGHT' | 'NONE'

export type DatasetFieldsLookup = (datasetId: number) => readonly DatasetField[] | undefined

export interface SourceUsageSummary {
  count: number
  cellIds: string[]
  coords: string[]
}

export interface SourceMutationResult extends GridMutationResult {
  /** Coordinates of bound cells that were cleared when deleting or switching a source's dataset. */
  removedCellCoords: string[]
}

export const AGGREGATION_SHORT_LABELS: Readonly<Record<Aggregation, string>> = {
  SUM: '求和',
  AVG: '平均',
  MIN: '最小',
  MAX: '最大',
  COUNT: '计数',
  COUNT_DISTINCT: '去重计数',
}

export const TIME_GRAIN_SHORT_LABELS: Readonly<Record<TimeGrain, string>> = {
  DAY: '按日',
  WEEK: '按周',
  MONTH: '按月',
  QUARTER: '按季',
  YEAR: '按年',
}

export const SORT_DIRECTION_LABELS: Readonly<Record<SortDirection, string>> = {
  ASC: '升序',
  DESC: '降序',
}

export function isBoundContent(
  content: ReportCellContent | { type?: unknown } | null | undefined,
): content is Exclude<ReportCellContent, { type: 'TEXT' | 'FORMULA' }> {
  if (!content || typeof content !== 'object') return false
  const t = (content as { type?: unknown }).type
  return t === 'GROUP' || t === 'DETAIL' || t === 'VALUE' || t === 'AGGREGATE'
}

export function isDateField(field: Pick<DatasetField, 'dataType'> | undefined): boolean {
  return field !== undefined && TIME_GRAIN_TYPES.includes(field.dataType)
}

/** Visible, non-UNKNOWN fields usable in report sources and cell bindings, sorted by ordinal. */
export function usableReportFields(fields: readonly DatasetField[]): DatasetField[] {
  return fields
    .filter((f) => !f.hidden && f.dataType !== 'UNKNOWN')
    .sort((a, b) => a.ordinal - b.ordinal)
}

/**
 * Fields offered in a picker: all `usableReportFields`, plus `currentFieldId` if it is already
 * referenced by the template (even if hidden or UNKNOWN) so existing configuration stays visible.
 */
export function selectableFieldsFor(
  fields: readonly DatasetField[],
  currentFieldId?: number,
): DatasetField[] {
  const usable = usableReportFields(fields)
  if (currentFieldId === undefined || usable.some((f) => f.id === currentFieldId)) {
    return usable
  }
  const existing = fields.find((f) => f.id === currentFieldId)
  return existing ? [existing, ...usable] : usable
}

export function allowedAggregationsFor(field: Pick<DatasetField, 'dataType'> | undefined): readonly Aggregation[] {
  if (!field) return ['SUM', 'AVG', 'MIN', 'MAX', 'COUNT', 'COUNT_DISTINCT']
  return AGGREGATIONS_BY_TYPE[field.dataType]
}

export function defaultAggregationFor(field: DatasetField | undefined): Aggregation {
  if (!field) return 'SUM'
  const allowed = AGGREGATIONS_BY_TYPE[field.dataType]
  if (allowed.length === 0) return 'COUNT'
  if (field.role === 'DIMENSION') {
    return allowed.includes('COUNT_DISTINCT') ? 'COUNT_DISTINCT' : allowed[0]
  }
  if (field.defaultAggregation && allowed.includes(field.defaultAggregation)) {
    return field.defaultAggregation
  }
  return allowed[0]
}

export function generateSourceId(existingIds: ReadonlySet<string>): string {
  let seq = 1
  while (existingIds.has(`s${seq}`)) {
    seq += 1
  }
  return `s${seq}`
}

export function validateSourceName(
  raw: string,
  sources: readonly ReportSource[],
  excludeSourceId?: string,
): string | null {
  if (raw.includes('\0')) return '来源名称不能包含空字符（NUL）'
  const trimmed = raw.trim()
  if (trimmed.length === 0) return '请输入来源名称'
  if (charCount(trimmed) > MAX_SOURCE_NAME_LENGTH) {
    return `来源名称不超过 ${MAX_SOURCE_NAME_LENGTH} 个字符`
  }
  const dup = sources.some((s) => s.id !== excludeSourceId && s.name.trim() === trimmed)
  if (dup) return `来源名称「${trimmed}」已存在`
  return null
}

/** `base`, or `base 2`, `base 3`… when that is taken: the same dataset may be added several times. */
export function uniqueSourceName(base: string, sources: readonly ReportSource[]): string {
  const taken = new Set(sources.map((s) => s.name.trim()))
  const chars = [...base.trim()]
  let name = chars.slice(0, MAX_SOURCE_NAME_LENGTH).join('').trim()
  for (let i = 2; taken.has(name); i++) {
    const suffix = ` ${i}`
    name = `${chars.slice(0, MAX_SOURCE_NAME_LENGTH - suffix.length).join('').trim()}${suffix}`
  }
  return name
}

// ---- Source operations ----

export function countCellsUsingSource(template: ReportTemplate, sourceId: string): SourceUsageSummary {
  const cellIds: string[] = []
  const coords: string[] = []
  for (const cell of sortCellsByPosition(template.cells)) {
    if (isBoundContent(cell.content) && cell.content.sourceId === sourceId) {
      cellIds.push(cell.id)
      coords.push(cellLabel(cell.row, cell.column))
    }
  }
  return { count: cellIds.length, cellIds, coords }
}

export function addSource(
  template: ReportTemplate,
  input: { name: string; datasetId: number },
  selection: CellCoord,
): SourceMutationResult {
  if (template.sources.length >= MAX_SOURCES) {
    return {
      template,
      selection,
      resetParents: [],
      removedCellCoords: [],
      blockedReason: `最多添加 ${MAX_SOURCES} 个数据来源`,
    }
  }
  const nameErr = validateSourceName(input.name, template.sources)
  if (nameErr) {
    return { template, selection, resetParents: [], removedCellCoords: [], blockedReason: nameErr }
  }
  const next = cloneTemplate(template)
  const id = generateSourceId(new Set(next.sources.map((s) => s.id)))
  next.sources.push({
    id,
    name: input.name.trim(),
    datasetId: input.datasetId,
    filters: [],
  })
  return { template: next, selection, resetParents: [], removedCellCoords: [] }
}

export function updateSourceName(
  template: ReportTemplate,
  sourceId: string,
  name: string,
  selection: CellCoord,
): SourceMutationResult {
  const idx = template.sources.findIndex((s) => s.id === sourceId)
  if (idx === -1) {
    return { template, selection, resetParents: [], removedCellCoords: [] }
  }
  const err = validateSourceName(name, template.sources, sourceId)
  if (err) {
    return { template, selection, resetParents: [], removedCellCoords: [], blockedReason: err }
  }
  const next = cloneTemplate(template)
  next.sources[idx] = { ...next.sources[idx], name: name.trim() }
  return { template: next, selection, resetParents: [], removedCellCoords: [] }
}

/**
 * Clears the cells bound to `sourceId`, and removes the links to them. Merged ones stay merged, as when they are
 * cleared by hand.
 */
function clearSourceCells(template: ReportTemplate, sourceId: string, selection: CellCoord): SourceMutationResult {
  const bound = template.cells.filter((c) => isBoundContent(c.content) && c.content.sourceId === sourceId)
  const cleared = clearCellsById(template, new Set(bound.map((c) => c.id)))
  return {
    template: withoutLinks(cleared.template, lostLinks(template, cleared.template)),
    resetParents: cleared.resetParents,
    selection,
    removedCellCoords: bound.map((c) => cellLabel(c.row, c.column)),
  }
}

/**
 * Changes the dataset of an existing source. Clears the source's filters and links (their `fieldId`s belong
 * to the old dataset) and the cells bound to that source (resetting dangling `CELL` parents, and removing the
 * links of other sources to them).
 */
export function changeSourceDataset(
  template: ReportTemplate,
  sourceId: string,
  datasetId: number,
  selection: CellCoord,
): SourceMutationResult {
  const idx = template.sources.findIndex((s) => s.id === sourceId)
  if (idx === -1 || template.sources[idx].datasetId === datasetId) {
    return { template, selection, resetParents: [], removedCellCoords: [] }
  }
  const next = cloneTemplate(template)
  next.sources[idx] = { ...next.sources[idx], datasetId, filters: [] }
  delete next.sources[idx].links
  return clearSourceCells(next, sourceId, selection)
}

/**
 * Removes `sourceId`, clears every cell bound to that source, and resets any other cell whose
 * explicit `CELL` parent pointed to a cleared cell back to `AUTO`. Links of the source go with it, and so do those
 * of other sources to its `GROUP` cells.
 */
export function removeSource(
  template: ReportTemplate,
  sourceId: string,
  selection: CellCoord,
): SourceMutationResult {
  if (!template.sources.some((s) => s.id === sourceId)) {
    return { template, selection, resetParents: [], removedCellCoords: [] }
  }
  const next = cloneTemplate(template)
  next.sources = next.sources.filter((s) => s.id !== sourceId)
  return clearSourceCells(next, sourceId, selection)
}

/** A filter with a parameter carries no `values`; a fixed one always has the list. */
function cloneFilter(f: ReportFilter): ReportFilter {
  return f.parameterId !== undefined ? { ...f } : { ...f, values: [...(f.values ?? [])] }
}

export function updateSourceFilters(
  template: ReportTemplate,
  sourceId: string,
  filters: readonly ReportFilter[],
  selection: CellCoord,
): GridMutationResult {
  const idx = template.sources.findIndex((s) => s.id === sourceId)
  if (idx === -1) return { template, selection, resetParents: [] }
  if (filters.length > MAX_SOURCE_FILTERS) {
    return {
      template,
      selection,
      resetParents: [],
      blockedReason: `每个数据来源最多配置 ${MAX_SOURCE_FILTERS} 条筛选条件`,
    }
  }
  const next = cloneTemplate(template)
  next.sources[idx] = { ...next.sources[idx], filters: filters.map(cloneFilter) }
  return { template: next, selection, resetParents: [] }
}

export function addSourceFilter(
  template: ReportTemplate,
  sourceId: string,
  field: DatasetField,
  selection: CellCoord,
): GridMutationResult {
  const source = template.sources.find((s) => s.id === sourceId)
  if (!source) return { template, selection, resetParents: [] }
  const current = source.filters ?? []
  if (current.length >= MAX_SOURCE_FILTERS) {
    return {
      template,
      selection,
      resetParents: [],
      blockedReason: `每个数据来源最多配置 ${MAX_SOURCE_FILTERS} 条筛选条件`,
    }
  }
  const operator = OPERATORS_BY_TYPE[field.dataType][0]
  if (!operator) {
    return {
      template,
      selection,
      resetParents: [],
      blockedReason: `字段「${field.displayName}」是未知类型，不能用作筛选条件`,
    }
  }
  const nextFilter: ReportFilter = { fieldId: field.id, operator, values: [] }
  return updateSourceFilters(template, sourceId, [...current, nextFilter], selection)
}

// ---- Cell content / binding / parent operations ----

export interface BindingDefaults {
  sourceId: string
  field: DatasetField
}

function buildContentForKind(
  kind: Exclude<CellEditorKind, 'EMPTY'>,
  existing: ReportCell | undefined,
  defaults: BindingDefaults | undefined,
): { content: ReportCellContent; expand?: ReportCell['expand'] } | { error: string } {
  if (kind === 'TEXT') {
    return { content: existing?.content.type === 'TEXT' ? existing.content : { type: 'TEXT', text: '' } }
  }
  if (kind === 'FORMULA') {
    return { content: existing?.content.type === 'FORMULA' ? existing.content : { type: 'FORMULA', expression: '' } }
  }

  // Reuse existing sourceId & fieldId when switching between binding kinds if compatible.
  let sourceId: string | undefined
  let fieldId: number | undefined
  if (existing && isBoundContent(existing.content)) {
    sourceId = existing.content.sourceId
    fieldId = existing.content.fieldId
  }
  if (sourceId === undefined && defaults) {
    sourceId = defaults.sourceId
  }
  if (fieldId === undefined && defaults) {
    fieldId = defaults.field.id
  }
  if (!sourceId || fieldId === undefined) {
    return { error: '请先在「数据来源」面板中添加数据来源并选择可用数据集' }
  }
  const activeField = defaults && defaults.field.id === fieldId ? defaults.field : undefined

  switch (kind) {
    case 'GROUP': {
      const existingGroup = existing?.content.type === 'GROUP' ? existing.content : undefined
      const direction: SortDirection = existingGroup?.direction ?? 'ASC'
      const timeGrain: TimeGrain | undefined = isDateField(activeField)
        ? (existingGroup?.timeGrain ?? 'DAY')
        : undefined
      return {
        expand: (existingGroup && existing?.expand) || 'DOWN',
        content: {
          type: 'GROUP',
          sourceId,
          fieldId,
          ...(timeGrain ? { timeGrain } : {}),
          direction,
        },
      }
    }
    case 'DETAIL': {
      const existingSorts =
        existing?.content.type === 'DETAIL' && existing.content.sorts && existing.content.sorts.length > 0
          ? existing.content.sorts.slice(0, MAX_DETAIL_SORTS)
          : [{ fieldId, direction: 'ASC' as const }]
      return {
        expand: 'DOWN',
        content: {
          type: 'DETAIL',
          sourceId,
          fieldId,
          sorts: existingSorts,
        },
      }
    }
    case 'VALUE':
      return {
        content: {
          type: 'VALUE',
          sourceId,
          fieldId,
        },
      }
    case 'AGGREGATE': {
      const allowed = allowedAggregationsFor(activeField)
      const existingAgg = existing?.content.type === 'AGGREGATE' ? existing.content.aggregation : undefined
      const aggregation =
        existingAgg && allowed.includes(existingAgg) ? existingAgg : defaultAggregationFor(activeField)
      return {
        content: {
          type: 'AGGREGATE',
          sourceId,
          fieldId,
          aggregation,
        },
      }
    }
  }
}

/**
 * Switches the cell at `coord` to `kind`.
 * - Switching to `EMPTY` clears the cell, see `clearCell`.
 * - Switching to `TEXT` creates/keeps a `TEXT` cell (allowing empty string `""` as a placeholder).
 * - Switching to `FORMULA` starts with an empty formula, which the backend refuses until something is entered.
 * - Its place, merging, parents and style stay; explicit parents that no longer fit are reset, see `replaceCell`.
 */
export function setCellContentKind(
  template: ReportTemplate,
  coord: CellCoord,
  kind: CellEditorKind,
  defaults?: BindingDefaults,
): GridMutationResult {
  if (kind === 'EMPTY') {
    return clearCell(template, coord)
  }

  const existing = findCellAt(template, coord.row, coord.column)
  const built = buildContentForKind(kind, existing, defaults)
  if ('error' in built) {
    return { template, selection: coord, resetParents: [], blockedReason: built.error }
  }

  const next = cloneTemplate(template)
  if (!existing) {
    if (next.cells.length >= MAX_CELLS) {
      return {
        template,
        selection: coord,
        resetParents: [],
        blockedReason: `非空格子数已达上限（最多 ${MAX_CELLS} 个）`,
      }
    }
    const id = generateCellId(next)
    const newCell: ReportCell = {
      id,
      row: coord.row,
      column: coord.column,
      ...(built.expand ? { expand: built.expand } : {}),
      content: built.content,
    }
    next.cells = sortCellsByPosition([...next.cells, newCell])
    return { template: next, selection: coord, resetParents: [] }
  }

  if (built.content.type === 'TEXT') return replaceCell(template, toTextCell(existing, built.content))
  return replaceCell(template, withExpand({ ...existing, content: built.content }, built.expand))
}

function withExpand(cell: ReportCell, expand: ReportCell['expand']): ReportCell {
  const next = { ...cell, expand }
  if (!expand) delete next.expand
  return next
}

/**
 * Updates text of a `TEXT` cell in the inspector panel without deleting the cell when text is `""`
 * (an empty text cell is explicitly valid in openapi.yaml for aligning side-by-side blocks).
 */
export function updateTextCellValue(
  template: ReportTemplate,
  coord: CellCoord,
  text: string,
): GridMutationResult {
  const err = validateTextCellValue(text)
  if (err) return { template, selection: coord, resetParents: [], blockedReason: err }

  const existing = findCellAt(template, coord.row, coord.column)
  if (!existing || existing.content.type !== 'TEXT') {
    return { template, selection: coord, resetParents: [] }
  }
  if (textPartsOf(existing.content).length > 0) {
    return { template, selection: coord, resetParents: [], blockedReason: TEXT_HAS_PARAMETERS_MESSAGE }
  }
  const next = cloneTemplate(template)
  next.cells = sortCellsByPosition(
    next.cells.map((c) => (c.id === existing.id ? { ...c, content: { type: 'TEXT', text } } : c)),
  )
  return { template: next, selection: coord, resetParents: [] }
}

/** `expression` as it is stored, with `{cell ID}` for references (`checkFormulaInput`). */
export function updateFormula(template: ReportTemplate, coord: CellCoord, expression: string): GridMutationResult {
  const existing = findCellAt(template, coord.row, coord.column)
  if (!existing || formulaOf(existing) === undefined) return { template, selection: coord, resetParents: [] }
  return replaceCell(template, { ...existing, content: { type: 'FORMULA', expression } })
}

export function updateBoundCellField(
  template: ReportTemplate,
  coord: CellCoord,
  fieldId: number,
  field?: DatasetField,
): GridMutationResult {
  const existing = findCellAt(template, coord.row, coord.column)
  if (!existing || !isBoundContent(existing.content)) {
    return { template, selection: coord, resetParents: [] }
  }

  const next = cloneTemplate(template)
  next.cells = sortCellsByPosition(
    next.cells.map((c): ReportCell => {
      if (c.id !== existing.id || !isBoundContent(c.content)) return c
      switch (c.content.type) {
        case 'GROUP': {
          const nextContent: Extract<ReportCellContent, { type: 'GROUP' }> = {
            type: 'GROUP',
            sourceId: c.content.sourceId,
            fieldId,
            ...(c.content.direction ? { direction: c.content.direction } : {}),
          }
          if (isDateField(field)) {
            nextContent.timeGrain = c.content.timeGrain ?? 'DAY'
          }
          return { ...c, content: nextContent }
        }
        case 'DETAIL': {
          const sorts =
            c.content.sorts && c.content.sorts.length > 0
              ? c.content.sorts
              : [{ fieldId, direction: 'ASC' as const }]
          return {
            ...c,
            content: { type: 'DETAIL', sourceId: c.content.sourceId, fieldId, sorts },
          }
        }
        case 'VALUE':
          return { ...c, content: { type: 'VALUE', sourceId: c.content.sourceId, fieldId } }
        case 'AGGREGATE': {
          const allowed = allowedAggregationsFor(field)
          const aggregation = allowed.includes(c.content.aggregation)
            ? c.content.aggregation
            : defaultAggregationFor(field)
          return {
            ...c,
            content: {
              type: 'AGGREGATE',
              sourceId: c.content.sourceId,
              fieldId,
              aggregation,
            },
          }
        }
      }
    }),
  )
  return { template: next, selection: coord, resetParents: [] }
}

/** The source new cells get: the first one with fields to choose from. */
export function defaultSourceOf(template: ReportTemplate, fieldsLookup: DatasetFieldsLookup): ReportSource | undefined {
  return (
    template.sources.find((s) => usableReportFields(fieldsLookup(s.datasetId) ?? []).length > 0) ?? template.sources[0]
  )
}

/** A measure for aggregates where there is one, otherwise the first field. */
export function defaultFieldFor(kind: CellEditorKind, fields: readonly DatasetField[]): DatasetField | undefined {
  const usable = usableReportFields(fields)
  return (kind === 'AGGREGATE' ? usable.find((f) => f.role === 'MEASURE') : undefined) ?? usable[0]
}

/**
 * Binds the cell to another source. Two sources of the same dataset (this month and the last) have the same fields,
 * so everything else stays; otherwise it starts with `fallbackField`, and without one (fields not read) nothing
 * changes: the field it has belongs to the other dataset.
 */
export function updateBoundCellSource(
  template: ReportTemplate,
  coord: CellCoord,
  sourceId: string,
  fallbackField?: DatasetField,
): GridMutationResult {
  const existing = findCellAt(template, coord.row, coord.column)
  if (!existing || !isBoundContent(existing.content)) {
    return { template, selection: coord, resetParents: [] }
  }
  const { sourceId: formerId } = existing.content
  const datasetOf = (id: string) => template.sources.find((s) => s.id === id)?.datasetId
  const sameDataset = datasetOf(sourceId) !== undefined && datasetOf(sourceId) === datasetOf(formerId)
  if (!sameDataset && !fallbackField) {
    const name = template.sources.find((s) => s.id === sourceId)?.name ?? sourceId
    return {
      template,
      selection: coord,
      resetParents: [],
      blockedReason: `「${name}」现在没有可以选的字段，暂时不能改成这个来源`,
    }
  }
  const next = cloneTemplate(template)
  next.cells = sortCellsByPosition(
    next.cells.map((c): ReportCell => {
      if (c.id !== existing.id || !isBoundContent(c.content)) return c
      if (sameDataset || !fallbackField) return { ...c, content: { ...c.content, sourceId } }
      switch (c.content.type) {
        case 'GROUP': {
          const content: Extract<ReportCellContent, { type: 'GROUP' }> = {
            type: 'GROUP',
            sourceId,
            fieldId: fallbackField.id,
            ...(c.content.direction ? { direction: c.content.direction } : {}),
            ...(isDateField(fallbackField) ? { timeGrain: c.content.timeGrain ?? 'DAY' } : {}),
          }
          return { ...c, content }
        }
        case 'DETAIL':
          return {
            ...c,
            content: {
              type: 'DETAIL',
              sourceId,
              fieldId: fallbackField.id,
              sorts: [{ fieldId: fallbackField.id, direction: 'ASC' }],
            },
          }
        case 'VALUE':
          return { ...c, content: { type: 'VALUE', sourceId, fieldId: fallbackField.id } }
        case 'AGGREGATE':
          return {
            ...c,
            content: {
              type: 'AGGREGATE',
              sourceId,
              fieldId: fallbackField.id,
              aggregation: defaultAggregationFor(fallbackField),
            },
          }
      }
    }),
  )
  return { template: next, selection: coord, resetParents: [] }
}

export function updateGroupOptions(
  template: ReportTemplate,
  coord: CellCoord,
  patch: { timeGrain?: TimeGrain | null; direction?: SortDirection },
): GridMutationResult {
  const existing = findCellAt(template, coord.row, coord.column)
  if (!existing || existing.content.type !== 'GROUP') {
    return { template, selection: coord, resetParents: [] }
  }
  const next = cloneTemplate(template)
  next.cells = sortCellsByPosition(
    next.cells.map((c): ReportCell => {
      if (c.id !== existing.id || c.content.type !== 'GROUP') return c
      const content: Extract<ReportCellContent, { type: 'GROUP' }> = {
        type: 'GROUP',
        sourceId: c.content.sourceId,
        fieldId: c.content.fieldId,
        direction: patch.direction ?? c.content.direction ?? 'ASC',
      }
      const nextGrain = patch.timeGrain === undefined ? c.content.timeGrain : patch.timeGrain ?? undefined
      if (nextGrain) content.timeGrain = nextGrain
      return { ...c, content }
    }),
  )
  return { template: next, selection: coord, resetParents: [] }
}

export function updateAggregateOptions(
  template: ReportTemplate,
  coord: CellCoord,
  aggregation: Aggregation,
): GridMutationResult {
  const existing = findCellAt(template, coord.row, coord.column)
  if (!existing || existing.content.type !== 'AGGREGATE') {
    return { template, selection: coord, resetParents: [] }
  }
  const next = cloneTemplate(template)
  next.cells = sortCellsByPosition(
    next.cells.map((c): ReportCell => {
      if (c.id !== existing.id || c.content.type !== 'AGGREGATE') return c
      return { ...c, content: { ...c.content, aggregation } }
    }),
  )
  return { template: next, selection: coord, resetParents: [] }
}

export function updateDetailSorts(
  template: ReportTemplate,
  coord: CellCoord,
  sorts: readonly ReportDetailSort[],
): GridMutationResult {
  const existing = findCellAt(template, coord.row, coord.column)
  if (!existing || existing.content.type !== 'DETAIL') {
    return { template, selection: coord, resetParents: [] }
  }
  if (sorts.length > MAX_DETAIL_SORTS) {
    return {
      template,
      selection: coord,
      resetParents: [],
      blockedReason: `明细格最多配置 ${MAX_DETAIL_SORTS} 个排序键`,
    }
  }
  const next = cloneTemplate(template)
  next.cells = sortCellsByPosition(
    next.cells.map((c): ReportCell => {
      if (c.id !== existing.id || c.content.type !== 'DETAIL') return c
      return {
        ...c,
        content: {
          ...c.content,
          sorts: sorts.map((s) => ({ fieldId: s.fieldId, direction: s.direction })),
        },
      }
    }),
  )
  return { template: next, selection: coord, resetParents: [] }
}

export function updateCellExpand(
  template: ReportTemplate,
  coord: CellCoord,
  expand: ExpandOption,
): GridMutationResult {
  const existing = findCellAt(template, coord.row, coord.column)
  if (!existing) return { template, selection: coord, resetParents: [] }

  const next = expand === 'NONE' ? undefined : expand
  if (existing.expand === next) return { template, selection: coord, resetParents: [] }
  return replaceCell(template, withExpand(existing, next))
}

/** An up parent `AUTO` is left out, as the backend does; a left parent is written out. */
export function updateCellParent(
  template: ReportTemplate,
  coord: CellCoord,
  axis: ParentAxis,
  parent: ReportParent,
): GridMutationResult {
  const existing = findCellAt(template, coord.row, coord.column)
  if (!existing) return { template, selection: coord, resetParents: [] }

  const normalized: ReportParent =
    parent.mode === 'CELL' ? { mode: 'CELL', cellId: parent.cellId } : { mode: parent.mode }
  const cell: ReportCell = { ...existing }
  if (axis === 'left') cell.leftParent = normalized
  else if (normalized.mode === 'AUTO') delete cell.upParent
  else cell.upParent = normalized
  return replaceCell(template, cell)
}

// ---- Readable cell summaries ----

export function resolveFieldName(
  template: ReportTemplate,
  sourceId: string,
  fieldId: number,
  fieldsLookup?: DatasetFieldsLookup,
): string {
  const source = template.sources.find((s) => s.id === sourceId)
  const fields = source && fieldsLookup ? fieldsLookup(source.datasetId) : undefined
  const field = fields?.find((f) => f.id === fieldId)
  return field ? field.displayName : `字段 #${fieldId}`
}

/** Name of the source of a bound cell when there are several: the same field may come from more than one of them. */
export function sourceNameOf(template: ReportTemplate, cell: ReportCell): string | undefined {
  if (!Array.isArray(template.sources) || template.sources.length < 2 || !isBoundContent(cell.content)) return undefined
  const { sourceId } = cell.content
  return template.sources.find((s) => s.id === sourceId)?.name
}

/** `formatCellSummary` with the source where it matters. */
export function formatCellSummaryWithSource(
  template: ReportTemplate,
  cell: ReportCell,
  fieldsLookup?: DatasetFieldsLookup,
): string {
  const name = sourceNameOf(template, cell)
  return `${formatCellSummary(template, cell, fieldsLookup)}${name ? `（${name}）` : ''}`
}

/**
 * Formats a concise human-readable cell summary for the design grid, inspector and parent picker
 * using dataset field display names when loaded, falling back to `字段 #<id>` otherwise.
 */
export function formatCellSummary(
  template: ReportTemplate,
  cell: ReportCell,
  fieldsLookup?: DatasetFieldsLookup,
): string {
  const content = cell?.content as ReportCellContent | { type?: unknown } | null | undefined
  if (!content || typeof content !== 'object' || typeof content.type !== 'string') {
    return '[不支持的格子]'
  }
  switch (content.type) {
    case 'TEXT': {
      const parts = textPartsOf(content)
      if (parts.length > 0) return formatTextParts(parts, template)
      const text = (content as Partial<Extract<ReportCellContent, { type: 'TEXT' }>>).text
      return typeof text === 'string' ? text : ''
    }
    case 'GROUP': {
      const c = content as Extract<ReportCellContent, { type: 'GROUP' }>
      const fieldName = resolveFieldName(template, c.sourceId, c.fieldId, fieldsLookup)
      const grain = c.timeGrain ? `(${TIME_GRAIN_SHORT_LABELS[c.timeGrain] ?? c.timeGrain})` : ''
      const dir = c.direction === 'DESC' ? ' 降' : ''
      return `${expandArrow(cell)}分组 · ${fieldName}${grain}${dir}`
    }
    case 'DETAIL': {
      const c = content as Extract<ReportCellContent, { type: 'DETAIL' }>
      const fieldName = resolveFieldName(template, c.sourceId, c.fieldId, fieldsLookup)
      return `${expandArrow(cell)}明细 · ${fieldName}`
    }
    case 'VALUE': {
      const c = content as Extract<ReportCellContent, { type: 'VALUE' }>
      const fieldName = resolveFieldName(template, c.sourceId, c.fieldId, fieldsLookup)
      return `取值 · ${fieldName}`
    }
    case 'AGGREGATE': {
      const c = content as Extract<ReportCellContent, { type: 'AGGREGATE' }>
      const fieldName = resolveFieldName(template, c.sourceId, c.fieldId, fieldsLookup)
      const agg = AGGREGATION_SHORT_LABELS[c.aggregation] ?? c.aggregation
      return `${agg} · ${fieldName}`
    }
    case 'FORMULA':
      return describeFormula(template, cell)
    default:
      return `[不支持的类型: ${content.type}]`
  }
}
