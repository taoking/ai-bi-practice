// Links between sources (#592): which are needed, adding, changing and removing them, and what goes with a cell.
import { describe, expect, it } from 'vitest'
import type { DatasetField, DataType, ReportTemplate } from '../../api/types'
import { clearCellsById, deleteColumn, deleteRow, insertRowAbove } from '../gridModel'
import { linksOfSource, lostLinks, lostLinksText, withoutLinks } from '../lostLinks'
import { analyzeTemplateParents } from '../parents'
import { linkFieldOptions, linkTypeMessage, neededLinks, setSourceLink } from '../sourceLinks'
import { changeSourceDataset, removeSource, setCellContentKind, updateBoundCellSource } from '../templateOps'

const samples = import.meta.glob<{
  requires?: string[]
  expect: { reason?: string; cellId?: string; relatedCellId?: string; sourceId?: string }
  template: ReportTemplate
}>('../../../../docs/03-设计/report-samples/{valid,invalid}/*.json', { eager: true, import: 'default' })

function sample(name: string): ReportTemplate {
  return structuredClone(Object.entries(samples).find(([path]) => path.endsWith(`/${name}.json`))![1].template)
}

const TWO_LEVELS = 'links-two-levels-unmatched' // 本月: A2 城市, B2 品类; 上月 in D2 linked to both
const sel = { row: 1, column: 1 }

function missing(template: ReportTemplate): string[] {
  return neededLinks(template, analyzeTemplateParents(template))
    .filter(({ sourceId, target }) => !template.sources.find((s) => s.id === sourceId)!.links?.some((l) => l.cellId === target.id))
    .map(({ sourceId, target, usedBy }) => `${sourceId} ${target.id} ${usedBy.map((c) => c.id).join(',')}`)
}

describe('neededLinks', () => {
  const linkSamples = Object.entries(samples).filter(([, s]) => s.requires?.includes('LINKS'))

  it.each(linkSamples.filter(([path]) => path.includes('/valid/')))('%s has all the links it needs', (_, { template }) => {
    expect(missing(template)).toEqual([])
  })

  it.each(linkSamples.filter(([, s]) => s.expect.reason === 'LINK_MISSING'))('%s lacks one', (_, s) => {
    const { sourceId, relatedCellId, cellId } = s.expect
    expect(missing(s.template)).toEqual([`${sourceId} ${relatedCellId} ${cellId}`])
  })

  it('finds both levels, lists the cells that repeat, and leaves out totals and texts', () => {
    const template = sample(TWO_LEVELS)
    delete template.sources[1].links
    expect(missing(template)).toEqual(['prev c-a2 c-d2', 'prev c-b2 c-d2'])
  })

  it('looks at groups expanding right as well', () => {
    const template = sample(TWO_LEVELS)
    template.cells = [
      { id: 'g', row: 1, column: 2, expand: 'RIGHT', content: { type: 'GROUP', sourceId: 'cur', fieldId: 105 } },
      { id: 'v', row: 2, column: 2, content: { type: 'AGGREGATE', sourceId: 'prev', fieldId: 110, aggregation: 'SUM' } },
    ]
    delete template.sources[1].links
    expect(missing(template)).toEqual(['prev g v'])
  })
})

describe('setSourceLink', () => {
  it('adds, changes and removes a link and leaves nothing behind', () => {
    const template = sample(TWO_LEVELS)
    delete template.sources[1].links
    const added = setSourceLink(template, 'prev', 'c-a2', 105, sel).template
    expect(added.sources[1].links).toEqual([{ fieldId: 105, cellId: 'c-a2' }])
    expect(template.sources[1]).not.toHaveProperty('links') // the one before is untouched
    const both = setSourceLink(added, 'prev', 'c-b2', 108, sel).template
    const changed = setSourceLink(both, 'prev', 'c-a2', 104, sel).template
    expect(changed.sources[1].links).toEqual([{ fieldId: 104, cellId: 'c-a2' }, { fieldId: 108, cellId: 'c-b2' }])
    const one = setSourceLink(changed, 'prev', 'c-a2', null, sel).template
    expect(one.sources[1].links).toEqual([{ fieldId: 108, cellId: 'c-b2' }])
    expect(setSourceLink(one, 'prev', 'c-b2', null, sel).template.sources[1]).not.toHaveProperty('links')
    expect(setSourceLink(one, 'prev', 'c-a2', null, sel).template).toBe(one)
  })

  it('stops at 20 links, but the ones there can still be changed', () => {
    const template = sample(TWO_LEVELS)
    template.sources[1].links = Array.from({ length: 20 }, (_, i) => ({ fieldId: 105, cellId: `g${i}` }))
    expect(setSourceLink(template, 'prev', 'c-a2', 105, sel)).toMatchObject({ template, blockedReason: '每个数据来源最多关联 20 个分组格' })
    expect(setSourceLink(template, 'prev', 'g3', 104, sel).template.sources[1].links![3]).toEqual({ fieldId: 104, cellId: 'g3' })
  })
})

