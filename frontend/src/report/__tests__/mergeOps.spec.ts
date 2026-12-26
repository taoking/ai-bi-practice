import { describe, expect, it } from 'vitest'
import type { ReportCell, ReportTemplate } from '../../api/types'
import { designGridRows } from '../designGrid'
import {
  clearCell,
  deleteColumn,
  deleteRow,
  findCellById,
  formatParentResetMessage,
  insertColumnLeft,
  insertColumnRight,
  insertRowAbove,
  insertRowBelow,
  MAX_CELLS,
  setTextCell,
} from '../gridModel'
import { anchorCoord, canClear, canMerge, canSplit, cellsClearedByMerge, clearRange, filledCells, mergeCells, rangeLabel, selectedRange, splitCells } from '../mergeOps'

const text = (id: string, row: number, column: number, patch: Partial<ReportCell> = {}): ReportCell => ({
  id,
  row,
  column,
  content: { type: 'TEXT', text: id },
  ...patch,
})

function template(cells: ReportCell[], patch: Partial<ReportTemplate> = {}): ReportTemplate {
  return { templateVersion: 1, rowCount: 6, columnCount: 6, sources: [], cells, ...patch }
}

const bound = { sourceId: 's1', fieldId: 1 }
const down = (id: string, row: number, column: number): ReportCell => ({
  id, row, column, expand: 'DOWN', content: { type: 'GROUP', ...bound },
})
const right = (id: string, row: number, column: number): ReportCell => ({
  id, row, column, expand: 'RIGHT', content: { type: 'GROUP', ...bound },
})

describe('selected range', () => {
  const tpl = template([text('a', 1, 1, { columnSpan: 3 }), text('b', 2, 3, { rowSpan: 2 })])

  it('grows until no merged cell is partly in it', () => {
    expect(selectedRange(tpl, { row: 5, column: 5 }, { row: 4, column: 6 })).toEqual({ top: 4, left: 5, bottom: 5, right: 6 })
    // C2:C3 is touched at row 3; with row 1 in, A1:C1 comes along with columns A and B.
    expect(selectedRange(tpl, { row: 3, column: 4 }, { row: 3, column: 3 })).toEqual({ top: 2, left: 3, bottom: 3, right: 4 })
    expect(selectedRange(tpl, { row: 1, column: 3 }, { row: 2, column: 3 })).toEqual({ top: 1, left: 1, bottom: 3, right: 3 })
    expect(rangeLabel({ top: 1, left: 1, bottom: 3, right: 3 })).toBe('A1:C3')
    expect(rangeLabel({ top: 2, left: 2, bottom: 2, right: 2 })).toBe('B2')
  })

  it('grows again when it reaches another merged cell by growing', () => {
    // A3:C3 touches B2:C3 only; with row 2 in, A1:A2 comes along.
    const chain = template([text('a', 1, 1, { rowSpan: 2 }), text('b', 2, 2, { rowSpan: 2, columnSpan: 2 })])
    expect(selectedRange(chain, { row: 3, column: 1 }, { row: 3, column: 3 })).toEqual({ top: 1, left: 1, bottom: 3, right: 3 })
  })

  it('a covered position belongs to the merged cell', () => {
    expect(anchorCoord(tpl, { row: 1, column: 2 })).toEqual({ row: 1, column: 1 })
    expect(anchorCoord(tpl, { row: 3, column: 3 })).toEqual({ row: 2, column: 3 })
    expect(anchorCoord(tpl, { row: 3, column: 2 })).toEqual({ row: 3, column: 2 })
  })
})

