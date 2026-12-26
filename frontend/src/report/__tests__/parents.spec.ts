// Verifies `report/parents.ts` against every valid contract sample in
// `docs/03-设计/report-samples/valid/*.json` (架构 §3.7, CR-008 §3.4), plus edge cases
// (text-appears-once detection, parent cycles, non-expanding parents, right-bound text rule).
import { describe, expect, it } from 'vitest'
import type { ReportTemplate } from '../../api/types'
import { cellLabel, findCellById, type ParentAxis } from '../gridModel'
import { analyzeTemplateParents, blockLinesText, resolveParentLabels } from '../parents'

interface ValidSampleFile {
  description: string
  availableFrom?: number
  expect: {
    leftParents: Record<string, string | null>
    upParents?: Record<string, string | null>
    once?: Record<string, string>
    upOnce?: Record<string, string>
  }
  template: ReportTemplate
}

const IMPLEMENTED_SPRINT = 2

const sampleEntries = Object.entries(
  import.meta.glob<ValidSampleFile>('../../../../docs/03-设计/report-samples/valid/*.json', {
    eager: true,
    import: 'default',
  }),
)
  .map(([path, sample]) => [path.split('/').pop() ?? path, sample] as const)
  .filter(([, sample]) => (sample.availableFrom ?? 1) <= IMPLEMENTED_SPRINT)
  .sort(([a], [b]) => a.localeCompare(b))

describe('report/parents.ts against docs/03-设计/report-samples/valid/*.json', () => {
  it('loads all valid contract samples', () => {
    const names = sampleEntries.map(([name]) => name)
    expect(names.length).toBeGreaterThanOrEqual(13)
    expect(names).toContain('t1-group-detail-subtotal.json')
    expect(names).toContain('t1-text-once.json')
    expect(names).toContain('text-follows-right-block.json')
    expect(names).toContain('t2-crosstab.json')
    expect(sampleEntries.filter(([, sample]) => sample.expect.upParents)).not.toHaveLength(0)
  })

  for (const [filename, sample] of sampleEntries) {
    it(`matches the expected parents for ${filename}`, () => {
      const { template, expect: expected } = sample
      expect(resolveParentLabels(template, 'left')).toEqual(expected.leftParents)
      // Samples from Sprint 1 say nothing about up parents: nothing expands right there.
      const noUpParents = Object.fromEntries(Object.keys(expected.leftParents).map((coord) => [coord, null]))
      expect(resolveParentLabels(template, 'up')).toEqual(expected.upParents ?? noUpParents)

      const { byCellId } = analyzeTemplateParents(template)
      const once = (axis: ParentAxis) =>
        template.cells
          .filter((c) => byCellId.get(c.id)![axis].appearsOnceIn.length > 0)
          .map((c) => cellLabel(c.row, c.column))
          .sort()
      expect(once('left')).toEqual(Object.keys(expected.once ?? {}).sort())
      expect(once('up')).toEqual(Object.keys(expected.upOnce ?? {}).sort())
    })
  }
})

