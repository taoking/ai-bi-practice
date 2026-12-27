// Formulas that lose a cell they refer to (#593).
import { describe, expect, it } from 'vitest'
import type { ReportCell, ReportTemplate } from '../../api/types'
import { clearCell, deleteRow, findCellById, insertRowAbove, setTextCell } from '../gridModel'
import { lostReferences, lostReferencesOfSource, lostReferencesText } from '../lostReferences'
import { mergeCells } from '../mergeOps'
import { setCellContentKind, updateFormula } from '../templateOps'

const aggregate = (id: string, row: number, column: number, sourceId = 's1'): ReportCell => ({
  id,
  row,
  column,
  content: { type: 'AGGREGATE', sourceId, fieldId: 110, aggregation: 'SUM' },
})
const formula = (id: string, row: number, column: number, expression: string): ReportCell => ({
  id,
  row,
  column,
  content: { type: 'FORMULA', expression },
})

/** Row 1: text A1. Row 2: C2, D2 values, E2, F2 formulas. Row 3: formula A3. */
function makeTemplate(): ReportTemplate {
  return {
    templateVersion: 1,
    rowCount: 4,
    columnCount: 6,
    sources: [
      { id: 's1', name: '本月', datasetId: 1, filters: [] },
      { id: 's2', name: '上月', datasetId: 1, filters: [] },
    ],
    cells: [
      { id: 'a1', row: 1, column: 1, content: { type: 'TEXT', text: '标题' } },
      aggregate('c2', 2, 3),
      aggregate('d2', 2, 4, 's2'),
      formula('e2', 2, 5, '{c2} / {d2} - {c2}'),
      formula('f2', 2, 6, 'IF({e2} > 0, "{c2}", {a1})'),
      formula('a3', 3, 1, 'SUM({c2}, ALL)'),
    ],
  }
}

describe('lostReferences', () => {
  const template = makeTemplate()
  const lost = (after: ReportTemplate) => lostReferences(template, after).map((l) => `${l.formula.id}>${l.target.id}`)

  it('when the cell is removed: once for each formula, not for what is only in a text', () => {
    const after = clearCell(template, { row: 2, column: 3 }).template
    expect(lost(after)).toEqual(['e2>c2', 'a3>c2'])
    expect(lostReferencesText(lostReferences(template, after))).toBe('让 2 个公式（E2、A3）对 C2 的引用失效')
  })

  it('formulas that go too do not count', () => {
    expect(lost(deleteRow(template, 2).template)).toEqual(['a3>c2'])
  })

  it('when it becomes a text, which formulas cannot refer to, but not when it becomes something else', () => {
    const at = { row: 2, column: 3 }
    expect(lost(setCellContentKind(template, at, 'TEXT').template)).toEqual(['e2>c2', 'a3>c2'])
    expect(lost(setCellContentKind(template, at, 'FORMULA').template)).toEqual([])
    expect(lost(setTextCell(template, { row: 1, column: 1 }, 'x').template)).toEqual([])
    expect(lost(clearCell(template, { row: 1, column: 1 }).template)).toEqual(['f2>a1'])
  })

  it('when it is merged into another one; a merged cell that is cleared stays, as a text', () => {
    const range = { top: 2, left: 2, bottom: 2, right: 4 }
    expect(lost(mergeCells(template, range).template)).toEqual(['e2>c2', 'e2>d2', 'a3>c2'])
    const merged = mergeCells(template, { top: 2, left: 4, bottom: 3, right: 4 }).template
    const cleared = clearCell(merged, { row: 2, column: 4 }).template
    expect(findCellById(cleared, 'd2')).toBeDefined()
    expect(lostReferences(merged, cleared).map((l) => l.target.id)).toEqual(['d2'])
  })

  it('not when cells only move, nor when the formula itself changes', () => {
    expect(lost(insertRowAbove(template, 1).template)).toEqual([])
    expect(lost(updateFormula(template, { row: 2, column: 5 }, '{gone} + 1').template)).toEqual([])
  })

  it('when a source goes with its cells', () => {
    expect(lostReferencesOfSource(template, 's2').map((l) => `${l.formula.id}>${l.target.id}`)).toEqual(['e2>d2'])
  })

  it('does not list too many', () => {
    const many = makeTemplate()
    many.rowCount = 30
    for (let row = 5; row < 20; row++) many.cells.push(formula(`x${row}`, row, 1, '{c2}'))
    const after = clearCell(many, { row: 2, column: 3 }).template
    expect(lostReferencesText(lostReferences(many, after))).toBe(
      '让 17 个公式（E2、A3、A5、A6、A7、A8、A9、A10 等）对 C2 的引用失效',
    )
  })
})
