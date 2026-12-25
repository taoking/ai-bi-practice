import { describe, expect, it } from 'vitest'
import type { ReportResult } from '../../api/types'
import { reportResultWithNotices, t1ReportResult } from '../../test/fixtures/reports'
import { buildReportGrid } from '../tableGrid'

describe('buildReportGrid (架构 §3.7)', () => {
  it('fills sparse positions with blank cells and omits slots covered by rowSpan / columnSpan', () => {
    const rows = buildReportGrid(t1ReportResult)
    expect(rows).toHaveLength(6)

    // Row 1: single merged cell spanning all 5 columns
    expect(rows[0].cells).toHaveLength(1)
    expect(rows[0].cells[0]).toMatchObject({
      row: 1,
      column: 1,
      rowSpan: 1,
      columnSpan: 5,
      text: '华东区 2026 年 6 月订单明细',
      align: 'left',
    })

    // Row 3: 上海 spans rows 3..4, so row 3 has 5 cells, row 4 has only 4 cells (columns 2..5)
    expect(rows[2].cells).toHaveLength(5)
    expect(rows[2].cells[0]).toMatchObject({ row: 3, column: 1, rowSpan: 2, columnSpan: 1, text: '上海' })
    expect(rows[2].cells[2].text).toBe('2026-06')
    expect(rows[2].cells[4]).toMatchObject({ text: '1234.56789012', align: 'right' })

    expect(rows[3].cells.map((c) => c.column)).toEqual([2, 3, 4, 5])
    expect(rows[3].cells[3]).toMatchObject({ text: '0.00000001', align: 'right' })

    // Row 5 (subtotal): sparse column 1 filled as blank, null column 3 rendered blank
    expect(rows[4].cells).toHaveLength(5)
    expect(rows[4].cells[0]).toMatchObject({ column: 1, text: '', empty: true })
    expect(rows[4].cells[1]).toMatchObject({ column: 2, text: '小计', empty: false })
    expect(rows[4].cells[2]).toMatchObject({ column: 3, text: '', empty: true })
    expect(rows[4].cells[4]).toMatchObject({ column: 5, text: '1234.56789013', align: 'right' })

    // Row 6 (total): sparse columns 2 & 3 filled as blank
    expect(rows[5].cells.map((c) => c.text)).toEqual(['总计', '', '', '2', '1234.56789013'])
  })

  it('handles 2D merges (both rowSpan and columnSpan) without emitting covered cells', () => {
    const rows = buildReportGrid(reportResultWithNotices)
    expect(rows).toHaveLength(3)
    // Row 1: (1,1) 2x2 + (1,3) 1x2 → 2 cells total
    expect(rows[0].cells.map((c) => [c.column, c.rowSpan, c.columnSpan, c.text])).toEqual([
      [1, 2, 2, '区域指标'],
      [3, 1, 2, '2026 Q2'],
    ])
    // Row 2: columns 1 and 2 are covered by (1,1), leaving columns 3 and 4
    expect(rows[1].cells.map((c) => [c.column, c.text])).toEqual([
      [3, '销售额'],
      [4, '达标'],
    ])
    // Row 3: all 4 columns
    expect(rows[2].cells.map((c) => c.text)).toEqual(['华东', '上海', '103974.7', '是'])
  })

  it('clamps oversized spans and ignores out-of-bounds or overlapping duplicate cells defensively', () => {
    const result: ReportResult = {
      rowCount: 2,
      columnCount: 2,
      styles: [{ dataType: 'STRING' }],
      cells: [
        { row: 0, column: 1, value: 'out-low', style: 0 },
        { row: 3, column: 1, value: 'out-high', style: 0 },
        { row: 1, column: 1, rowSpan: 10, columnSpan: 10, value: 'A', style: 0 },
        { row: 2, column: 2, value: 'covered-by-A', style: 0 },
      ],
      notices: [],
      generatedAt: '2026-12-25T10:00:00Z',
    }
    const rows = buildReportGrid(result)
    expect(rows).toHaveLength(2)
    expect(rows[0].cells).toHaveLength(1)
    expect(rows[0].cells[0]).toMatchObject({ rowSpan: 2, columnSpan: 2, text: 'A' })
    expect(rows[1].cells).toHaveLength(0)
  })

  it('downgrades an out-of-order merged cell to 1x1 when its span collides with an occupied slot', () => {
    const result: ReportResult = {
      rowCount: 2,
      columnCount: 2,
      styles: [{ dataType: 'STRING' }],
      cells: [
        { row: 2, column: 2, value: '已占用', style: 0 },
        { row: 1, column: 1, rowSpan: 2, columnSpan: 2, value: '碰撞降级', style: 0 },
      ],
      notices: [],
      generatedAt: '2026-12-25T10:00:00Z',
    }
    const rows = buildReportGrid(result)
    expect(rows).toHaveLength(2)
    expect(rows[0].cells).toHaveLength(2)
    expect(rows[0].cells[0]).toMatchObject({ row: 1, column: 1, rowSpan: 1, columnSpan: 1, text: '碰撞降级' })
    expect(rows[0].cells[1]).toMatchObject({ row: 1, column: 2, text: '', empty: true })
    expect(rows[1].cells).toHaveLength(2)
    expect(rows[1].cells[0]).toMatchObject({ row: 2, column: 1, text: '', empty: true })
    expect(rows[1].cells[1]).toMatchObject({ row: 2, column: 2, text: '已占用', empty: false })
  })

  it('fills an entire rowCount x columnCount grid with blank cells when cells is empty', () => {
    const result: ReportResult = {
      rowCount: 2,
      columnCount: 3,
      styles: [],
      cells: [],
      notices: [],
      generatedAt: '2026-12-25T10:00:00Z',
    }
    const rows = buildReportGrid(result)
    expect(rows).toHaveLength(2)
    for (let r = 0; r < 2; r++) {
      expect(rows[r].row).toBe(r + 1)
      expect(rows[r].cells).toHaveLength(3)
      expect(rows[r].cells.map((c) => [c.row, c.column, c.text, c.align, c.empty])).toEqual([
        [r + 1, 1, '', 'left', true],
        [r + 1, 2, '', 'left', true],
        [r + 1, 3, '', 'left', true],
      ])
    }
  })

  it('tolerates invalid style indices gracefully', () => {
    const result: ReportResult = {
      rowCount: 1,
      columnCount: 1,
      styles: [],
      cells: [{ row: 1, column: 1, value: '纯文本', style: 99 }],
      notices: [],
      generatedAt: '2026-12-25T10:00:00Z',
    }
    const rows = buildReportGrid(result)
    expect(rows[0].cells[0]).toMatchObject({ text: '纯文本', align: 'left' })
  })
})
