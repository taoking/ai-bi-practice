// Page settings in the designer (#611, 架构 §3.8.1): which rows are repeated, checked with the shared samples, how they
// move with rows added and deleted, and defaults left out.
import { describe, expect, it } from 'vitest'
import type { ReportCell, ReportResultPage, ReportTemplate } from '../../api/types'
import { deleteRow, insertRowAbove, insertRowBelow, snapshotReportDraft } from '../gridModel'
import { DEFAULT_PAGE } from '../pageLimits'
import { autoHeaderRows, headerRowsProblem, pageSettingsOf, updatePage, withHeaderRow } from '../pageOps'
import { analyzeTemplateParents } from '../parents'

interface Sample {
  expect: { reason?: string; page?: ReportResultPage }
  template: ReportTemplate
}
const valid = import.meta.glob<Sample>('../../../../docs/03-设计/report-samples/valid/*.json', { eager: true, import: 'default' })
const invalid = import.meta.glob<Sample>('../../../../docs/03-设计/report-samples/invalid/page-header-*.json', {
  eager: true,
  import: 'default',
})
const entries = (samples: Record<string, Sample>) =>
  Object.entries(samples).map(([path, sample]) => [path.split('/').pop()!.replace('.json', ''), sample] as const)

const auto = (template: ReportTemplate) => autoHeaderRows(template, analyzeTemplateParents(template))
const problemOf = (template: ReportTemplate) =>
  headerRowsProblem(template, pageSettingsOf(template).headerRows, analyzeTemplateParents(template))

const text = (id: string, row: number, patch: Partial<ReportCell> = {}): ReportCell => ({
  id,
  row,
  column: 1,
  content: { type: 'TEXT', text: id },
  ...patch,
})
function template(patch: Partial<ReportTemplate> = {}): ReportTemplate {
  return {
    templateVersion: 1,
    rowCount: 20,
    columnCount: 3,
    sources: [{ id: 's1', name: '订单', datasetId: 1 }],
    cells: [
      text('c-title', 1),
      text('c-head', 2),
      { id: 'c-group', row: 3, column: 1, expand: 'DOWN', content: { type: 'GROUP', sourceId: 's1', fieldId: 1 } },
    ],
    ...patch,
  }
}
const rows = (from: number, to: number) => ({ page: { headerRows: { mode: 'ROWS' as const, from, to } } })
const at = { row: 1, column: 1 }

describe('header rows found automatically', () => {
  // Above the first block nothing expands down, so the rows of the result are those of the template.
  const samples = entries(valid).filter(([, s]) => s.expect.page && !s.template.page?.headerRows)

  it.each(samples)('are those of the result in sample %s', (_name, sample) => {
    const found = auto(sample.template)
    expect('rows' in found ? found.rows : undefined).toEqual(sample.expect.page!.headerRows)
  })

  it('has samples with and without', () => {
    expect(samples.filter(([, s]) => s.expect.page!.headerRows).length).toBeGreaterThan(0)
    expect(samples.filter(([, s]) => !s.expect.page!.headerRows).length).toBeGreaterThan(2)
  })

  it('says why there are none', () => {
    const base = template()
    expect(auto(base)).toEqual({ rows: { from: 1, to: 2 } })
    expect(auto(template({ cells: [text('c-1', 1)] }))).toEqual({ reason: '没有向下扩展的格子' })
    expect(auto(template({ cells: [{ ...base.cells[2], row: 1 }] }))).toEqual({
      reason: expect.stringContaining('从第 1 行就开始'),
    })
    expect(auto(template({ cells: [{ ...base.cells[2], row: 11 }] }))).toEqual({ rows: { from: 1, to: 10 } })
    expect(auto(template({ cells: [{ ...base.cells[2], row: 12 }] }))).toEqual({ reason: expect.stringContaining('有 11 行') })
    expect(auto(template({ cells: [...base.cells, text('c-b2', 2, { column: 2, rowSpan: 2 })] }))).toEqual({
      reason: expect.stringContaining('合并格 B2'),
    })
  })
})

describe('chosen header rows', () => {
  it.each(entries(valid).filter(([, s]) => s.template.page?.headerRows))('are fine in sample %s', (_name, sample) => {
    expect(problemOf(sample.template)).toBeNull()
  })

  it.each(entries(invalid).filter(([, s]) => ['HEADER_ROWS_INVALID', 'OUT_OF_GRID'].includes(s.expect.reason!)))(
    'have a problem in sample %s, as the backend will say',
    (_name, sample) => {
      expect(problemOf(sample.template)).not.toBeNull()
    },
  )

  it('says what it is', () => {
    expect(problemOf(template(rows(1, 2)))).toBeNull()
    expect(problemOf(template(rows(2, 3)))).toContain('第 3 行会随 A3 向下扩展')
    expect(problemOf(template(rows(4, 14)))).toContain('现在是 11 行')
    expect(problemOf(template(rows(20, 21)))).toContain('只有 20 行')
    const merged = [...template().cells, text('c-b1', 1, { column: 2, rowSpan: 2 })]
    expect(problemOf(template({ ...rows(2, 2), cells: merged }))).toContain('合并格 B1')
    expect(problemOf(template({ ...rows(1, 2), cells: merged }))).toBeNull()
  })

  it('moves the other end along instead of turning them round', () => {
    expect(withHeaderRow({ from: 2, to: 3 }, 'from', 5)).toEqual({ from: 5, to: 5 })
    expect(withHeaderRow({ from: 2, to: 3 }, 'to', 1)).toEqual({ from: 1, to: 1 })
    expect(withHeaderRow({ from: 2, to: 3 }, 'to', 4)).toEqual({ from: 2, to: 4 })
  })
})

