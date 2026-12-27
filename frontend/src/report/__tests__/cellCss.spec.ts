// The line where a printed table is split in two (#611, 架构 §3.8.1): drawn once, by the header.
import { describe, expect, it } from 'vitest'
import type { ReportBorder, ReportBorders, ReportResult } from '../../api/types'
import { gridLineCss, seamCss } from '../cellCss'
import { buildReportGrid } from '../tableGrid'

type Cell = [row: number, column: number, borders?: ReportBorders, columnSpan?: number, rowSpan?: number]

/** The styles of the cells at the line between rows 2 and 3, by `row,column`. */
function seam(cells: Cell[], gridLines: boolean): Record<string, object> {
  const result: ReportResult = {
    rowCount: 4,
    columnCount: 3,
    cells: cells.map(([row, column, , columnSpan, rowSpan], style) => ({
      row,
      column,
      value: 'x',
      style,
      ...(columnSpan ? { columnSpan } : {}),
      ...(rowSpan ? { rowSpan } : {}),
    })),
    styles: cells.map(([, , borders]) => ({ dataType: 'STRING', ...(borders ? { borders } : {}) })),
    notices: [],
    generatedAt: '2026-12-27T00:00:00Z',
  }
  const rows = buildReportGrid(result)
  return Object.fromEntries(
    [...seamCss(rows.slice(0, 2), rows[2], gridLines)].map(([cell, css]) => [`${cell.row},${cell.column}`, css]),
  )
}

const thin = (color?: string): ReportBorder => ({ style: 'THIN', ...(color ? { color } : {}) })
const thick = (color?: string): ReportBorder => ({ style: 'THICK', ...(color ? { color } : {}) })

describe('seamCss', () => {
  it('has one grid line, at the top of the header', () => {
    expect(seam([[1, 1], [3, 1]], true)).toEqual({
      '2,1': { borderBottom: 'none' },
      '2,2': { borderBottom: 'none' },
      '2,3': { borderBottom: 'none' },
      '3,1': { borderTop: gridLineCss(true) },
      '3,2': { borderTop: gridLineCss(true) },
      '3,3': { borderTop: gridLineCss(true) },
    })
    expect(gridLineCss(true)).toMatch(/^1px solid /)
  })

  it('finds the cells above it that begin in an earlier row', () => {
    const css = seam([[1, 1, undefined, 2, 2]], true)
    expect(css['1,1']).toEqual({ borderBottom: 'none' })
    expect(Object.keys(css)).toEqual(['1,1', '2,3', '3,1', '3,2', '3,3'])
  })

  it('has no line without grid lines or borders', () => {
    expect(seam([[3, 1]], false)['3,1']).toEqual({ borderTop: 'none' })
    expect(gridLineCss(false)).toBe('none')
  })

  it.each<[string, ReportBorder | undefined, ReportBorder | undefined, string]>([
    ['only the one above is set', thin('#C00000'), undefined, '1px solid #C00000'],
    ['only the header is set', undefined, thick(), '3px solid #000000'],
    ['the header is wider', thin('#C00000'), thick('#00C000'), '3px solid #00C000'],
    ['the one above is wider', thick('#C00000'), { style: 'MEDIUM' }, '3px solid #C00000'],
    ['both are as wide: the one above', thin('#C00000'), thin('#00C000'), '1px solid #C00000'],
  ])('draws the border that counts, at the header: %s', (_name, bottom, top, line) => {
    const css = seam([[2, 1, bottom && { bottom }], [3, 1, top && { top }]], false)
    expect(css['2,1']).toEqual({ borderBottom: 'none' })
    expect(css['3,1']).toEqual({ borderTop: line })
    expect(css['3,2']).toEqual({ borderTop: 'none' })
  })

  it('a header below several cells has the widest of their borders, the leftmost of those', () => {
    const above: Cell[] = [
      [2, 1, { bottom: thin('#111111') }],
      [2, 2, { bottom: thick('#222222') }],
      [2, 3, { bottom: thick('#333333') }],
    ]
    expect(seam([...above, [3, 1, undefined, 3]], false)['3,1']).toEqual({ borderTop: '3px solid #222222' })
  })

  it('is empty when the table is not split', () => {
    expect(seamCss([], undefined, true).size).toBe(0)
  })
})
