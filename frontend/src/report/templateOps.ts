// Pure template mutation and display helpers for report sources, filters, cell bindings,
// detail sorts and leftParent editing (PRD US-96, CR-008 §3.4, openapi.yaml `ReportTemplate`).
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
  cloneTemplate,
  findCellAt,
  generateCellId,
  MAX_CELLS,
  sortCellsByPosition,
  TEXT_HAS_PARAMETERS_MESSAGE,
  validateTextCellValue,
  type CellCoord,
  type GridMutationResult,
  type ParentResetNotice,
} from './gridModel'
import { formatTextParts, textPartsOf } from './textParts'

export const MAX_SOURCES = 1
export const MAX_SOURCE_NAME_LENGTH = 64
export const MAX_SOURCE_FILTERS = MAX_FILTERS
export const MAX_DETAIL_SORTS = MAX_SORTS

export type CellEditorKind = 'EMPTY' | 'TEXT' | 'GROUP' | 'DETAIL' | 'VALUE' | 'AGGREGATE'
export type ExpandOption = 'DOWN' | 'NONE'

export type DatasetFieldsLookup = (datasetId: number) => readonly DatasetField[] | undefined

export interface SourceUsageSummary {
  count: number
  cellIds: string[]
  coords: string[]
}

export interface SourceMutationResult extends GridMutationResult {
  /** Coordinates of bound cells that were removed when deleting or switching a source's dataset. */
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
): content is Exclude<ReportCellContent, { type: 'TEXT' }> {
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

function resetDanglingParents(
  survivingCells: ReportCell[],
  removedById: ReadonlyMap<string, { label: string }>,
): { cells: ReportCell[]; resetParents: ParentResetNotice[] } {
  if (removedById.size === 0) {
    return { cells: survivingCells, resetParents: [] }
  }
  const resetParents: ParentResetNotice[] = []
  const nextCells = survivingCells.map((cell) => {
    const parentId = cell.leftParent?.mode === 'CELL' ? cell.leftParent.cellId : undefined
    if (parentId !== undefined && removedById.has(parentId)) {
      const removed = removedById.get(parentId)!
      resetParents.push({
        cellId: cell.id,
        cellLabel: cellLabel(cell.row, cell.column),
        removedParentId: parentId,
        removedParentLabel: removed.label,
      })
      return { ...cell, leftParent: { mode: 'AUTO' as const } }
    }
    return cell
  })
  return { cells: nextCells, resetParents }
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
      blockedReason: `当前版本最多添加 ${MAX_SOURCES} 个数据来源`,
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
 * Changes the dataset of an existing source. Clears the source's filters (their `fieldId`s belong
 * to the old dataset) and removes cells bound to that source (resetting dangling `CELL` parents).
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

  const removedById = new Map<string, { label: string }>()
  const removedCellCoords: string[] = []
  const surviving: ReportCell[] = []
  for (const cell of next.cells) {
    if (isBoundContent(cell.content) && cell.content.sourceId === sourceId) {
      const label = cellLabel(cell.row, cell.column)
      removedById.set(cell.id, { label })
      removedCellCoords.push(label)
    } else {
      surviving.push(cell)
    }
  }
  const { cells, resetParents } = resetDanglingParents(surviving, removedById)
  next.cells = sortCellsByPosition(cells)
  return { template: next, selection, resetParents, removedCellCoords }
}

