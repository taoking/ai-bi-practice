// Links between sources: which field of a source matches the `GROUP` cell of another one (架构 §3.7, #592,
// openapi.yaml `ReportSourceLink`). Which links are needed is worked out from the parents only to ask for them in
// place; whether a template is right is up to the backend (`LINK_MISSING`, `LINK_TYPE_MISMATCH`).
import type {
  DatasetField,
  ReportCell,
  ReportSource,
  ReportSourceLink,
  ReportTemplate,
} from '../api/types'
import { DATA_TYPE_LABELS } from '../utils/format'
import { cellLabel, cloneTemplate, findCellById, sortCellsByPosition, type CellCoord, type GridMutationResult } from './gridModel'
import { isGroupCell, linksOf, type GroupCell } from './lostLinks'
import type { TemplateParentAnalysis } from './parents'
import { MAX_SOURCE_LINKS } from './sourceLimits'
import { isBoundContent, isDateField, selectableFieldsFor, type DatasetFieldsLookup } from './templateOps'

export interface NeededLink {
  sourceId: string
  /** The `GROUP` cell of another source. */
  target: GroupCell
  /** Cells of the source that repeat with `target`, by position. */
  usedBy: ReportCell[]
}

export function linkTo(source: ReportSource, cellId: string): ReportSourceLink | undefined {
  return linksOf(source).find((l) => l.cellId === cellId)
}

/** The `GROUP` cells of other sources a cell repeats with: left parents, then up parents, from outside in. */
export function foreignGroupsOf(cell: ReportCell, analysis: TemplateParentAnalysis): GroupCell[] {
  if (!isBoundContent(cell.content)) return []
  const { sourceId } = cell.content
  const parents = analysis.byCellId.get(cell.id)
  if (!parents) return []
  return [...parents.left.anchors, ...parents.up.anchors].filter(
    (anchor): anchor is GroupCell => isGroupCell(anchor) && anchor.content.sourceId !== sourceId,
  )
}

/** Every (source, `GROUP` cell) that some cell needs a link for, whether there is one or not. */
export function neededLinks(template: ReportTemplate, analysis: TemplateParentAnalysis): NeededLink[] {
  const needed = new Map<string, NeededLink>()
  for (const cell of sortCellsByPosition(template.cells)) {
    if (!isBoundContent(cell.content)) continue
    const { sourceId } = cell.content
    for (const target of foreignGroupsOf(cell, analysis)) {
      const key = `${sourceId}/${target.id}`
      const entry = needed.get(key)
      if (entry) entry.usedBy.push(cell)
      else needed.set(key, { sourceId, target, usedBy: [cell] })
    }
  }
  return [...needed.values()]
}

/** Sets the field that matches the `GROUP` cell `cellId`; `null` removes the link. */
export function setSourceLink(
  template: ReportTemplate,
  sourceId: string,
  cellId: string,
  fieldId: number | null,
  selection: CellCoord,
): GridMutationResult {
  const unchanged: GridMutationResult = { template, selection, resetParents: [] }
  const index = template.sources.findIndex((s) => s.id === sourceId)
  if (index === -1) return unchanged
  const links = template.sources[index].links ?? []
  const others = links.filter((l) => l.cellId !== cellId)
  if (fieldId !== null && others.length >= MAX_SOURCE_LINKS) {
    return { ...unchanged, blockedReason: `每个数据来源最多关联 ${MAX_SOURCE_LINKS} 个分组格` }
  }
  const next = cloneTemplate(template)
  const source = next.sources[index]
  if (fieldId === null) {
    if (others.length === links.length) return unchanged
    source.links = others
  } else if (others.length === links.length) {
    source.links = [...links, { fieldId, cellId }]
  } else {
    source.links = links.map((l) => (l.cellId === cellId ? { fieldId, cellId } : l))
  }
  if (source.links.length === 0) delete source.links
  return { ...unchanged, template: next }
}

// ---- Choosing the field ----

function sameName(a: DatasetField, b: DatasetField): boolean {
  return a.columnName === b.columnName || a.displayName === b.displayName
}

/**
 * Fields offered for matching a `GROUP` cell with the field `target`: those of the same type, ones with the same
 * name first (nothing is chosen for the user), and the current one whatever it is.
 */
export function linkFieldOptions(
  fields: readonly DatasetField[],
  target: DatasetField,
  currentFieldId?: number,
): DatasetField[] {
  const options = selectableFieldsFor(fields, currentFieldId).filter(
    (f) => f.dataType === target.dataType || f.id === currentFieldId,
  )
  return [...options.filter((f) => sameName(f, target)), ...options.filter((f) => !sameName(f, target))]
}

/** Why the fields cannot match, in words for the place where the field is chosen. */
export function linkTypeMessage(field: DatasetField, target: DatasetField, targetLabel: string): string | null {
  if (field.dataType === target.dataType) return null
  const dates = isDateField(field) && isDateField(target) ? '日期和日期时间也算不同类型，' : ''
  return `「${field.displayName}」是${DATA_TYPE_LABELS[field.dataType]}，${targetLabel} 的「${target.displayName}」是${DATA_TYPE_LABELS[target.dataType]}，类型不同，对不上。${dates}请换一个${DATA_TYPE_LABELS[target.dataType]}字段。`
}

/**
 * What is wrong with how `source` matches the `GROUP` cell `cellId`, in words for the place where the field is chosen.
 * `usedBy`: cells of the source that repeat with the group. Fields that are not loaded are not judged.
 */
export function linkProblem(
  template: ReportTemplate,
  source: ReportSource,
  cellId: string,
  usedBy: readonly ReportCell[],
  fieldsLookup: DatasetFieldsLookup,
): string | null {
  const target = findCellById(template, cellId)
  if (!isGroupCell(target)) return '要对上的分组格已经不在了，请清空这一项。'
  const targetLabel = cellLabel(target.row, target.column)
  const link = linkTo(source, cellId)
  if (!link) {
    if (usedBy.length === 0) return null
    const names = usedBy.slice(0, 5).map((c) => cellLabel(c.row, c.column)).join('、')
    const cells = usedBy.length > 5 ? `${names} 等 ${usedBy.length} 个格子` : names
    return `${cells} 会跟着 ${targetLabel} 重复，还没有选用哪个字段对上，选好才能预览和保存。`
  }
  const fields = fieldsLookup(source.datasetId)
  const targetSource = template.sources.find((s) => s.id === target.content.sourceId)
  const targetField =
    targetSource && fieldsLookup(targetSource.datasetId)?.find((f) => f.id === target.content.fieldId)
  if (!fields || !targetField) return null
  const field = fields.find((f) => f.id === link.fieldId)
  if (!field) return '原来选的字段已经不在数据集里了，请重新选择。'
  return linkTypeMessage(field, targetField, targetLabel)
}
