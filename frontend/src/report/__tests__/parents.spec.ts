// Verifies `report/parents.ts` against every valid contract sample in
// `docs/03-设计/report-samples/valid/*.json` (架构 §3.7, CR-008 §3.4), plus edge cases
// (text-appears-once detection, parent cycles, non-expanding parents, right-bound text rule).
import { describe, expect, it } from 'vitest'
import type { ReportTemplate } from '../../api/types'
import { analyzeTemplateParents, resolveLeftParentLabels } from '../parents'

interface ValidSampleFile {
  description: string
  availableFrom?: number
  expect: {
    leftParents: Record<string, string | null>
    once?: Record<string, string>
  }
  template: ReportTemplate
}

// #557 placeholder: only verify samples implemented up to Sprint 1 until #567 adds `upParent` support.
const IMPLEMENTED_SPRINT = 1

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
    expect(names.length).toBeGreaterThanOrEqual(7)
    expect(names).toContain('t1-group-detail-subtotal.json')
    expect(names).toContain('t1-text-once.json')
    expect(names).toContain('text-follows-right-block.json')
  })

  for (const [filename, sample] of sampleEntries) {
    it(`matches expect.leftParents for ${filename}`, () => {
      const actual = resolveLeftParentLabels(sample.template)
      expect(actual).toEqual(sample.expect.leftParents)

      // Cross-check text-appears-once detection against sample `expect.once`
      const analysis = analyzeTemplateParents(sample.template)
      const expectedOnceCoords = Object.keys(sample.expect.once ?? {}).sort()
      const actualOnceCoords = [...analysis.textOnceCellIds]
        .map((id) => {
          const info = analysis.byCellId.get(id)!
          return `${String.fromCharCode(64 + info.cell.column)}${info.cell.row}`
        })
        .sort()
      expect(actualOnceCoords).toEqual(expectedOnceCoords)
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
    expect(analysis.leftParentLabelsByCoord).toEqual({
      B3: null,
      A4: null,
      C4: 'B3',
    })
    // A4 is inside B3's block (rows 3..4) with no anchors -> flagged as textAppearsOnce
    expect(analysis.byCellId.get('c-a4')?.textAppearsOnce).toBe(true)
    expect(analysis.byCellId.get('c-a4')?.autoSource).toBe('none')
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
    expect(analysis.leftParentLabelsByCoord.B4).toBeNull()
    expect(analysis.byCellId.get('c-b4')?.mode).toBe('NONE')
    expect(analysis.byCellId.get('c-b4')?.textAppearsOnce).toBe(true)
  })

  it('marks AUTO text cell borrowing from right bound cell with autoSource = right-bound', () => {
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
    expect(analysis.leftParentLabelsByCoord.B4).toBe('A3')
    expect(analysis.byCellId.get('c-b4')?.autoSource).toBe('right-bound')
    expect(analysis.byCellId.get('c-b4')?.textAppearsOnce).toBe(false)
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
    expect(analysis.leftParentLabelsByCoord.A1).toBe('B1')
    expect(analysis.leftParentLabelsByCoord.B1).toBe('A1')
    expect(analysis.leftParentLabelsByCoord.A2).toBeNull()
    expect(analysis.leftParentLabelsByCoord.B2).toBe('A2')
    // Non-expanding explicit parent stops anchor traversal cleanly
    expect(analysis.byCellId.get('c-b2')?.anchors).toEqual([])
  })
})