describe('report/parents.ts: text-cell rules and malformed draft safety', () => {
  it('does not borrow a right bound cell parent that sits to the right of the text cell', () => {
    // A4 = TEXT ("注"), B3 = GROUP(DOWN), C4 = AGGREGATE(leftParent=B3)
    // Right bound C4 has parent B3, which is at column 2 > A4 column 1 -> A4 stays null!
    const template: ReportTemplate = {
      templateVersion: 1,
      rowCount: 4,
      columnCount: 4,
      sources: [{ id: 's1', name: '订单', datasetId: 1, filters: [] }],
      cells: [
        {
          id: 'c-b3',
          row: 3,
          column: 2,
          expand: 'DOWN',
          content: { type: 'GROUP', sourceId: 's1', fieldId: 105 },
        },
        {
          id: 'c-a4',
          row: 4,
          column: 1,
          content: { type: 'TEXT', text: '注' },
        },
        {
          id: 'c-c4',
          row: 4,
          column: 3,
          leftParent: { mode: 'CELL', cellId: 'c-b3' },
          content: { type: 'AGGREGATE', sourceId: 's1', fieldId: 110, aggregation: 'SUM' },
        },
      ],
    }

    const analysis = analyzeTemplateParents(template)
    expect(resolveParentLabels(template, 'left')).toEqual({
      B3: null,
      A4: null,
      C4: 'B3',
    })
    // A4 is inside B3's block (rows 3..4) with no anchors -> flagged as textAppearsOnce
    expect(analysis.byCellId.get('c-a4')?.left.appearsOnceIn).not.toEqual([])
    expect(analysis.byCellId.get('c-a4')?.left.autoSource).toBe('none')
  })

  it('respects explicit NONE on a text cell even when a right bound cell has a left parent', () => {
    const template: ReportTemplate = {
      templateVersion: 1,
      rowCount: 4,
      columnCount: 4,
      sources: [{ id: 's1', name: '订单', datasetId: 1, filters: [] }],
      cells: [
        {
          id: 'c-a3',
          row: 3,
          column: 1,
          expand: 'DOWN',
          content: { type: 'GROUP', sourceId: 's1', fieldId: 105 },
        },
        {
          id: 'c-b4',
          row: 4,
          column: 2,
          leftParent: { mode: 'NONE' },
          content: { type: 'TEXT', text: '小计' },
        },
        {
          id: 'c-d4',
          row: 4,
          column: 4,
          leftParent: { mode: 'CELL', cellId: 'c-a3' },
          content: { type: 'AGGREGATE', sourceId: 's1', fieldId: 110, aggregation: 'SUM' },
        },
      ],
    }

    const analysis = analyzeTemplateParents(template)
    expect(resolveParentLabels(template, 'left').B4).toBeNull()
    expect(analysis.byCellId.get('c-b4')?.left.mode).toBe('NONE')
    expect(analysis.byCellId.get('c-b4')?.left.appearsOnceIn).not.toEqual([])
  })

  it('marks AUTO text cell borrowing from right bound cell with autoSource = bound', () => {
    const template: ReportTemplate = {
      templateVersion: 1,
      rowCount: 4,
      columnCount: 4,
      sources: [{ id: 's1', name: '订单', datasetId: 1, filters: [] }],
      cells: [
        {
          id: 'c-a3',
          row: 3,
          column: 1,
          expand: 'DOWN',
          content: { type: 'GROUP', sourceId: 's1', fieldId: 105 },
        },
        {
          id: 'c-b4',
          row: 4,
          column: 2,
          content: { type: 'TEXT', text: '小计' },
        },
        {
          id: 'c-d4',
          row: 4,
          column: 4,
          leftParent: { mode: 'CELL', cellId: 'c-a3' },
          content: { type: 'AGGREGATE', sourceId: 's1', fieldId: 110, aggregation: 'SUM' },
        },
      ],
    }

    const analysis = analyzeTemplateParents(template)
    expect(resolveParentLabels(template, 'left').B4).toBe('A3')
    expect(analysis.byCellId.get('c-b4')?.left.autoSource).toBe('bound')
    expect(analysis.byCellId.get('c-b4')?.left.appearsOnceIn).toEqual([])
  })

  it('terminates safely on parent cycles, missing parent IDs and non-expanding explicit parents', () => {
    const template: ReportTemplate = {
      templateVersion: 1,
      rowCount: 3,
      columnCount: 3,
      sources: [{ id: 's1', name: '订单', datasetId: 1, filters: [] }],
      cells: [
        {
          id: 'c-a1',
          row: 1,
          column: 1,
          expand: 'DOWN',
          leftParent: { mode: 'CELL', cellId: 'c-b1' },
          content: { type: 'GROUP', sourceId: 's1', fieldId: 105 },
        },
        {
          id: 'c-b1',
          row: 1,
          column: 2,
          expand: 'DOWN',
          leftParent: { mode: 'CELL', cellId: 'c-a1' },
          content: { type: 'GROUP', sourceId: 's1', fieldId: 106 },
        },
        {
          id: 'c-a2',
          row: 2,
          column: 1,
          leftParent: { mode: 'CELL', cellId: 'missing-id' },
          content: { type: 'TEXT', text: '悬空父格' },
        },
        {
          id: 'c-b2',
          row: 2,
          column: 2,
          leftParent: { mode: 'CELL', cellId: 'c-a2' },
          content: { type: 'TEXT', text: '非扩展父格' },
        },
      ],
    }

    const analysis = analyzeTemplateParents(template)
    expect(resolveParentLabels(template, 'left').A1).toBe('B1')
    expect(resolveParentLabels(template, 'left').B1).toBe('A1')
    expect(resolveParentLabels(template, 'left').A2).toBeNull()
    expect(resolveParentLabels(template, 'left').B2).toBe('A2')
    // Non-expanding explicit parent stops anchor traversal cleanly
    expect(analysis.byCellId.get('c-b2')?.left.anchors).toEqual([])
  })
})

