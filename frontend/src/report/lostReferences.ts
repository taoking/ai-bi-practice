// Formulas that a change of the template leaves without a cell they refer to (#593, openapi.yaml
// `ReportFormulaContent`). They are not changed: the user has to say what to use instead, so the designer page only
// asks before (架构 §3.7).
import type { ReportCell, ReportTemplate } from '../api/types'
import { formulaReferences } from './formula/parser'
import { cellLabel, findCellById, formulaOf } from './gridModel'
import { removeSource } from './templateOps'

export interface LostReference {
  /** Of the formula, before the change. */
  formula: ReportCell
  /** The cell it refers to, before the change. */
  target: ReportCell
}

/** Gone, a text (which a formula cannot refer to), or anything else. */
function usability(cell: ReportCell | undefined): number {
  if (!cell) return 0
  return cell.content?.type === 'TEXT' ? 1 : 2
}

/** Of the formulas that are still there. */
export function lostReferences(before: ReportTemplate, after: ReportTemplate): LostReference[] {
  const cellsAfter = new Map(after.cells.map((cell) => [cell.id, cell]))
  const worse = new Set(
    before.cells.filter((cell) => usability(cellsAfter.get(cell.id)) < usability(cell)).map((cell) => cell.id),
  )
  if (worse.size === 0) return []
  return after.cells.flatMap((cell) => {
    const formula = findCellById(before, cell.id)
    if (!formula) return []
    const lost = new Set(formulaReferences(formulaOf(cell) ?? '').map((r) => r.cellId).filter((id) => worse.has(id)))
    return [...lost].map((id) => ({ formula, target: findCellById(before, id)! }))
  })
}

/** `让 2 个公式（E3、F3）对 C3 的引用失效`. */
export function lostReferencesText(lost: readonly LostReference[]): string {
  const formulas = labels(lost.map((l) => l.formula))
  return `让 ${formulas.length} 个公式（${listed(formulas)}）对 ${listed(labels(lost.map((l) => l.target)))} 的引用失效`
}

function labels(cells: readonly ReportCell[]): string[] {
  const inOrder = [...cells].sort((a, b) => a.row - b.row || a.column - b.column)
  return [...new Set(inOrder.map((c) => cellLabel(c.row, c.column)))]
}

function listed(names: readonly string[]): string {
  return names.length > 8 ? `${names.slice(0, 8).join('、')} 等` : names.join('、')
}

/** When the source goes, or its cells because it gets another dataset. */
export function lostReferencesOfSource(template: ReportTemplate, sourceId: string): LostReference[] {
  return lostReferences(template, removeSource(template, sourceId, { row: 1, column: 1 }).template)
}
