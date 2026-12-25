// Shared plain-<table> renderer (架构 §3.7, PRD US-97):
// merged cells (rowspan / colspan, no <td> for covered slots), alignment by dataType,
// time-grain formatting, unrounded numbers, and strict plain-text rendering (no v-html).
import { describe, expect, it } from 'vitest'
import { mount } from '@vue/test-utils'
import { reportResultWithNotices, t1ReportResult } from '../../test/fixtures/reports'
import ReportTable from '../ReportTable.vue'

describe('ReportTable (架构 §3.7, US-97)', () => {
  it('renders a plain <table> with rowSpan / columnSpan and omits covered <td> slots', () => {
    const wrapper = mount(ReportTable, { props: { result: t1ReportResult } })
    const table = wrapper.get('table[data-testid="report-table"]')
    const trs = table.findAll('tbody > tr')
    expect(trs).toHaveLength(6)

    // Row 1: merged across all 5 columns → 1 <td> with colspan=5, no rowspan attr
    const row1Tds = trs[0].findAll('td')
    expect(row1Tds).toHaveLength(1)
    expect(row1Tds[0].attributes('colspan')).toBe('5')
    expect(row1Tds[0].attributes('rowspan')).toBeUndefined()
    expect(row1Tds[0].text()).toBe('华东区 2026 年 6 月订单明细')

    // Row 3: 上海 merges rows 3..4 → 5 <td>; Row 4 has 4 <td> (col 1 omitted)
    const row3Tds = trs[2].findAll('td')
    expect(row3Tds).toHaveLength(5)
    expect(row3Tds[0].attributes('rowspan')).toBe('2')
    expect(row3Tds[0].attributes('colspan')).toBeUndefined()
    expect(row3Tds[0].text()).toBe('上海')

    const row4Tds = trs[3].findAll('td')
    expect(row4Tds).toHaveLength(4)
    expect(row4Tds.map((td) => td.attributes('data-col'))).toEqual(['2', '3', '4', '5'])
  })

  it('aligns numeric cells right, text/date cells left, formats timeGrain, and keeps 8 decimals', () => {
    const wrapper = mount(ReportTable, { props: { result: t1ReportResult } })
    const trs = wrapper.findAll('tbody > tr')

    const row3Tds = trs[2].findAll('td')
    // col 1 STRING → left
    expect(row3Tds[0].attributes('data-align')).toBe('left')
    // col 2 INTEGER → right
    expect(row3Tds[1].attributes('data-align')).toBe('right')
    expect(row3Tds[1].text()).toBe('1001')
    // col 3 DATE(MONTH) → left, formatted via formatTimeGrain
    expect(row3Tds[2].attributes('data-align')).toBe('left')
    expect(row3Tds[2].text()).toBe('2026-06')
    // col 5 DECIMAL → right, NOT rounded to 2 places
    expect(row3Tds[4].attributes('data-align')).toBe('right')
    expect(row3Tds[4].text()).toBe('1234.56789012')

    // Row 4 col 5: tiny 8-decimal number without scientific notation
    const row4Tds = trs[3].findAll('td')
    expect(row4Tds[3].text()).toBe('0.00000001')
  })

  it('renders HTML-like cell text as plain text (no v-html injection)', () => {
    const wrapper = mount(ReportTable, { props: { result: t1ReportResult } })
    const htmlCell = wrapper.get('td[data-row="3"][data-col="4"]')
    expect(htmlCell.text()).toBe('<b>客户A</b>')
    expect(htmlCell.find('b').exists()).toBe(false)
  })

  it('handles 2D merged cells (rowspan + colspan) and boolean/quarter formatting', () => {
    const wrapper = mount(ReportTable, { props: { result: reportResultWithNotices } })
    const trs = wrapper.findAll('tbody > tr')
    expect(trs).toHaveLength(3)

    const row1Tds = trs[0].findAll('td')
    expect(row1Tds).toHaveLength(2)
    expect(row1Tds[0].attributes('rowspan')).toBe('2')
    expect(row1Tds[0].attributes('colspan')).toBe('2')
    expect(row1Tds[0].text()).toBe('区域指标')
    expect(row1Tds[1].attributes('colspan')).toBe('2')
    expect(row1Tds[1].text()).toBe('2026 Q2')

    // Row 2 has only cols 3 and 4
    const row2Tds = trs[1].findAll('td')
    expect(row2Tds).toHaveLength(2)
    expect(row2Tds.map((td) => td.text())).toEqual(['销售额', '达标'])

    // Row 3 has boolean "是"
    const row3Tds = trs[2].findAll('td')
    expect(row3Tds.map((td) => td.text())).toEqual(['华东', '上海', '103974.7', '是'])
  })
})
