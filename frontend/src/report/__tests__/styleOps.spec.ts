import { describe, expect, it } from 'vitest'
import type { ReportNumberFormat, ReportTemplate } from '../../api/types'
import { snapshotReportDraft } from '../gridModel'
import { columnWidthsOf, numberFormatPattern, setColumnWidth, updateCellStyle } from '../styleOps'

const at = { row: 1, column: 1 }
const template: ReportTemplate = {
  templateVersion: 1,
  rowCount: 1,
  columnCount: 4,
  sources: [],
  cells: [{ id: 'a', row: 1, column: 1, content: { type: 'TEXT', text: 'x' } }],
}
const styled = (numberFormat: ReportNumberFormat): ReportTemplate => ({
  ...template,
  cells: [{ ...template.cells[0], style: { numberFormat, align: 'RIGHT' } }],
})

describe('setColumnWidth', () => {
  it('sets and clears the width of one or more columns, sorted by column', () => {
    const one = setColumnWidth(template, 3, 3, 120, at).template
    const more = setColumnWidth(one, 1, 2, 80, at).template
    expect(more.columnWidths).toEqual([{ column: 1, width: 80 }, { column: 2, width: 80 }, { column: 3, width: 120 }])
    expect([...columnWidthsOf(more)]).toEqual([[1, 80], [2, 80], [3, 120]])
    expect(setColumnWidth(more, 2, 3, null, at).template.columnWidths).toEqual([{ column: 1, width: 80 }])
    expect(setColumnWidth(more, 1, 4, null, at).template).not.toHaveProperty('columnWidths')
  })

  it.each([39, 801, 100.5])('refuses %s', (width) => {
    expect(setColumnWidth(template, 2, 2, width, at)).toMatchObject({ template, blockedReason: expect.stringContaining('B 列') })
  })
})

describe('updateCellStyle', () => {
  it('writes only what is not the default', () => {
    const style = (t: ReportTemplate, patch: Parameters<typeof updateCellStyle>[2]) => updateCellStyle(t, at, patch).template.cells[0].style
    expect(style(template, { numberFormat: { type: 'DECIMAL', decimals: 2, grouping: true } })).toEqual({ numberFormat: { type: 'DECIMAL' } })
    expect(style(template, { numberFormat: { type: 'PERCENT', decimals: 0, grouping: false } })).toEqual({ numberFormat: { type: 'PERCENT', decimals: 0 } })
    expect(style(template, { numberFormat: { type: 'INTEGER', decimals: 3, grouping: false } })).toEqual({ numberFormat: { type: 'INTEGER', grouping: false } })
    expect(style(styled({ type: 'DECIMAL' }), { align: null })).toEqual({ numberFormat: { type: 'DECIMAL' } })
    expect(style(styled({ type: 'DECIMAL' }), { numberFormat: { type: 'AUTO' } })).toEqual({ align: 'RIGHT' })
    expect(updateCellStyle(template, at, { align: null }).template.cells[0]).not.toHaveProperty('style')
  })

  it('a format set back to what it was is no change, written out or not', () => {
    const stored = styled({ type: 'DECIMAL', decimals: 2, grouping: true })
    const changed = updateCellStyle(stored, at, { numberFormat: { type: 'DECIMAL', decimals: 3 } }).template
    const back = updateCellStyle(changed, at, { numberFormat: { type: 'DECIMAL', decimals: 2 } }).template
    const snapshot = (t: ReportTemplate) => snapshotReportDraft('n', '', t)
    expect(snapshot(changed)).not.toBe(snapshot(stored))
    expect(snapshot(back)).toBe(snapshot(stored))
  })
})

it.each<[ReportNumberFormat | undefined, string]>([
  [undefined, ''],
  [{ type: 'AUTO' }, ''],
  [{ type: 'INTEGER' }, '#,##0'],
  [{ type: 'INTEGER', grouping: false }, '0'],
  [{ type: 'DECIMAL' }, '#,##0.00'],
  [{ type: 'DECIMAL', decimals: 0, grouping: false }, '0'],
  [{ type: 'PERCENT' }, '0.0%'],
  [{ type: 'PERCENT', decimals: 0 }, '0%'],
])('numberFormatPattern(%j) is the one of the exported file: %s', (format, pattern) => {
  expect(numberFormatPattern(format)).toBe(pattern)
})
