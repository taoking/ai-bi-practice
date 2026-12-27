import type { ReportCell, ReportTemplate } from '../api/types'
import { cellLabel, PARENT_LABELS, type ParentResetNotice } from './gridModel'
import { analyzeTemplateParents, PARENT_AXES } from './parents'

export interface CopiedParents {
  original: ReportTemplate
  /** Original cell ID to pasted cell ID. */
  ids: ReadonlyMap<string, string>
}

function label(cell: ReportCell | null): string {
  return cell ? cellLabel(cell.row, cell.column) : '无'
}

/** For insertions and paste. Compare copies to their effective parents at copy time, even after intervening edits. */
export function changedParents(
  before: ReportTemplate,
  after: ReportTemplate,
  copies?: CopiedParents,
  resets: readonly ParentResetNotice[] = [],
): string[] {
  const previous = analyzeTemplateParents(before)
  const current = analyzeTemplateParents(after)
  const original = copies && copies.original !== before ? analyzeTemplateParents(copies.original) : previous
  const from = new Map(Array.from(copies?.ids ?? [], ([id, copy]) => [copy, id]))
  const reset = new Set(resets.map(({ cellId, axis }) => `${cellId}/${axis}`))
  const changes: string[] = []
  for (const cell of after.cells) {
    const source = from.get(cell.id)
    const old = source ? original.byCellId.get(source) : previous.byCellId.get(cell.id)
    if (!old) continue
    for (const axis of PARENT_AXES) {
      if (reset.has(`${cell.id}/${axis}`)) continue
      const parent = old[axis].parent
      const expected = source && parent ? copies?.ids.get(parent.id) ?? parent.id : parent?.id
      const actual = current.byCellId.get(cell.id)![axis].parent
      if (actual?.id !== expected) {
        const target = label(actual) === label(parent) ? `新格子 ${label(actual)}` : label(actual)
        changes.push(`${label(cell)} 的${PARENT_LABELS[axis]}从 ${label(parent)} 变成 ${target}`)
      }
    }
  }
  return changes
}

export function changedParentsText(changes: readonly string[]): string {
  const first = changes.slice(0, 8).join('；')
  return changes.length > 8 ? `${first} 等 ${changes.length} 个` : first
}
