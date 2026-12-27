import { mount } from '@vue/test-utils'
import { expect, it } from 'vitest'
import type { ReportBorder, ReportCellStyle, ReportResult, ReportTemplate } from '../../api/types'
import { DEFAULT_PAGE } from '../pageLimits'
import ReportDesignGrid from '../ReportDesignGrid.vue'
import ReportTable from '../ReportTable.vue'
import ReportPrintContent from '../print/ReportPrintContent.vue'
import { cellStyles } from '../cellCss'
import { designGridRows } from '../designGrid'

const red: ReportBorder = { style: 'THIN', color: '#ff0000' }
const blue: ReportBorder = { style: 'THIN', color: '#0000ff' }
const thick: ReportBorder = { style: 'THICK', color: '#00ff00' }
const style: ReportCellStyle = {
  bold: true, italic: true, fontSize: 18, color: '#abcdef', backgroundColor: '#ffff00',
  borders: { left: red, right: { style: 'MEDIUM' } },
}
const template: ReportTemplate = {
  templateVersion: 1, rowCount: 2, columnCount: 2, sources: [],
  cells: [{ row: 1, column: 1, id: 'a', style, content: { type: 'TEXT', text: 'x' } }],
}

function result(bottom?: ReportBorder, top?: ReportBorder, right?: ReportBorder): ReportResult {
  return {
    rowCount: 2, columnCount: 2, notices: [], generatedAt: '2026-12-27T00:00:00Z',
    page: { ...DEFAULT_PAGE, gridLines: false, headerRows: { from: 2, to: 2 } },
    cells: [
      { row: 1, column: 1, style: 0, value: 'x' },
      { row: 1, column: 2, style: 1, value: 'y' },
      { row: 2, column: 1, style: 2, value: 'z', columnSpan: 2 },
    ],
    styles: [
      { dataType: 'STRING', ...style, borders: { ...style.borders, bottom } },
      { dataType: 'STRING', borders: { bottom: right } },
      { dataType: 'STRING', borders: { top } },
    ],
  }
}

const printed = (result: ReportResult) =>
  mount(ReportPrintContent, { props: { title: 'x', result, columnWidths: [80, 80], scale: 1 } })

it('shares the same fonts, fill and border widths across design, preview/view and print', () => {
  for (const wrapper of [
    mount(ReportDesignGrid, { props: { template, selection: { row: 1, column: 1 } } }),
    mount(ReportTable, { props: { result: result() } }),
    printed(result()),
  ]) {
    const [first, second] = wrapper.findAll('td').map((td) => td.element.style)
    expect(first.fontSize).toBe('18pt')
    expect(first.fontWeight).toBe('bold')
    expect(first.fontStyle).toBe('italic')
    expect(first.color).toBe('rgb(171, 205, 239)')
    expect(first.backgroundColor).toBe('rgb(255, 255, 0)')
    expect(first.borderLeft).toBe('1px solid rgb(255, 0, 0)')
    expect(first.borderRight).toBe('2px solid rgb(0, 0, 0)')
    expect(second.borderLeftStyle).toBe('none')
    wrapper.unmount()
  }
})

it.each([
  [red, undefined, undefined, '1px solid rgb(255, 0, 0)'],
  [undefined, blue, undefined, '1px solid rgb(0, 0, 255)'],
  [red, thick, undefined, '3px solid rgb(0, 255, 0)'],
  [red, blue, undefined, '1px solid rgb(255, 0, 0)'],
  [red, blue, thick, '3px solid rgb(0, 255, 0)'],
  [{ ...red, color: 'url(bad)' }, undefined, undefined, '1px solid rgb(0, 0, 0)'],
] as const)('prints only the winning edge on the merged header: %j %j %j', (bottom, top, right, expected) => {
  const wrapper = printed(result(bottom, top, right))
  expect(wrapper.findAll<HTMLTableCellElement>('tbody td').map((td) => td.element.style.borderBottomStyle)).toEqual(['none', 'none'])
  expect(wrapper.get('thead td').element.getAttribute('style')).toContain(`border-top: ${expected}`)
  wrapper.unmount()
})

it('checks every neighbour along a merged edge and never emits untrusted strings', () => {
  const cells: ReportTemplate['cells'] = [
    { ...template.cells[0], columnSpan: 2, style: { backgroundColor: 'url(bad)', color: 'red' } },
    { ...template.cells[0], id: 'b', row: 2, column: 2, style: { borders: { top: red } } },
  ]
  const rows = designGridRows({ ...template, cells }).map((row) => row.slots)
  const css = cellStyles(rows, (slot) => slot.cell?.style)
  expect(css.get(rows[0][0])).toEqual({ borderBottom: 'none' })
})
