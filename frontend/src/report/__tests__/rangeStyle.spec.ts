import { describe, expect, it } from 'vitest'
import type { ReportTemplate } from '../../api/types'
import { deleteColumn, deleteRow, insertColumnLeft, insertRowAbove, toTextCell } from '../gridModel'
import { mergeCells, selectedRange, splitCells } from '../mergeOps'
import { DEFAULT_APPEARANCE, selectionStyle, updateRangeStyle } from '../rangeStyle'

const a1 = { row: 1, column: 1 }
const template: ReportTemplate = {
  templateVersion: 1, rowCount: 3, columnCount: 3, sources: [],
  cells: [{
    ...a1, id: 'c-1', content: { type: 'FORMULA', expression: '{c-2}' },
    style: { align: 'CENTER', bold: true, numberFormat: { type: 'INTEGER' } },
  }],
}
const range = selectedRange(template, a1, { row: 3, column: 3 })
const line = { style: 'MEDIUM', color: '#abcdef' } as const

describe('range appearance', () => {
  it('shows mixed fields, patches only the chosen ones, and leaves number formats and alignment on reset', () => {
    expect(selectionStyle(template, range)).toMatchObject({ bold: null, color: undefined })
    const next = updateRangeStyle(template, a1, range, { color: '#abc123', italic: true }).template
    expect(next.cells).toHaveLength(9)
    expect(new Set(next.cells.map((c) => c.id)).size).toBe(9)
    expect(next.cells[1]).toMatchObject({ id: 'c-3', content: { type: 'TEXT', text: '' } })
    expect(selectionStyle(next, range)).toMatchObject({ bold: null, color: '#ABC123', italic: true })
    const restored = updateRangeStyle(next, a1, range, DEFAULT_APPEARANCE).template
    expect(restored.cells[0].style).toEqual({ align: 'CENTER', numberFormat: { type: 'INTEGER' } })
    expect(restored.cells[1].style).toBeUndefined()
    expect(toTextCell(next.cells[0], { type: 'TEXT', text: 'x' }).style).toEqual({
      align: 'CENTER', bold: true, color: '#ABC123', italic: true,
    })
    expect(template.cells).toHaveLength(1)
  })

  it('sets the perimeter of a selection with a merged cell, retaining an existing inside edge', () => {
    const merged = mergeCells(template, { ...range, right: 2, bottom: 1 }).template
    const inside = updateRangeStyle(merged, a1, selectedRange(merged, a1), {
      border: { target: 'bottom', line: { style: 'THIN' } },
    }).template
    const next = updateRangeStyle(inside, a1, range, { border: { target: 'outside', line } }).template
    expect(next.cells).toHaveLength(7)
    const edge = { style: 'MEDIUM', color: '#ABCDEF' }
    expect(next.cells[0].style?.borders).toEqual({ left: edge, top: edge, bottom: { style: 'THIN' } })
    expect(next.cells[1].style?.borders).toEqual({ right: edge, top: edge })
    expect(next.cells.at(-1)?.style?.borders).toEqual({ right: edge, bottom: edge })
    expect(selectionStyle(next, range).sides.every(({ value }) => value === null)).toBe(true)
  })

  it('keeps the style on its anchor through merge, insert, delete and split', () => {
    const next = updateRangeStyle(template, a1, selectedRange(template, a1), {
      fontSize: 72, backgroundColor: '#ABCDEF', border: { target: 'all', line },
    }).template
    const merged = mergeCells(next, range).template
    const moved = insertRowAbove(insertColumnLeft(merged, 1).template, 1).template
    expect(moved.cells[0]).toMatchObject({ row: 2, column: 2, rowSpan: 3, columnSpan: 3, style: next.cells[0].style })
    const restored = deleteRow(deleteColumn(moved, 1).template, 1).template
    expect(splitCells(restored, range).template.cells).toEqual(next.cells)
  })

  it('does not materialize blanks on reset, or partially apply a range exceeding the limit', () => {
    expect(updateRangeStyle(template, a1, range, { color: null }).template).toEqual(template)
    const large = { ...template, rowCount: 50, columnCount: 50 }
    const result = updateRangeStyle(large, a1, { ...range, right: 50, bottom: 50 }, { bold: true })
    expect(result.template).toBe(large)
    expect(result.blockedReason).toContain('2000')
  })
})
