// Unit tests for the report designer grid model (架构 §3.7, #536):
// coordinate labeling, ID generation, text cell editing/clearing, row/column insertion & deletion,
// contract bounds, stable ID-based leftParent references across row/column shifts, and automatic
// fallback to AUTO with clear notice when a referenced parent cell is removed.
import { describe, expect, it } from 'vitest'
import type { ReportTemplate } from '../../api/types'
import {
  cellLabel,
  clearCell,
  columnLabel,
  createEmptyTemplate,
  deleteColumn,
  deleteRow,
  explicitLeftParentLabel,
  findCellAt,
  findCellById,
  formatParentResetMessage,
  generateCellId,
  insertColumnLeft,
  insertColumnRight,
  insertRowAbove,
  insertRowBelow,
  MAX_CELLS,
  MAX_COLUMNS,
  MAX_ROWS,
  MAX_TEXT_LENGTH,
  REPORT_ITEM_ID_PATTERN,
  setTextCell,
  snapshotReportDraft,
} from '../gridModel'
import { mergeCells } from '../mergeOps'
import { setCellContentKind } from '../templateOps'

/** T1-like template with explicit CELL leftParent references (`D4`, `E4` -> `A3`; `C3` -> `B3`). */
function makeT1LikeTemplate(): ReportTemplate {
  return {
    templateVersion: 1,
    rowCount: 5,
    columnCount: 5,
    sources: [{ id: 's1', name: '订单', datasetId: 1, filters: [] }],
    cells: [
      { id: 'c-a1', row: 1, column: 1, content: { type: 'TEXT', text: '华东区订单' } },
      { id: 'c-a2', row: 2, column: 1, content: { type: 'TEXT', text: '城市' } },
      { id: 'c-a3', row: 3, column: 1, expand: 'DOWN', content: { type: 'GROUP', sourceId: 's1', fieldId: 105, direction: 'ASC' } },
      {
        id: 'c-b3',
        row: 3,
        column: 2,
        expand: 'DOWN',
        leftParent: { mode: 'CELL', cellId: 'c-a3' },
        content: { type: 'DETAIL', sourceId: 's1', fieldId: 101, sorts: [{ fieldId: 101, direction: 'ASC' }] },
      },
      {
        id: 'c-c3',
        row: 3,
        column: 3,
        leftParent: { mode: 'CELL', cellId: 'c-b3' },
        content: { type: 'VALUE', sourceId: 's1', fieldId: 102 },
      },
      { id: 'c-b4', row: 4, column: 2, content: { type: 'TEXT', text: '小计' } },
      {
        id: 'c-d4',
        row: 4,
        column: 4,
        leftParent: { mode: 'CELL', cellId: 'c-a3' },
        content: { type: 'AGGREGATE', sourceId: 's1', fieldId: 107, aggregation: 'COUNT_DISTINCT' },
      },
      {
        id: 'c-e4',
        row: 4,
        column: 5,
        leftParent: { mode: 'CELL', cellId: 'c-a3' },
        content: { type: 'AGGREGATE', sourceId: 's1', fieldId: 110, aggregation: 'SUM' },
      },
      { id: 'c-a5', row: 5, column: 1, content: { type: 'TEXT', text: '总计' } },
    ],
  }
}

describe('coordinate labels and IDs', () => {
  it.each([
    [1, 'A'],
    [2, 'B'],
    [26, 'Z'],
    [27, 'AA'],
    [28, 'AB'],
    [50, 'AX'],
  ])('columnLabel(%i) === %s', (col, label) => {
    expect(columnLabel(col)).toBe(label)
  })

  it('cellLabel computes spreadsheet notation from 1-based row and column', () => {
    expect(cellLabel(4, 3)).toBe('C4')
    expect(cellLabel(12, 27)).toBe('AA12')
  })

  it('generateCellId produces unique ReportItemId values matching contract pattern', () => {
    const template = createEmptyTemplate(4, 4)
    template.cells = ['c-1', 'c-2'].map((id, i) => ({ id, row: 1, column: i + 1, content: { type: 'TEXT', text: '' } }))
    const id = generateCellId(template)
    expect(id).toBe('c-3')
    expect(REPORT_ITEM_ID_PATTERN.test(id)).toBe(true)
  })

  it('a new cell does not get the ID of a removed one that a formula still refers to (#593)', () => {
    const template = createEmptyTemplate(4, 4)
    template.cells = [
      { id: 'c-1', row: 1, column: 1, content: { type: 'FORMULA', expression: '{c-2} + 1 & "{c-3}"' } },
    ]
    // The one inside the text is no reference.
    expect(generateCellId(template)).toBe('c-3')
    expect(setTextCell(template, { row: 2, column: 2 }, 'x').template.cells[1].id).toBe('c-3')
    expect(setCellContentKind(template, { row: 2, column: 2 }, 'TEXT').template.cells[1].id).toBe('c-3')
    const merged = mergeCells(template, { top: 2, left: 2, bottom: 3, right: 3 }).template
    expect(merged.cells[1].id).toBe('c-3')
  })
})