describe('mergeCells and splitCells', () => {
  it('keeps the top left cell, removes the others and resets both kinds of parents that pointed to them', () => {
    const tpl = template([
      { ...text('a', 2, 1), style: { align: 'CENTER' } },
      down('city', 2, 2),
      right('quarter', 3, 1),
      text('blank', 3, 2, { content: { type: 'TEXT', text: '' } }),
      text('x', 5, 5, { leftParent: { mode: 'CELL', cellId: 'city' }, upParent: { mode: 'CELL', cellId: 'quarter' } }),
    ])
    const range = { top: 2, left: 1, bottom: 3, right: 2 }
    // An empty text is no loss, so it is not asked about.
    expect(cellsClearedByMerge(tpl, range).map((c) => c.id)).toEqual(['city', 'quarter'])
    const res = mergeCells(tpl, range)
    expect(res.selection).toEqual({ row: 2, column: 1 })
    expect(res.template.cells).toEqual([
      { ...tpl.cells[0], rowSpan: 2, columnSpan: 2 },
      text('x', 5, 5, { leftParent: { mode: 'AUTO' } }),
    ])
    expect(formatParentResetMessage(res.resetParents)).toBe(
      '父格 B2 已移除，格子 E5 的左父格已自动改回默认（自动）；父格 A3 已移除，格子 E5 的上父格已自动改回默认（自动）。',
    )
    expect(canMerge(res.template, range)).toBe(false)
    expect(canSplit(res.template, { top: 3, left: 2, bottom: 3, right: 2 })).toBe(true)

    const split = splitCells(res.template, range).template
    expect(split.cells).toEqual([tpl.cells[0], text('x', 5, 5, { leftParent: { mode: 'AUTO' } })])
    expect(canSplit(split, range)).toBe(false)
  })

  it('a text with parameters is a loss, though its `text` is empty', () => {
    const parts = [{ type: 'PARAMETER' as const, parameterId: 'p1' }]
    const tpl = template([text('a', 1, 1), text('b', 1, 2, { content: { type: 'TEXT', text: '', parts } })])
    const range = { top: 1, left: 1, bottom: 1, right: 2 }
    expect(cellsClearedByMerge(tpl, range).map((c) => c.id)).toEqual(['b'])
    expect(filledCells(tpl, range).map((c) => c.id)).toEqual(['a', 'b'])
  })

  it('merges over merged cells and only empty positions', () => {
    const tpl = template([text('a', 1, 1, { columnSpan: 2 })])
    expect(mergeCells(tpl, { top: 1, left: 1, bottom: 2, right: 2 }).template.cells).toEqual([
      text('a', 1, 1, { rowSpan: 2, columnSpan: 2 }),
    ])
    const empty = mergeCells(tpl, { top: 3, left: 1, bottom: 3, right: 4 })
    expect(empty.template.cells[1]).toEqual({ id: 'c-1', row: 3, column: 1, columnSpan: 4, content: { type: 'TEXT', text: '' } })
    expect(canMerge(tpl, { top: 3, left: 1, bottom: 3, right: 1 })).toBe(false)
  })

  it('does not go over the cell limit', () => {
    const cells = Array.from({ length: MAX_CELLS }, (_, i) => text(`c${i}`, Math.floor(i / 50) + 1, (i % 50) + 1))
    const full = template(cells, { rowCount: 50, columnCount: 50 })
    expect(mergeCells(full, { top: 45, left: 1, bottom: 45, right: 2 }).blockedReason).toContain(String(MAX_CELLS))
    expect(mergeCells(full, { top: 40, left: 1, bottom: 41, right: 1 }).blockedReason).toBeUndefined()
  })
})

describe('rows, columns and clearing with merged cells (#567)', () => {
  const merged = text('m', 2, 2, { rowSpan: 2, columnSpan: 2 })
  const child = text('x', 6, 6, { leftParent: { mode: 'CELL', cellId: 'm' }, upParent: { mode: 'CELL', cellId: 'm' } })
  const tpl = template([merged, child], {
    columnWidths: [{ column: 2, width: 100 }, { column: 3, width: 200 }, { column: 5, width: 300 }],
  })
  const m = (t: ReportTemplate) => {
    const { row, column, rowSpan, columnSpan } = findCellById(t, 'm')!
    return [row, column, rowSpan, columnSpan]
  }

  it('an inserted line inside makes it larger, one outside only moves it', () => {
    expect(m(insertRowAbove(tpl, 2).template)).toEqual([3, 2, 2, 2])
    expect(m(insertRowAbove(tpl, 3).template)).toEqual([2, 2, 3, 2])
    expect(m(insertRowBelow(tpl, 2).template)).toEqual([2, 2, 3, 2])
    expect(m(insertRowBelow(tpl, 3).template)).toEqual([2, 2, 2, 2])
    expect(m(insertColumnLeft(tpl, 3).template)).toEqual([2, 2, 2, 3])
    expect(m(insertColumnRight(tpl, 3).template)).toEqual([2, 2, 2, 2])
  })

  it('a deleted line inside makes it smaller, also the first one; its children keep it as their parent', () => {
    const once = deleteRow(tpl, 2)
    expect(m(once.template)).toEqual([2, 2, undefined, 2])
    expect('rowSpan' in findCellById(once.template, 'm')!).toBe(false)
    expect(once.resetParents).toEqual([])
    expect(m(deleteColumn(tpl, 3).template)).toEqual([2, 2, 2, undefined])
    expect(m(deleteRow(tpl, 1).template)).toEqual([1, 2, 2, 2])

    const gone = deleteRow(once.template, 2)
    expect(findCellById(gone.template, 'm')).toBeUndefined()
    expect(gone.resetParents.map((r) => r.axis)).toEqual(['left', 'up'])
    const left = findCellById(gone.template, 'x')!
    expect(left.leftParent).toEqual({ mode: 'AUTO' })
    expect(left).not.toHaveProperty('upParent')
  })

  it('widths move with their columns', () => {
    const widths = (t: ReportTemplate) => t.columnWidths?.map((w) => `${w.column}:${w.width}`)
    expect(widths(insertColumnLeft(tpl, 3).template)).toEqual(['2:100', '4:200', '6:300'])
    expect(widths(insertColumnRight(tpl, 3).template)).toEqual(['2:100', '3:200', '6:300'])
    expect(widths(deleteColumn(tpl, 3).template)).toEqual(['2:100', '4:300'])
    const single = { ...tpl, columnWidths: [{ column: 3, width: 200 }] }
    expect(deleteColumn(single, 3).template).not.toHaveProperty('columnWidths')
    expect(insertColumnLeft({ ...tpl, columnWidths: undefined }, 1).template).not.toHaveProperty('columnWidths')
  })

  it('emptying it to type something else keeps the merge', () => {
    const cleared = setTextCell(tpl, { row: 2, column: 2 }, '').template
    expect(findCellById(cleared, 'm')).toEqual({ ...merged, content: { type: 'TEXT', text: '' } })
    const group = template([{ ...down('g', 1, 1), columnSpan: 2, style: { align: 'RIGHT', numberFormat: { type: 'INTEGER' } } }, text('x', 2, 1, { leftParent: { mode: 'CELL', cellId: 'g' } })])
    const res = clearCell(group, { row: 1, column: 1 })
    expect(findCellById(res.template, 'g')).toEqual({
      id: 'g', row: 1, column: 1, columnSpan: 2, style: { align: 'RIGHT' }, content: { type: 'TEXT', text: '' },
    })
    expect(formatParentResetMessage(res.resetParents)).toBe('格子 A2 不能再用 A1 作左父格，已自动改回默认（自动）。')
  })
})

