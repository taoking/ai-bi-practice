// Links to check after their group got another field (#592).
import { describe, expect, it } from 'vitest'
import type { ReportTemplate } from '../../api/types'
import { insertRowAbove } from '../gridModel'
import { linkReviewLines, linkReviewNote, linksToReview } from '../linkReview'
import { removeSource, updateBoundCellField, updateBoundCellSource, updateGroupOptions } from '../templateOps'

const A2 = { row: 2, column: 1 }
const TEMPLATE: ReportTemplate = {
  templateVersion: 1,
  rowCount: 4,
  columnCount: 4,
  sources: [
    { id: 'cur', name: '本月', datasetId: 1 },
    { id: 'same', name: '本月 2', datasetId: 1 },
    { id: 'prev', name: '上月', datasetId: 1, links: [{ fieldId: 105, cellId: 'c-a2' }, { fieldId: 104, cellId: 'c-b2' }] },
    { id: 'r', name: '区域表', datasetId: 2, links: [{ fieldId: 202, cellId: 'c-a2' }] },
  ],
  cells: [
    { id: 'c-a2', ...A2, expand: 'DOWN', content: { type: 'GROUP', sourceId: 'cur', fieldId: 105 } },
    { id: 'c-b2', row: 2, column: 2, expand: 'DOWN', content: { type: 'GROUP', sourceId: 'cur', fieldId: 104 } },
  ],
}
const lines = (template: ReportTemplate, pending: Parameters<typeof linksToReview>[0]) =>
  linkReviewLines(template, pending, () => undefined)

describe('linksToReview', () => {
  it('lists every link to the group that got another field, and only those', () => {
    const next = updateBoundCellField(TEMPLATE, A2, 107).template
    const pending = linksToReview([], TEMPLATE, next)
    expect(pending.map((l) => `${l.sourceId}/${l.cellId}`)).toEqual(['prev/c-a2', 'r/c-a2'])
    expect(lines(next, pending)).toEqual([
      'A2 现在按「字段 #107」分组，请确认「上月」用「字段 #105」、「区域表」用「字段 #202」对上是否还合适。',
    ])
  })

  it('has a note for the place of each such link, and none for the others', () => {
    const next = updateBoundCellField(TEMPLATE, A2, 107).template
    const pending = linksToReview([], TEMPLATE, next)
    const note = (sourceId: string, cellId: string) => linkReviewNote(next, pending, sourceId, cellId, () => undefined)
    expect(note('prev', 'c-a2')).toBe('A2 换了字段，请确认用「字段 #105」对上是否还合适。')
    expect(note('r', 'c-a2')).toBe('A2 换了字段，请确认用「字段 #202」对上是否还合适。')
    expect(note('prev', 'c-b2')).toBeNull()
    expect(note('same', 'c-a2')).toBeNull()
  })

  it('keeps them through other changes, at the place the group has then', () => {
    const next = updateBoundCellField(TEMPLATE, A2, 107).template
    const pending = linksToReview([], TEMPLATE, next)
    const moved = insertRowAbove(next, 1).template
    const still = linksToReview(pending, next, moved)
    expect(still).toEqual(pending)
    expect(lines(moved, still)[0]).toContain('A3 现在按')
    // Those of a source that is removed go.
    const removed = removeSource(moved, 'r', A2).template
    expect(linksToReview(still, moved, removed).map((l) => l.sourceId)).toEqual(['prev'])
  })

  it('has nothing to say about the same field: another order, or another source of the dataset', () => {
    const sorted = updateGroupOptions(TEMPLATE, A2, { direction: 'DESC' }).template
    expect(linksToReview([], TEMPLATE, sorted)).toEqual([])
    const elsewhere = updateBoundCellSource(TEMPLATE, A2, 'same').template
    expect(elsewhere).not.toBe(TEMPLATE)
    expect(linksToReview([], TEMPLATE, elsewhere)).toEqual([])
  })
})
