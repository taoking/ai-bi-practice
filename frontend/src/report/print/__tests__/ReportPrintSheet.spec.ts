// Printing a report (#611, 架构 §3.8.1): what gets on paper, and when it is put there and taken away.
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { flushPromises, mount, type VueWrapper } from '@vue/test-utils'
import type { ReportResult } from '../../../api/types'
import { reportResultWithNotices, t1ReportResult } from '../../../test/fixtures/reports'
import { formatDateTimeSeconds } from '../../../utils/format'
import { DEFAULT_PAGE } from '../../pageLimits'
import ReportPrintSheet from '../ReportPrintSheet.vue'

const ui = vi.hoisted(() => ({ confirm: vi.fn() }))
vi.mock('element-plus', async (importOriginal) => ({
  ...(await importOriginal<typeof import('element-plus')>()),
  ElMessageBox: { confirm: ui.confirm },
}))

const withHeader: ReportResult = { ...t1ReportResult, page: { ...DEFAULT_PAGE, headerRows: { from: 2, to: 2 } } }

let wrapper: VueWrapper<InstanceType<typeof ReportPrintSheet>>
/** What was there when `window.print()` was called. */
let printed: string[]

function open(result: ReportResult | null, title = '订单明细'): void {
  wrapper = mount(ReportPrintSheet, { props: { title, result }, attachTo: document.body })
}
const sheet = () => document.querySelector<HTMLElement>('body > [data-test="print-sheet"]')!
const all = (name: string) => [...sheet().querySelectorAll<HTMLElement>(`[data-test="${name}"]`)]
const rowsOf = (element: Element | null) => [...(element?.querySelectorAll('tr') ?? [])].map((tr) => tr.dataset.row)
const styles = () => [...document.head.querySelectorAll('style')].map((s) => s.textContent).filter((s) => s.includes('.report-print)'))
const beforePrint = () => window.dispatchEvent(new Event('beforeprint'))
const afterPrint = () => window.dispatchEvent(new Event('afterprint'))

beforeEach(() => {
  printed = []
  ui.confirm.mockReset().mockResolvedValue('confirm')
  vi.stubGlobal(
    'print',
    vi.fn(() => {
      beforePrint()
      printed.push(sheet().textContent)
      afterPrint()
    }),
  )
})

afterEach(() => {
  wrapper.unmount()
  vi.unstubAllGlobals()
  vi.restoreAllMocks()
})

