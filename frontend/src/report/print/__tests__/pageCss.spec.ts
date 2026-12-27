// Paper, margins and page numbers as CSS, splitting and scaling of the table (#611, 架构 §3.8.1).
import { describe, expect, it } from 'vitest'
import type { ReportResultPage } from '../../../api/types'
import { buildReportGrid } from '../../tableGrid'
import { t1ReportResult } from '../../../test/fixtures/reports'
import { DEFAULT_PAGE } from '../../pageLimits'
import { pageCss, pageOf, printableSize } from '../pageCss'
import { printScale, printWarnings, splitRows } from '../printLayout'

const page = (patch: Partial<ReportResultPage> = {}): ReportResultPage => ({ ...DEFAULT_PAGE, ...patch })

describe('pageCss', () => {
  it('has the paper turned, the margins and the page numbers', () => {
    expect(pageCss(DEFAULT_PAGE)).toBe(
      '@page { size: 297mm 210mm; margin: 10mm 10mm 15mm 10mm;\n' +
        '  @bottom-center { content: "第 " counter(page) " 页 / 共 " counter(pages) " 页"; font-size: 9pt; } }',
    )
  })

  it.each<[Partial<ReportResultPage>, string]>([
    [{ orientation: 'PORTRAIT' }, 'size: 210mm 297mm;'],
    [{ paper: 'A3' }, 'size: 420mm 297mm;'],
    [{ paper: 'A5', orientation: 'PORTRAIT' }, 'size: 148mm 210mm;'],
    [{ paper: 'LETTER', orientation: 'PORTRAIT' }, 'size: 215.9mm 279.4mm;'],
    [{ margins: { top: 12, right: 5, bottom: 20, left: 7 } }, 'margin: 12mm 5mm 20mm 7mm;'],
  ])('%j → %s', (patch, css) => {
    expect(pageCss(page(patch))).toContain(css)
  })

  it('uses the defaults for a result without page settings', () => {
    expect(pageOf(t1ReportResult)).toEqual(DEFAULT_PAGE)
    expect(pageOf({ ...t1ReportResult, page: page({ paper: 'A3' }) }).paper).toBe('A3')
  })
})

describe('splitRows', () => {
  const rows = buildReportGrid(t1ReportResult)
  const split = (headerRows?: { from: number; to: number }) => {
    const { above, header, body } = splitRows(rows, headerRows)
    return [above, header, body].map((part) => part.map((r) => r.row))
  }

  it('keeps every row, in its place', () => {
    expect(split({ from: 2, to: 2 })).toEqual([[1], [2], [3, 4, 5, 6]])
    expect(split({ from: 1, to: 2 })).toEqual([[], [1, 2], [3, 4, 5, 6]])
    expect(split({ from: 6, to: 6 })).toEqual([[1, 2, 3, 4, 5], [6], []])
    expect(split()).toEqual([[], [], [1, 2, 3, 4, 5, 6]])
  })
})

describe('scale', () => {
  it('is what makes the table as wide as the page, but never more than 1', () => {
    // 277 mm between the margins
    expect(printableSize(DEFAULT_PAGE).width).toBeCloseTo(1046.93, 2)
    expect(printableSize(DEFAULT_PAGE).height).toBeCloseTo(699.21, 2)
    expect(printScale(500, DEFAULT_PAGE)).toBe(1)
    expect(printScale(1440, DEFAULT_PAGE)).toBe(0.727)
    expect(1440 * printScale(1440, DEFAULT_PAGE)).toBeLessThanOrEqual(printableSize(DEFAULT_PAGE).width)
    expect(printScale(1440, page({ orientation: 'PORTRAIT' }))).toBeLessThan(0.5)
  })

  it('warns below 60%, and about a header higher than a quarter of the page', () => {
    expect(printWarnings(0.6, 100, DEFAULT_PAGE)).toEqual([])
    expect(printWarnings(0.5999, 100, DEFAULT_PAGE)).toEqual([expect.stringContaining('缩小到 59%')])
    expect(printWarnings(1, 174, DEFAULT_PAGE)).toEqual([])
    expect(printWarnings(1, 175, DEFAULT_PAGE)).toEqual(['表头太高，只会印在第一页。'])
    expect(printWarnings(0.7, 240, DEFAULT_PAGE)).toEqual([])
    expect(printWarnings(0.5, 400, DEFAULT_PAGE)).toHaveLength(2)
  })
})
