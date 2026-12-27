// Links whose `GROUP` cell got another field (#592). They stay as they are, for the user may be about to choose the
// matching field, but they may not mean what they did: the designer page asks to check them (架构 §3.7).
import type { ReportTemplate } from '../api/types'
import { cellLabel, findCellById } from './gridModel'
import { isGroupCell, linksOf } from './lostLinks'
import { resolveFieldName, type DatasetFieldsLookup } from './templateOps'

export interface LinkToReview {
  sourceId: string
  cellId: string
  fieldId: number
  /** What the cell grouped by when the link was last known to fit. */
  groupedBy: string
}

/** Dataset and field: the same field of another source of the same dataset means the same. */
function groupedBy(template: ReportTemplate, cellId: string): string | null {
  const cell = findCellById(template, cellId)
  if (!isGroupCell(cell)) return null
  const { sourceId, fieldId } = cell.content
  return `${template.sources.find((s) => s.id === sourceId)?.datasetId}/${fieldId}`
}

/**
 * Links to check after a change: `pending` ones and those whose group changed just now. A link that was changed itself,
 * that is gone, or whose group is back to its former field needs no check any more.
 */
export function linksToReview(
  pending: readonly LinkToReview[],
  before: ReportTemplate,
  after: ReportTemplate,
): LinkToReview[] {
  const known = new Map(pending.map((l) => [`${l.sourceId}/${l.cellId}`, l]))
  for (const source of before.sources) {
    for (const link of linksOf(source)) {
      const key = `${source.id}/${link.cellId}`
      const group = groupedBy(before, link.cellId)
      if (group !== null && !known.has(key)) known.set(key, { sourceId: source.id, ...link, groupedBy: group })
    }
  }
  return [...known.values()].filter((l) => {
    const source = after.sources.find((s) => s.id === l.sourceId)
    const group = groupedBy(after, l.cellId)
    return (
      source !== undefined &&
      linksOf(source).some((link) => link.cellId === l.cellId && link.fieldId === l.fieldId) &&
      group !== null &&
      group !== l.groupedBy
    )
  })
}

/** For the place where the field of the link is chosen: `A2 换了字段，请确认用「城市」对上是否还合适。` */
export function linkReviewNote(
  template: ReportTemplate,
  links: readonly LinkToReview[],
  sourceId: string,
  cellId: string,
  fieldsLookup: DatasetFieldsLookup,
): string | null {
  const link = links.find((l) => l.sourceId === sourceId && l.cellId === cellId)
  const cell = findCellById(template, cellId)
  if (!link || !cell) return null
  const field = resolveFieldName(template, sourceId, link.fieldId, fieldsLookup)
  return `${cellLabel(cell.row, cell.column)} 换了字段，请确认用「${field}」对上是否还合适。`
}

/** One line for each group: `A2 现在按「编码」分组，请确认「上月」用「城市」对上是否还合适。` */
export function linkReviewLines(
  template: ReportTemplate,
  links: readonly LinkToReview[],
  fieldsLookup: DatasetFieldsLookup,
): string[] {
  const byCell = new Map<string, string[]>()
  for (const { sourceId, cellId, fieldId } of links) {
    const name = template.sources.find((s) => s.id === sourceId)?.name ?? sourceId
    const text = `「${name}」用「${resolveFieldName(template, sourceId, fieldId, fieldsLookup)}」`
    byCell.set(cellId, [...(byCell.get(cellId) ?? []), text])
  }
  return [...byCell].flatMap(([cellId, texts]) => {
    const cell = findCellById(template, cellId)
    if (!isGroupCell(cell)) return []
    const field = resolveFieldName(template, cell.content.sourceId, cell.content.fieldId, fieldsLookup)
    return [`${cellLabel(cell.row, cell.column)} 现在按「${field}」分组，请确认${texts.join('、')}对上是否还合适。`]
  })
}