describe('header rows when rows are added and deleted', () => {
  const headerRows = (t: ReportTemplate) => [t.page?.headerRows?.from, t.page?.headerRows?.to]

  it.each([
    [1, [3, 5]],
    [2, [3, 5]], // before the first one: it stays the first one
    [3, [2, 5]], // between them: one more
    [4, [2, 5]],
    [5, [2, 4]],
  ])('a row inserted above row %i makes 2～4 to %j', (row, expected) => {
    expect(headerRows(insertRowAbove(template(rows(2, 4)), row, at).template)).toEqual(expected)
  })

  it('a row inserted below the last one is none of them', () => {
    expect(headerRows(insertRowBelow(template(rows(2, 4)), 4, at).template)).toEqual([2, 4])
    expect(headerRows(insertRowBelow(template(rows(2, 4)), 3, at).template)).toEqual([2, 5])
    expect(headerRows(insertRowBelow(template(rows(2, 4)), 1, at).template)).toEqual([3, 5])
  })

  it('more than can be repeated: says so once, and cuts nothing off', () => {
    const ten = template(rows(2, 11))
    for (const result of [insertRowAbove(ten, 5, at), insertRowBelow(ten, 5, at)]) {
      expect(headerRows(result.template)).toEqual([2, 12])
      expect(result.headerRowsChange).toBe('too-many')
      expect(insertRowAbove(result.template, 5, at).headerRowsChange).toBeUndefined()
    }
    expect(insertRowAbove(ten, 1, at).headerRowsChange).toBeUndefined()
    expect(insertRowAbove(template(rows(2, 10)), 5, at).headerRowsChange).toBeUndefined()
  })

  it.each([
    [1, [1, 3]],
    [2, [2, 3]],
    [4, [2, 3]],
    [5, [2, 4]],
  ])('row %i deleted makes 2～4 to %j', (row, expected) => {
    const result = deleteRow(template(rows(2, 4)), row, at)
    expect(headerRows(result.template)).toEqual(expected)
    expect(result.headerRowsChange).toBeUndefined()
  })

  it('goes back to automatic when the last one is deleted, and keeps the rest', () => {
    const before = template({ page: { paper: 'A3', ...rows(2, 2).page } })
    const result = deleteRow(before, 2, at)
    expect(result.template.page).toEqual({ paper: 'A3' })
    expect(result.headerRowsChange).toBe('reset')
    expect(before.page).toEqual({ paper: 'A3', ...rows(2, 2).page })
    expect(deleteRow(template(rows(2, 2)), 2, at).template).not.toHaveProperty('page')
  })

  it('has nothing to move without them', () => {
    expect(insertRowAbove(template(), 1, at).template).not.toHaveProperty('page')
    const none = template({ page: { headerRows: { mode: 'NONE' } } })
    expect(deleteRow(none, 1, at).template.page).toEqual(none.page)
  })
})

describe('updatePage', () => {
  it('leaves defaults out, and the page settings when nothing is left', () => {
    const a3 = updatePage(template(), { paper: 'A3' }, at).template
    expect(a3.page).toEqual({ paper: 'A3' })
    const margins = { ...DEFAULT_PAGE.margins, top: 20 }
    const more = updatePage(a3, { margins, headerRows: { mode: 'NONE' } }, at).template
    expect(more.page).toEqual({ paper: 'A3', margins, headerRows: { mode: 'NONE' } })
    const back = updatePage(more, { paper: 'A4', margins: { ...DEFAULT_PAGE.margins }, headerRows: { mode: 'AUTO' } }, at)
    expect(back.template).not.toHaveProperty('page')
    expect(updatePage(more, null, at).template).not.toHaveProperty('page')
    expect(more.page?.paper).toBe('A3')
  })

  it('defaults written down are no change', () => {
    const written = template({ page: { paper: 'A4', orientation: 'LANDSCAPE', margins: { ...DEFAULT_PAGE.margins } } })
    expect(snapshotReportDraft('', '', written)).toBe(snapshotReportDraft('', '', template()))
    expect(snapshotReportDraft('', '', template({ page: { paper: 'A3' } }))).not.toBe(snapshotReportDraft('', '', template()))
  })
})