describe('report/parents.ts: along columns', () => {
  const bound = { sourceId: 's1', fieldId: 1 }
  const template: ReportTemplate = {
    templateVersion: 1,
    rowCount: 6,
    columnCount: 5,
    sources: [{ id: 's1', name: '订单', datasetId: 1, filters: [] }],
    cells: [
      { id: 'title', row: 1, column: 1, columnSpan: 5, content: { type: 'TEXT', text: '标题' } },
      { id: 'quarter', row: 2, column: 3, columnSpan: 2, expand: 'RIGHT', content: { type: 'GROUP', ...bound } },
      { id: 'order', row: 4, column: 1, expand: 'DOWN', content: { type: 'DETAIL', ...bound, sorts: [] } },
      { id: 'value', row: 4, column: 3, content: { type: 'VALUE', ...bound } },
      { id: 'group', row: 5, column: 3, expand: 'DOWN', content: { type: 'GROUP', ...bound } },
      { id: 'sum', row: 6, column: 3, content: { type: 'AGGREGATE', ...bound, aggregation: 'SUM' } },
      { id: 'note', row: 6, column: 4, content: { type: 'TEXT', text: '注' } },
    ],
  }
  const { byCellId, blocks, textOnceCellIds } = analyzeTemplateParents(template)
  const up = (id: string) => byCellId.get(id)!.up

  it('the span of a merged cell counts in the block, its position for the parent', () => {
    expect(blocks.up).toMatchObject([{ expander: { id: 'quarter' }, first: 3, last: 4 }])
    expect(blockLinesText('up', blocks.up[0])).toBe('C～D 列')
    expect(blockLinesText('left', { first: 3, last: 3 })).toBe('第 3 行')
    expect(up('sum').parent?.id).toBe('quarter')
  })

  it('says why a cell has no up parent', () => {
    expect(up('group')).toMatchObject({ parent: null, noParentReason: 'expands-across' })
    expect(up('value')).toMatchObject({ parent: null, noParentReason: 'value-under-detail' })
    expect(byCellId.get('quarter')!.left).toMatchObject({ parent: null, noParentReason: 'expands-across' })
    expect(up('sum').noParentReason).toBeUndefined()
  })

  it('a text in the block appears once, a merged title around the block does not count', () => {
    expect(up('note').appearsOnceIn.map((c) => c.id)).toEqual(['quarter'])
    expect([...textOnceCellIds]).toEqual(['note'])
    const narrow = { ...findCellById(template, 'title')!, columnSpan: 3 } // only a part of the block
    const cells = template.cells.map((c) => (c.id === 'title' ? narrow : c))
    expect(analyzeTemplateParents({ ...template, cells }).byCellId.get('title')!.up.appearsOnceIn).toHaveLength(1)
  })
})
