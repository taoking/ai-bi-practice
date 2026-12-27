// Links between sources that a change of the template leaves without their `GROUP` cell (#592, openapi.yaml
// `LINK_INVALID`). They go together with it; the designer page asks first (架构 §3.7).
import type { ReportCell, ReportCellContent, ReportSource, ReportSourceLink, ReportTemplate } from '../api/types'
import { cellLabel, cloneTemplate, findCellById } from './gridModel'

export type GroupCell = ReportCell & { content: Extract<ReportCellContent, { type: 'GROUP' }> }

export interface LostLink {
  source: ReportSource
  link: ReportSourceLink
  /** Where the `GROUP` cell was. */
  targetLabel: string
}

export function isGroupCell(cell: ReportCell | undefined): cell is GroupCell {
  return cell?.content?.type === 'GROUP'
}

/** The links of a source; what a read-only template has instead of links, or among them, is left out. */
export function linksOf(source: ReportSource): ReportSourceLink[] {
  const links: unknown = source.links
  if (!Array.isArray(links)) return []
  return links.filter(
    (link: Partial<ReportSourceLink> | null): link is ReportSourceLink =>
      typeof link?.cellId === 'string' && typeof link.fieldId === 'number',
  )
}

function isValidLink(template: ReportTemplate, source: ReportSource, link: ReportSourceLink): boolean {
  const target = findCellById(template, link.cellId)
  return isGroupCell(target) && target.content.sourceId !== source.id
}

/**
 * Links that a change leaves without their `GROUP` cell: it is gone, holds something else, or belongs to the source
 * of the link now. Those of a source that is gone itself are not listed.
 */
export function lostLinks(before: ReportTemplate, after: ReportTemplate): LostLink[] {
  const sourcesBefore = new Map(before.sources.map((s) => [s.id, s]))
  return after.sources.flatMap((source) => {
    const old = sourcesBefore.get(source.id)
    return linksOf(source)
      .filter((link) => old && isValidLink(before, old, link) && !isValidLink(after, source, link))
      .map((link) => {
        const target = findCellById(before, link.cellId)!
        return { source, link, targetLabel: cellLabel(target.row, target.column) }
      })
  })
}

export function withoutLinks(template: ReportTemplate, lost: readonly LostLink[]): ReportTemplate {
  if (lost.length === 0) return template
  const gone = new Set(lost.map(({ source, link }) => `${source.id}/${link.cellId}`))
  const next = cloneTemplate(template)
  for (const source of next.sources) {
    if (!source.links) continue
    source.links = source.links.filter((l) => !gone.has(`${source.id}/${l.cellId}`))
    if (source.links.length === 0) delete source.links
  }
  return next
}

/** `「本月」和「上月」对上 A3 的关联；「本月」对上 B3 的关联`. */
export function lostLinksText(lost: readonly LostLink[]): string {
  const byTarget = new Map<string, string[]>()
  for (const { source, targetLabel } of lost) {
    const names = byTarget.get(targetLabel)
    if (names) names.push(`「${source.name}」`)
    else byTarget.set(targetLabel, [`「${source.name}」`])
  }
  return [...byTarget].map(([label, names]) => `${names.join('、')}对上 ${label} 的关联`).join('；')
}

/** All links that go with a source, or with its cells when it changes its dataset: its own, and those to its groups. */
export function linksOfSource(template: ReportTemplate, sourceId: string): LostLink[] {
  return template.sources.flatMap((source) =>
    linksOf(source).flatMap((link) => {
      const target = findCellById(template, link.cellId)
      if (!isGroupCell(target)) return []
      if (source.id !== sourceId && target.content.sourceId !== sourceId) return []
      return { source, link, targetLabel: cellLabel(target.row, target.column) }
    }),
  )
}
