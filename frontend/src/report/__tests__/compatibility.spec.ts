// Forward-compatibility checks for loaded ReportTemplate objects (架构 §3.7, #536).
import { describe, expect, it } from 'vitest'
import type { ReportTemplate } from '../../api/types'
import { inspectTemplateCompatibility } from '../compatibility'

function makeT1Template(): ReportTemplate {
  return {
    templateVersion: 1,
    rowCount: 5,
    columnCount: 5,
    sources: [
      {
        id: 's1',
        name: '订单',
        datasetId: 1,
        filters: [
          { fieldId: 102, operator: 'BETWEEN', values: ['2026-06-01', '2026-06-30'] },
          { fieldId: 104, operator: 'EQ', values: ['华东'] },
        ],
      },
    ],
    cells: [
      { id: 'c-a1', row: 1, column: 1, content: { type: 'TEXT', text: '订单明细' } },
      {
        id: 'c-a3',
        row: 3,
        column: 1,
        expand: 'DOWN',
        content: { type: 'GROUP', sourceId: 's1', fieldId: 105, timeGrain: 'MONTH', direction: 'ASC' },
      },
      {
        id: 'c-b3',
        row: 3,
        column: 2,
        expand: 'DOWN',
        leftParent: { mode: 'AUTO' },
        content: {
          type: 'DETAIL',
          sourceId: 's1',
          fieldId: 101,
          sorts: [{ fieldId: 102, direction: 'DESC' }],
        },
      },
      {
        id: 'c-c3',
        row: 3,
        column: 3,
        content: { type: 'VALUE', sourceId: 's1', fieldId: 102 },
      },
      {
        id: 'c-d4',
        row: 4,
        column: 4,
        leftParent: { mode: 'CELL', cellId: 'c-a3' },
        content: { type: 'AGGREGATE', sourceId: 's1', fieldId: 110, aggregation: 'SUM' },
      },
      {
        id: 'c-a5',
        row: 5,
        column: 1,
        leftParent: { mode: 'NONE' },
        content: { type: 'TEXT', text: '总计' },
      },
    ],
  }
}

describe('inspectTemplateCompatibility (架构 §3.7)', () => {
  it('accepts an empty v1 template', () => {
    const res = inspectTemplateCompatibility({
      templateVersion: 1,
      rowCount: 4,
      columnCount: 4,
      sources: [],
      cells: [],
    })
    expect(res).toEqual({ supported: true, reasons: [] })
  })

  it('accepts a full v1 template covering all 5 content types, filters, sorts and leftParents', () => {
    const res = inspectTemplateCompatibility(makeT1Template())
    expect(res).toEqual({ supported: true, reasons: [] })
  })

  it('rejects unsupported templateVersion (e.g. backend upgraded to v2)', () => {
    const template = { ...makeT1Template(), templateVersion: 2 }
    const res = inspectTemplateCompatibility(template)
    expect(res.supported).toBe(false)
    expect(res.reasons.some((r) => r.includes('templateVersion = 2'))).toBe(true)
  })

  it('rejects unrecognized top-level fields (e.g. future parameters or page settings)', () => {
    const template = { ...makeT1Template(), parameters: [], page: { orientation: 'LANDSCAPE' } }
    const res = inspectTemplateCompatibility(template)
    expect(res.supported).toBe(false)
    expect(res.reasons.some((r) => r.includes('parameters') && r.includes('page'))).toBe(true)
  })

  it('rejects unrecognized cell content type (e.g. future FORMULA)', () => {
    const base = makeT1Template()
    const template = {
      ...base,
      cells: [
        ...base.cells,
        { id: 'c-f3', row: 3, column: 6, content: { type: 'FORMULA', expression: 'C3 / D3' } },
      ],
    }
    const res = inspectTemplateCompatibility(template)
    expect(res.supported).toBe(false)
    expect(res.reasons.some((r) => r.includes('FORMULA'))).toBe(true)
  })

  it('rejects future cell properties (expand: RIGHT, upParent, rowSpan, style)', () => {
    const base = makeT1Template()
    const template = {
      ...base,
      cells: [
        {
          id: 'c-c2',
          row: 2,
          column: 3,
          expand: 'RIGHT',
          upParent: { mode: 'NONE' },
          rowSpan: 2,
          content: { type: 'GROUP', sourceId: 's1', fieldId: 102, timeGrain: 'QUARTER' },
        },
      ],
    }
    const res = inspectTemplateCompatibility(template)
    expect(res.supported).toBe(false)
    expect(res.reasons.some((r) => r.includes('upParent') && r.includes('rowSpan'))).toBe(true)
    expect(res.reasons.some((r) => r.includes('RIGHT'))).toBe(true)
  })

  it('rejects future source / filter / content extra fields', () => {
    const base = makeT1Template()
    const template = {
      ...base,
      sources: [
        {
          ...base.sources[0],
          links: [{ fieldId: 104, cellId: 'c-a3' }],
          filters: [{ fieldId: 102, operator: 'EQ', parameterId: 'p1' }],
        },
      ],
      cells: [
        { id: 'c-a1', row: 1, column: 1, content: { type: 'TEXT', text: '标题', parameterRefs: ['p1'] } },
      ],
    }
    const res = inspectTemplateCompatibility(template)
    expect(res.supported).toBe(false)
    expect(res.reasons.some((r) => r.includes('links'))).toBe(true)
    expect(res.reasons.some((r) => r.includes('parameterId'))).toBe(true)
    expect(res.reasons.some((r) => r.includes('parameterRefs'))).toBe(true)
  })

  it('rejects unknown enum values (aggregation, leftParent.mode, operator)', () => {
    const template = {
      templateVersion: 1,
      rowCount: 3,
      columnCount: 3,
      sources: [{ id: 's1', name: '订单', datasetId: 1, filters: [{ fieldId: 1, operator: 'REGEX' }] }],
      cells: [
        {
          id: 'c-1',
          row: 1,
          column: 1,
          leftParent: { mode: 'FORMULA' },
          content: { type: 'AGGREGATE', sourceId: 's1', fieldId: 1, aggregation: 'MEDIAN' },
        },
      ],
    }
    const res = inspectTemplateCompatibility(template)
    expect(res.supported).toBe(false)
    expect(res.reasons.some((r) => r.includes('REGEX'))).toBe(true)
    expect(res.reasons.some((r) => r.includes('FORMULA'))).toBe(true)
    expect(res.reasons.some((r) => r.includes('MEDIAN'))).toBe(true)
  })
})