describe('text cell editing and clearing', () => {
  it('creates, updates (preserving id and leftParent), and clears a text cell', () => {
    const blank = createEmptyTemplate(4, 4)

    // Create text cell at B2
    const created = setTextCell(blank, { row: 2, column: 2 }, '城市')
    expect(created.blockedReason).toBeUndefined()
    const b2 = findCellAt(created.template, 2, 2)
    expect(b2).toBeDefined()
    expect(b2?.content).toEqual({ type: 'TEXT', text: '城市' })
    expect(REPORT_ITEM_ID_PATTERN.test(b2!.id)).toBe(true)

    // Attach explicit leftParent and edit text -> preserves id and leftParent
    const withParent: ReportTemplate = {
      ...created.template,
      cells: created.template.cells.map((c) => ({ ...c, leftParent: { mode: 'NONE' } })),
    }
    const updated = setTextCell(withParent, { row: 2, column: 2 }, '区域/城市')
    const b2After = findCellAt(updated.template, 2, 2)
    expect(b2After?.id).toBe(b2!.id)
    expect(b2After?.leftParent).toEqual({ mode: 'NONE' })
    expect(b2After?.content).toEqual({ type: 'TEXT', text: '区域/城市' })

    // Clear text by setting empty string -> removes cell from template.cells
    const cleared = setTextCell(updated.template, { row: 2, column: 2 }, '')
    expect(findCellAt(cleared.template, 2, 2)).toBeUndefined()
    expect(cleared.template.cells).toHaveLength(0)

    // Setting empty string on already-empty coordinate is a no-op
    const noop = setTextCell(cleared.template, { row: 3, column: 3 }, '')
    expect(noop.template.cells).toHaveLength(0)
  })

  it('rejects NUL characters, text over 1000 code points, and creating beyond 2000 cells', () => {
    const blank = createEmptyTemplate(2, 2)
    expect(setTextCell(blank, { row: 1, column: 1 }, 'bad\0text').blockedReason).toBeDefined()
    expect(setTextCell(blank, { row: 1, column: 1 }, 'a'.repeat(MAX_TEXT_LENGTH + 1)).blockedReason).toBeDefined()

    // 1000 emoji count as 1000 code points -> allowed
    expect(setTextCell(blank, { row: 1, column: 1 }, '😀'.repeat(MAX_TEXT_LENGTH)).blockedReason).toBeUndefined()

    const fullCells = Array.from({ length: MAX_CELLS }, (_, idx) => ({
      id: `c-${idx + 1}`,
      row: Math.floor(idx / 50) + 1,
      column: (idx % 50) + 1,
      content: { type: 'TEXT' as const, text: 'x' },
    }))
    const fullTemplate: ReportTemplate = {
      templateVersion: 1,
      rowCount: 45,
      columnCount: 50,
      sources: [],
      cells: fullCells,
    }
    const blocked = setTextCell(fullTemplate, { row: 45, column: 50 }, 'overflow')
    expect(blocked.blockedReason).toContain(String(MAX_CELLS))
    expect(blocked.template.cells).toHaveLength(MAX_CELLS)
  })

  it('clearing a cell that is referenced as a CELL leftParent resets dependent cells to AUTO with notice', () => {
    const tpl = makeT1LikeTemplate()
    const res = clearCell(tpl, { row: 3, column: 1 }) // clears A3 (c-a3)

    expect(findCellById(res.template, 'c-a3')).toBeUndefined()
    // B3, D4, E4 all referenced c-a3 -> reset to AUTO without cellId
    for (const id of ['c-b3', 'c-d4', 'c-e4']) {
      const cell = findCellById(res.template, id)
      expect(cell?.leftParent).toEqual({ mode: 'AUTO' })
      expect('cellId' in (cell?.leftParent ?? {})).toBe(false)
    }
    // C3 referenced c-b3 (still alive) -> untouched!
    expect(findCellById(res.template, 'c-c3')?.leftParent).toEqual({ mode: 'CELL', cellId: 'c-b3' })

    expect(res.resetParents).toEqual([
      { cellId: 'c-b3', cellLabel: 'B3', axis: 'left', removedParentId: 'c-a3', removedParentLabel: 'A3' },
      { cellId: 'c-d4', cellLabel: 'D4', axis: 'left', removedParentId: 'c-a3', removedParentLabel: 'A3' },
      { cellId: 'c-e4', cellLabel: 'E4', axis: 'left', removedParentId: 'c-a3', removedParentLabel: 'A3' },
    ])
    expect(formatParentResetMessage(res.resetParents)).toContain('父格 A3 已移除')
    expect(formatParentResetMessage(res.resetParents)).toContain('B3、D4、E4')
  })

  it('overwriting an expandable parent cell with text removes expand and resets referencing cells to AUTO', () => {
    const tpl = makeT1LikeTemplate()
    const res = setTextCell(tpl, { row: 3, column: 1 }, '固定文字') // overwrites A3 (GROUP, expand: DOWN)

    const a3 = findCellById(res.template, 'c-a3')!
    expect(a3.content).toEqual({ type: 'TEXT', text: '固定文字' })
    expect(a3.expand).toBeUndefined()

    // B3, D4, E4 referenced c-a3 -> reset to AUTO; C3 referenced c-b3 -> preserved
    expect(findCellById(res.template, 'c-b3')?.leftParent).toEqual({ mode: 'AUTO' })
    expect(findCellById(res.template, 'c-d4')?.leftParent).toEqual({ mode: 'AUTO' })
    expect(findCellById(res.template, 'c-e4')?.leftParent).toEqual({ mode: 'AUTO' })
    expect(findCellById(res.template, 'c-c3')?.leftParent).toEqual({ mode: 'CELL', cellId: 'c-b3' })
    expect(res.resetParents.map((r) => r.cellLabel)).toEqual(['B3', 'D4', 'E4'])
  })
})