describe('ReportPrintSheet', () => {
  it('is empty until it is printed, and again afterwards', () => {
    open(withHeader)
    expect(sheet().childNodes).toHaveLength(0)
    expect(styles()).toHaveLength(0)

    beforePrint()
    expect(all('print-title')[0].textContent!.trim()).toBe('订单明细')
    expect(all('print-generated-at')[0].textContent).toContain(formatDateTimeSeconds(withHeader.generatedAt))
    expect(styles()).toHaveLength(1)
    expect(styles()[0]).toContain('size: 297mm 210mm')
    expect(styles()[0]).toContain('body > :not(.report-print) { display: none !important; }')

    afterPrint()
    expect(sheet().childNodes).toHaveLength(0)
    expect(styles()).toHaveLength(0)
  })

  it('prints rows before the header once, and all others in the table with the header', () => {
    open(withHeader)
    beforePrint()
    const [above] = all('print-table-above')
    const [main] = all('print-table')
    expect(rowsOf(above)).toEqual(['1'])
    expect(rowsOf(main.querySelector('thead'))).toEqual(['2'])
    expect(rowsOf(main.querySelector('tbody'))).toEqual(['3', '4', '5', '6'])
    expect(main.querySelectorAll('tbody')).toHaveLength(1)
    // The same columns in both, and the same texts as on the screen.
    const widths = (table: HTMLElement) => [...table.querySelectorAll('col')].map((col) => col.style.width)
    expect(widths(above)).toHaveLength(5)
    expect(widths(above)).toEqual(widths(main))
    expect(main.textContent).toContain('1234.56789012')
    expect(main.querySelector('tbody td')!.getAttribute('rowspan')).toBe('2')
  })

  it('has one line between the two tables, at the top of the header', () => {
    open(withHeader)
    beforePrint()
    const bottom = [...all('print-table-above')[0].querySelectorAll('td')].map((td) => td.style.borderBottomStyle)
    const top = [...all('print-table')[0].querySelectorAll<HTMLElement>('thead td')].map((td) => td.style.borderTop)
    expect(bottom).toEqual(['none'])
    expect(top).toHaveLength(5)
    expect(new Set(top)).toEqual(new Set([expect.stringMatching(/^1px solid/)]))
  })

  it('is one table without header rows or when they begin at the top, and uses the defaults without page settings', () => {
    open(t1ReportResult)
    beforePrint()
    expect(all('print-table-above')).toHaveLength(0)
    expect(sheet().querySelector('thead')).toBeNull()
    expect(rowsOf(all('print-table')[0])).toHaveLength(6)
    expect(styles()[0]).toContain('margin: 10mm 10mm 15mm 10mm')
    afterPrint()
    wrapper.unmount()

    open({ ...withHeader, page: { ...DEFAULT_PAGE, headerRows: { from: 1, to: 2 } } })
    beforePrint()
    expect(all('print-table-above')).toHaveLength(0)
    expect(rowsOf(sheet().querySelector('thead'))).toEqual(['1', '2'])
  })

  it('has grid lines only when the result says so', () => {
    const line = () => all('print-table')[0].style.getPropertyValue('--report-print-line')
    open(withHeader)
    beforePrint()
    expect(line()).toMatch(/^1px solid/)
    afterPrint()
    wrapper.unmount()
    open({ ...withHeader, page: { ...withHeader.page!, gridLines: false } })
    beforePrint()
    expect(line()).toBe('none')
  })

  it('prints every notice as it is', () => {
    open(reportResultWithNotices)
    beforePrint()
    expect(all('print-notice').map((n) => n.textContent!.trim())).toEqual(reportResultWithNotices.notices.map((n) => n.message))
  })

  it('without a result only says so', async () => {
    open(null)
    beforePrint()
    expect(sheet().textContent.trim()).toBe('没有可以打印的结果')
    expect(styles()[0]).not.toContain('@page')
    afterPrint()
    await wrapper.vm.print()
    expect(window.print).not.toHaveBeenCalled()
  })

  it('makes the table fit the page: with widths that are set, or measured ones', () => {
    const scale = () => Number(sheet().querySelector<HTMLElement>('.report-print__tables')!.style.getPropertyValue('--report-print-scale'))
    open({ ...withHeader, columnWidths: [288, 288, 288, 288, 288] })
    beforePrint()
    expect(scale()).toBe(0.727)
    expect(all('print-table')[0].style.width).toBe('1440px')
    afterPrint()
    wrapper.unmount()

    vi.spyOn(HTMLTableCellElement.prototype, 'getBoundingClientRect').mockReturnValue({ width: 99.2 } as DOMRect)
    open(withHeader)
    beforePrint()
    expect(scale()).toBe(1)
    expect([...all('print-table')[0].querySelectorAll('col')].map((col) => col.style.width)).toEqual(Array(5).fill('101px'))
    expect(sheet().querySelector('.report-print__measure')).toBeNull()
    expect(sheet().className).toBe('report-print')
  })

  it('the button prints at once, or asks when the table gets very small', async () => {
    open(withHeader)
    await wrapper.vm.print()
    expect(ui.confirm).not.toHaveBeenCalled()
    expect(printed).toHaveLength(1)
    expect(printed[0]).toContain('总计')

    await wrapper.setProps({ result: { ...withHeader, columnWidths: [800, 800, 800, 800, 800] } })
    await wrapper.vm.print()
    expect(ui.confirm).toHaveBeenCalledWith(expect.stringContaining('缩小到 26%'), '打印', expect.anything())
    expect(printed).toHaveLength(2)

    ui.confirm.mockRejectedValue('cancel')
    await wrapper.vm.print()
    expect(printed).toHaveLength(2)
    expect(sheet().childNodes).toHaveLength(0)
    expect(styles()).toHaveLength(0)
  })

  it('says when the header is too high to be repeated', async () => {
    vi.spyOn(HTMLElement.prototype, 'offsetHeight', 'get').mockReturnValue(200)
    open(withHeader)
    await wrapper.vm.print()
    expect(ui.confirm).toHaveBeenCalledWith('表头太高，只会印在第一页。', '打印', expect.anything())
  })

  it('does not print what was asked about when there is another result by then', async () => {
    let answer!: (value: string) => void
    ui.confirm.mockReturnValue(new Promise((resolve) => (answer = resolve)))
    open({ ...withHeader, columnWidths: [800, 800, 800, 800, 800] })
    void wrapper.vm.print()
    await wrapper.setProps({ result: null })
    answer('confirm')
    await flushPromises()
    expect(window.print).not.toHaveBeenCalled()
    expect(sheet().childNodes).toHaveLength(0)
  })

  it('is gone with the page', () => {
    open(withHeader)
    beforePrint()
    wrapper.unmount()
    expect(sheet()).toBeNull()
    expect(styles()).toHaveLength(0)
    beforePrint()
    expect(styles()).toHaveLength(0)
  })
})