describe('clearRange', () => {
  it('clears all cells in it, keeps merges and resets the parents that pointed to them', () => {
    const tpl = template([
      text('a', 1, 1),
      { ...down('city', 2, 1), columnSpan: 2, style: { align: 'CENTER', numberFormat: { type: 'INTEGER' } } },
      right('quarter', 3, 1),
      // In the range as well, merged, and following a cell that goes.
      text('m', 4, 1, { columnSpan: 2, upParent: { mode: 'CELL', cellId: 'quarter' } }),
      text('x', 5, 5, { leftParent: { mode: 'CELL', cellId: 'city' }, upParent: { mode: 'CELL', cellId: 'quarter' } }),
    ])
    const range = { top: 2, left: 1, bottom: 4, right: 2 }
    const empty = { type: 'TEXT', text: '' }
    const res = clearRange(tpl, range)
    expect(res.template.cells).toEqual([
      text('a', 1, 1),
      { id: 'city', row: 2, column: 1, columnSpan: 2, style: { align: 'CENTER' }, content: empty },
      { id: 'm', row: 4, column: 1, columnSpan: 2, content: empty },
      text('x', 5, 5, { leftParent: { mode: 'AUTO' } }),
    ])
    expect(res.resetParents.map((r) => [r.cellLabel, r.axis, r.removedParentLabel, r.parentKept])).toEqual([
      ['A4', 'up', 'A3', undefined],
      ['E5', 'left', 'A2', true],
      ['E5', 'up', 'A3', undefined],
    ])
    expect(filledCells(res.template, range)).toEqual([])
    expect(canClear(tpl, { top: 6, left: 1, bottom: 6, right: 6 })).toBe(false)
  })
})

describe('designGridRows', () => {
  const shape = (t: ReportTemplate) => designGridRows(t).map((r) => r.slots.map((s) => `${s.column}:${s.rowSpan}x${s.columnSpan}`).join(' '))

  it('has no slot for covered positions', () => {
    expect(shape(template([text('m', 1, 2, { rowSpan: 2, columnSpan: 2 })], { rowCount: 2, columnCount: 4 }))).toEqual([
      '1:1x1 2:2x2 4:1x1',
      '1:1x1 4:1x1',
    ])
  })

  it('hides no cell of a malformed template', () => {
    const odd = template(
      [text('m', 1, 1, { columnSpan: 9 }), text('n', 2, 1, { columnSpan: 2 }), text('o', 2, 2), text('out', 9, 9)],
      { rowCount: 2, columnCount: 2 },
    )
    expect(shape(odd)).toEqual(['1:1x2', '1:1x1 2:1x1'])
    expect(designGridRows(odd)[1].slots.map((s) => s.cell?.id)).toEqual(['n', 'o'])
  })
})