describe('row and column insert/delete keep ID-based parent references intact', () => {
  it('inserting a row above shifts cells down while leftParent cellId still resolves to moved parent', () => {
    const tpl = makeT1LikeTemplate()
    // Insert row above row 2 -> A3 moves to A4, D4 moves to D5, E4 moves to E5
    const res = insertRowAbove(tpl, 2, { row: 2, column: 3 })
    expect(res.blockedReason).toBeUndefined()
    expect(res.template.rowCount).toBe(6)
    expect(res.resetParents).toEqual([])
    expect(res.selection).toEqual({ row: 2, column: 3 })

    const a3Moved = findCellById(res.template, 'c-a3')!
    const d4Moved = findCellById(res.template, 'c-d4')!
    const e4Moved = findCellById(res.template, 'c-e4')!
    expect(cellLabel(a3Moved.row, a3Moved.column)).toBe('A4')
    expect(cellLabel(d4Moved.row, d4Moved.column)).toBe('D5')
    expect(cellLabel(e4Moved.row, e4Moved.column)).toBe('E5')
    expect(d4Moved.leftParent).toEqual({ mode: 'CELL', cellId: 'c-a3' })
    expect(explicitLeftParentLabel(res.template, d4Moved)).toBe('A4')
    expect(explicitLeftParentLabel(res.template, e4Moved)).toBe('A4')
    // Row 1 (above insertion) did not move
    expect(findCellById(res.template, 'c-a1')?.row).toBe(1)
  })

  it('inserting a row below between parent and child keeps leftParent pointing to original parent', () => {
    const tpl = makeT1LikeTemplate()
    // Insert below row 3 -> A3 stays at A3, D4 moves to D5, E4 moves to E5
    const res = insertRowBelow(tpl, 3, { row: 3, column: 1 })
    expect(res.template.rowCount).toBe(6)
    expect(res.selection).toEqual({ row: 4, column: 1 })
    expect(cellLabel(findCellById(res.template, 'c-a3')!.row, 1)).toBe('A3')
    const d4Moved = findCellById(res.template, 'c-d4')!
    expect(cellLabel(d4Moved.row, d4Moved.column)).toBe('D5')
    expect(d4Moved.leftParent).toEqual({ mode: 'CELL', cellId: 'c-a3' })
    expect(explicitLeftParentLabel(res.template, d4Moved)).toBe('A3')
  })

  it('inserting columns left/right shifts cells right while leftParent resolves to new column label', () => {
    const tpl = makeT1LikeTemplate()
    // Insert left of column 1 -> A3 moves to B3, D4 moves to E4, E4 moves to F4
    const leftRes = insertColumnLeft(tpl, 1, { row: 3, column: 1 })
    expect(leftRes.template.columnCount).toBe(6)
    expect(leftRes.selection).toEqual({ row: 3, column: 1 })
    const a3Moved = findCellById(leftRes.template, 'c-a3')!
    const d4Moved = findCellById(leftRes.template, 'c-d4')!
    expect(cellLabel(a3Moved.row, a3Moved.column)).toBe('B3')
    expect(cellLabel(d4Moved.row, d4Moved.column)).toBe('E4')
    expect(d4Moved.leftParent).toEqual({ mode: 'CELL', cellId: 'c-a3' })
    expect(explicitLeftParentLabel(leftRes.template, d4Moved)).toBe('B3')

    // Insert right of column 2 (between B3 and E4) -> B3 stays at B3, E4 moves to F4
    const rightRes = insertColumnRight(leftRes.template, 2, { row: 3, column: 2 })
    expect(rightRes.template.columnCount).toBe(7)
    expect(rightRes.selection).toEqual({ row: 3, column: 3 })
    const d4MovedAgain = findCellById(rightRes.template, 'c-d4')!
    expect(cellLabel(d4MovedAgain.row, d4MovedAgain.column)).toBe('F4')
    expect(explicitLeftParentLabel(rightRes.template, d4MovedAgain)).toBe('B3')
  })

  it('deleting a non-parent row/column shifts coordinates cleanly without resetting parents', () => {
    const tpl = makeT1LikeTemplate()
    // Delete row 2 (header row) -> A3 -> A2, D4 -> D3
    const rowRes = deleteRow(tpl, 2, { row: 2, column: 1 })
    expect(rowRes.template.rowCount).toBe(4)
    expect(rowRes.resetParents).toEqual([])
    const a3 = findCellById(rowRes.template, 'c-a3')!
    const d4 = findCellById(rowRes.template, 'c-d4')!
    expect(cellLabel(a3.row, a3.column)).toBe('A2')
    expect(cellLabel(d4.row, d4.column)).toBe('D3')
    expect(d4.leftParent).toEqual({ mode: 'CELL', cellId: 'c-a3' })
    expect(explicitLeftParentLabel(rowRes.template, d4)).toBe('A2')

    // Delete column 3 (C3 VALUE cell, not a parent of anyone) -> D3 -> C3
    const colRes = deleteColumn(rowRes.template, 3, { row: 2, column: 3 })
    expect(colRes.template.columnCount).toBe(4)
    expect(colRes.resetParents).toEqual([])
    const d4NowC3 = findCellById(colRes.template, 'c-d4')!
    expect(cellLabel(d4NowC3.row, d4NowC3.column)).toBe('C3')
    expect(explicitLeftParentLabel(colRes.template, d4NowC3)).toBe('A2')
  })

  it('deleting a row containing a parent resets surviving children to AUTO and excludes co-deleted children', () => {
    const tpl = makeT1LikeTemplate()
    // Row 3 contains A3 (parent of B3, D4, E4), B3 (parent of C3), C3.
    // Deleting row 3 removes A3, B3, C3 together. Only surviving D4 (-> D3) and E4 (-> E3) reset!
    const res = deleteRow(tpl, 3, { row: 3, column: 2 })
    expect(res.template.rowCount).toBe(4)
    expect(findCellById(res.template, 'c-a3')).toBeUndefined()
    expect(findCellById(res.template, 'c-b3')).toBeUndefined()
    expect(findCellById(res.template, 'c-c3')).toBeUndefined()

    const d3 = findCellById(res.template, 'c-d4')!
    const e3 = findCellById(res.template, 'c-e4')!
    expect(cellLabel(d3.row, d3.column)).toBe('D3')
    expect(cellLabel(e3.row, e3.column)).toBe('E3')
    expect(d3.leftParent).toEqual({ mode: 'AUTO' })
    expect(e3.leftParent).toEqual({ mode: 'AUTO' })

    expect(res.resetParents).toEqual([
      { cellId: 'c-d4', cellLabel: 'D3', axis: 'left', removedParentId: 'c-a3', removedParentLabel: 'A3' },
      { cellId: 'c-e4', cellLabel: 'E3', axis: 'left', removedParentId: 'c-a3', removedParentLabel: 'A3' },
    ])
    expect(formatParentResetMessage(res.resetParents)).toBe(
      '父格 A3 已移除，格子 D3、E3 的左父格已自动改回默认（自动）。',
    )
  })

  it('deleting a column containing a parent resets surviving children to AUTO with updated coordinates', () => {
    const tpl = makeT1LikeTemplate()
    // Delete column 1 (contains A1, A2, A3, A5). Surviving B3 (-> A3), D4 (-> C4), E4 (-> D4) referenced A3.
    // Surviving C3 (-> B3) referenced B3 (which survived as A3), so C3 keeps CELL reference!
    const res = deleteColumn(tpl, 1, { row: 3, column: 1 })
    expect(res.template.columnCount).toBe(4)
    expect(findCellById(res.template, 'c-a3')).toBeUndefined()

    const b3NowA3 = findCellById(res.template, 'c-b3')!
    const c3NowB3 = findCellById(res.template, 'c-c3')!
    const d4NowC4 = findCellById(res.template, 'c-d4')!
    const e4NowD4 = findCellById(res.template, 'c-e4')!

    expect(cellLabel(b3NowA3.row, b3NowA3.column)).toBe('A3')
    expect(b3NowA3.leftParent).toEqual({ mode: 'AUTO' })
    expect(d4NowC4.leftParent).toEqual({ mode: 'AUTO' })
    expect(e4NowD4.leftParent).toEqual({ mode: 'AUTO' })
    // C3's parent (c-b3) survived and moved to A3!
    expect(c3NowB3.leftParent).toEqual({ mode: 'CELL', cellId: 'c-b3' })
    expect(explicitLeftParentLabel(res.template, c3NowB3)).toBe('A3')

    expect(res.resetParents).toEqual([
      { cellId: 'c-b3', cellLabel: 'A3', axis: 'left', removedParentId: 'c-a3', removedParentLabel: 'A3' },
      { cellId: 'c-d4', cellLabel: 'C4', axis: 'left', removedParentId: 'c-a3', removedParentLabel: 'A3' },
      { cellId: 'c-e4', cellLabel: 'D4', axis: 'left', removedParentId: 'c-a3', removedParentLabel: 'A3' },
    ])
  })

  it('clamps selection to rowCount - 1 / columnCount - 1 when deleting the last row or last column', () => {
    const tpl = createEmptyTemplate(5, 4)
    const afterLastRow = deleteRow(tpl, 5, { row: 5, column: 4 })
    expect(afterLastRow.template.rowCount).toBe(4)
    expect(afterLastRow.selection).toEqual({ row: 4, column: 4 })

    const afterLastCol = deleteColumn(afterLastRow.template, 4, afterLastRow.selection)
    expect(afterLastCol.template.columnCount).toBe(3)
    expect(afterLastCol.selection).toEqual({ row: 4, column: 3 })
  })

  it('enforces contract bounds (1..200 rows, 1..50 columns)', () => {
    const tiny = createEmptyTemplate(1, 1)
    expect(deleteRow(tiny, 1).blockedReason).toContain('至少保留 1 行')
    expect(deleteColumn(tiny, 1).blockedReason).toContain('至少保留 1 列')

    const maxGrid = createEmptyTemplate(MAX_ROWS, MAX_COLUMNS)
    expect(insertRowAbove(maxGrid, 1).blockedReason).toContain(String(MAX_ROWS))
    expect(insertRowBelow(maxGrid, MAX_ROWS).blockedReason).toContain(String(MAX_ROWS))
    expect(insertColumnLeft(maxGrid, 1).blockedReason).toContain(String(MAX_COLUMNS))
    expect(insertColumnRight(maxGrid, MAX_COLUMNS).blockedReason).toContain(String(MAX_COLUMNS))
  })

  it('snapshotReportDraft ignores cell ordering and leading/trailing whitespace on name/description', () => {
    const tpl1 = makeT1LikeTemplate()
    const tpl2: ReportTemplate = { ...tpl1, cells: [...tpl1.cells].reverse() }
    expect(snapshotReportDraft('  月报 ', ' 说明  ', tpl1)).toBe(snapshotReportDraft('月报', '说明', tpl2))
    expect(snapshotReportDraft('月报A', '说明', tpl1)).not.toBe(snapshotReportDraft('月报B', '说明', tpl1))
  })
})