/**
 * Removes `sourceId`, removes every cell bound to that source, and resets any surviving cell whose
 * explicit `CELL` leftParent pointed to a removed cell back to `AUTO`.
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

  const removedById = new Map<string, { label: string }>()
  const removedCellCoords: string[] = []
  const surviving: ReportCell[] = []
  for (const cell of next.cells) {
    if (isBoundContent(cell.content) && cell.content.sourceId === sourceId) {
      const label = cellLabel(cell.row, cell.column)
      removedById.set(cell.id, { label })
      removedCellCoords.push(label)
    } else {
      surviving.push(cell)
    }
  }
  const { cells, resetParents } = resetDanglingParents(surviving, removedById)
  next.cells = sortCellsByPosition(cells)
  return { template: next, selection, resetParents, removedCellCoords }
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
): { content: ReportCellContent; expand?: 'DOWN' } | { error: string } {
  if (kind === 'TEXT') {
    return { content: existing?.content.type === 'TEXT' ? existing.content : { type: 'TEXT', text: '' } }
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
        expand: 'DOWN',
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
 * - Switching to `EMPTY` removes the cell (and resets dangling `CELL` leftParents).
 * - Switching to `TEXT` creates/keeps a `TEXT` cell (allowing empty string `""` as a placeholder).
 * - Switching from an expanding cell (`GROUP`/`DETAIL`) to a non-expanding cell removes `expand`
 *   and resets any other cell referencing it as a `CELL` leftParent back to `AUTO`.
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
    const id = generateCellId(new Set(next.cells.map((c) => c.id)))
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

  const wasExpandable = existing.expand === 'DOWN'
  const nowExpandable = built.expand === 'DOWN'
  const removedAsParent = new Map<string, { label: string }>()
  if (wasExpandable && !nowExpandable) {
    removedAsParent.set(existing.id, { label: cellLabel(existing.row, existing.column) })
  }

  const updatedCells = next.cells.map((c): ReportCell => {
    if (c.id !== existing.id) return c
    return {
      id: c.id,
      row: c.row,
      column: c.column,
      ...(built.expand ? { expand: built.expand } : {}),
      ...(c.leftParent ? { leftParent: c.leftParent } : {}),
      content: built.content,
    }
  })

  const { cells, resetParents } = resetDanglingParents(updatedCells, removedAsParent)
  next.cells = sortCellsByPosition(cells)
  return { template: next, selection: coord, resetParents }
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
  const next = cloneTemplate(template)
  next.cells = sortCellsByPosition(
    next.cells.map((c): ReportCell => {
      if (c.id !== existing.id || !isBoundContent(c.content)) return c
      const nextFieldId = fallbackField ? fallbackField.id : c.content.fieldId
      switch (c.content.type) {
        case 'GROUP': {
          const content: Extract<ReportCellContent, { type: 'GROUP' }> = {
            type: 'GROUP',
            sourceId,
            fieldId: nextFieldId,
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
              fieldId: nextFieldId,
              sorts: fallbackField ? [{ fieldId: fallbackField.id, direction: 'ASC' }] : c.content.sorts,
            },
          }
        case 'VALUE':
          return { ...c, content: { type: 'VALUE', sourceId, fieldId: nextFieldId } }
        case 'AGGREGATE':
          return {
            ...c,
            content: {
              type: 'AGGREGATE',
              sourceId,
              fieldId: nextFieldId,
              aggregation: fallbackField ? defaultAggregationFor(fallbackField) : c.content.aggregation,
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

  const wasExpandable = existing.expand === 'DOWN'
  const nowExpandable = expand === 'DOWN'
  if (wasExpandable === nowExpandable) {
    return { template, selection: coord, resetParents: [] }
  }

  const next = cloneTemplate(template)
  const removedAsParent = new Map<string, { label: string }>()
  if (wasExpandable && !nowExpandable) {
    removedAsParent.set(existing.id, { label: cellLabel(existing.row, existing.column) })
  }

  const updated = next.cells.map((c): ReportCell => {
    if (c.id !== existing.id) return c
    const copy: ReportCell = {
      id: c.id,
      row: c.row,
      column: c.column,
      ...(nowExpandable ? { expand: 'DOWN' } : {}),
      ...(c.leftParent ? { leftParent: c.leftParent } : {}),
      content: c.content,
    }
    return copy
  })
  const { cells, resetParents } = resetDanglingParents(updated, removedAsParent)
  next.cells = sortCellsByPosition(cells)
  return { template: next, selection: coord, resetParents }
}

export function updateCellLeftParent(
  template: ReportTemplate,
  coord: CellCoord,
  leftParent: ReportParent,
): GridMutationResult {
  const existing = findCellAt(template, coord.row, coord.column)
  if (!existing) return { template, selection: coord, resetParents: [] }

  const normalized: ReportParent =
    leftParent.mode === 'CELL'
      ? { mode: 'CELL', cellId: leftParent.cellId }
      : { mode: leftParent.mode }

  const next = cloneTemplate(template)
  next.cells = sortCellsByPosition(
    next.cells.map((c) => (c.id === existing.id ? { ...c, leftParent: normalized } : c)),
  )
  return { template: next, selection: coord, resetParents: [] }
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
      const arrow = cell.expand === 'DOWN' ? '↓' : ''
      return `${arrow}分组 · ${fieldName}${grain}${dir}`
    }
    case 'DETAIL': {
      const c = content as Extract<ReportCellContent, { type: 'DETAIL' }>
      const fieldName = resolveFieldName(template, c.sourceId, c.fieldId, fieldsLookup)
      const arrow = cell.expand === 'DOWN' ? '↓' : ''
      return `${arrow}明细 · ${fieldName}`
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
    default:
      return `[不支持的类型: ${content.type}]`
  }
}