describe('links that go with a cell or source', () => {
  const lostBy = (after: ReportTemplate) => lostLinks(sample(TWO_LEVELS), after)

  it.each([
    ['clearing the cell', (t: ReportTemplate) => clearCellsById(t, new Set(['c-a2'])).template, '「上月」对上 A2 的关联'],
    ['deleting its column', (t: ReportTemplate) => deleteColumn(t, 2).template, '「上月」对上 B2 的关联'],
    ['deleting its row', (t: ReportTemplate) => deleteRow(t, 2).template, '「上月」对上 A2 的关联；「上月」对上 B2 的关联'],
    ['making it a text', (t: ReportTemplate) => setCellContentKind(t, { row: 2, column: 1 }, 'TEXT').template, '「上月」对上 A2 的关联'],
    ['giving it to the source of the link', (t: ReportTemplate) => updateBoundCellSource(t, { row: 2, column: 1 }, 'prev').template, '「上月」对上 A2 的关联'],
  ])('%s', (_, change, text) => {
    const after = change(sample(TWO_LEVELS))
    expect(lostLinksText(lostBy(after))).toBe(text)
    const pruned = withoutLinks(after, lostBy(after))
    const left = [...text.matchAll(/A2|B2/g)].map(([label]): string => (label === 'A2' ? 'c-a2' : 'c-b2'))
    expect(pruned.sources[1].links ?? []).toEqual(sample(TWO_LEVELS).sources[1].links!.filter((l) => !left.includes(l.cellId)))
  })

  it('a merged cell that is cleared stays, but is no group any more', () => {
    const template = sample(TWO_LEVELS)
    template.cells.find((c) => c.id === 'c-a2')!.rowSpan = 2
    expect(lostLinks(template, clearCellsById(template, new Set(['c-a2'])).template)).toHaveLength(1)
  })

  it('moving a group loses nothing', () => {
    expect(lostBy(insertRowAbove(sample(TWO_LEVELS), 1).template)).toEqual([])
  })

  it('removing a source takes its links along, and those of others to its groups', () => {
    const template = sample(TWO_LEVELS)
    const withoutPrev = removeSource(template, 'prev', sel).template
    expect(withoutPrev.sources.map((s) => s.id)).toEqual(['cur'])
    expect(JSON.stringify(withoutPrev)).not.toContain('links')

    const withoutCur = removeSource(template, 'cur', sel)
    expect(withoutCur.template.sources).toEqual([{ ...template.sources[1], links: undefined }])
    expect(withoutCur.template.sources[0]).not.toHaveProperty('links')
    expect(withoutCur.removedCellCoords).toEqual(['A2', 'B2', 'C2', 'C3'])
    expect(linksOfSource(template, 'cur')).toHaveLength(2)
    expect(linksOfSource(template, 'prev')).toHaveLength(2)
  })

  it('so does another dataset: the fields of the links are those of the old one', () => {
    const template = sample(TWO_LEVELS)
    expect(changeSourceDataset(template, 'prev', 9, sel).template.sources[1]).toEqual({ id: 'prev', name: '上月', datasetId: 9, filters: [] })
    expect(changeSourceDataset(template, 'cur', 9, sel).template.sources[1]).not.toHaveProperty('links')
  })
})

describe('choosing the field', () => {
  const field = (id: number, columnName: string, dataType: DataType, hidden = false): DatasetField => ({
    id, columnName, displayName: `显示 ${columnName}`, dataType, role: 'DIMENSION', ordinal: id, hidden,
  })
  const FIELDS = [
    field(1, 'channel', 'STRING'), field(2, 'order_date', 'DATE'), field(3, 'order_time', 'DATETIME'),
    field(4, 'region', 'STRING'), field(5, 'raw', 'UNKNOWN'), field(6, 'secret', 'STRING', true),
  ]

  it('offers fields of the same type only, the same name first, and keeps the current one', () => {
    expect(linkFieldOptions(FIELDS, field(90, 'region', 'STRING')).map((f) => f.id)).toEqual([4, 1])
    expect(linkFieldOptions(FIELDS, field(90, 'day', 'DATE')).map((f) => f.id)).toEqual([2])
    expect(linkFieldOptions(FIELDS, field(90, 'day', 'DATE'), 3).map((f) => f.id)).toEqual([2, 3])
    expect(linkFieldOptions(FIELDS, field(90, 'region', 'STRING'), 6).map((f) => f.id)).toEqual([4, 6, 1])
  })

  it('explains different types; a date and a date with time are different', () => {
    expect(linkTypeMessage(FIELDS[0], field(90, 'region', 'STRING'), 'A2')).toBeNull()
    expect(linkTypeMessage(FIELDS[2], field(90, 'day', 'DATE'), 'A2')).toBe(
      '「显示 order_time」是日期时间，A2 的「显示 day」是日期，类型不同，对不上。日期和日期时间也算不同类型，请换一个日期字段。',
    )
    expect(linkTypeMessage(FIELDS[0], field(90, 'amount', 'DECIMAL'), 'A2')).not.toContain('也算不同')
  })
})
