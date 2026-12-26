// Forward-compatibility checks for loaded ReportTemplate objects (架构 §3.7, #536).
import { describe, expect, it } from 'vitest'
import type { ReportTemplate } from '../../api/types'
import { inspectTemplateCompatibility } from '../compatibility'
import { canonicalizeTemplate, cloneTemplate } from '../gridModel'

const samples = import.meta.glob<{ template: ReportTemplate }>('../../../../docs/03-设计/report-samples/valid/*.json', {
  eager: true,
  import: 'default',
})

function sampleTemplate(name: string): ReportTemplate {
  const found = Object.entries(samples).find(([path]) => path.endsWith(`/${name}.json`))
  if (!found) throw new Error(`no sample ${name}`)
  return structuredClone(found[1].template)
}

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

  it('rejects unrecognized top-level fields (e.g. column widths, left to #567, or page settings)', () => {
    const template = { ...makeT1Template(), columnWidths: [], page: { orientation: 'LANDSCAPE' } }
    const res = inspectTemplateCompatibility(template)
    expect(res.supported).toBe(false)
    expect(res.reasons.some((r) => r.includes('columnWidths') && r.includes('page'))).toBe(true)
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
          filters: [{ fieldId: 102, operator: 'EQ', parameterId: 'p1', caseSensitive: true }],
        },
      ],
      cells: [
        { id: 'c-a1', row: 1, column: 1, content: { type: 'TEXT', text: '标题', parameterRefs: ['p1'] } },
      ],
    }
    const res = inspectTemplateCompatibility(template)
    expect(res.supported).toBe(false)
    expect(res.reasons.some((r) => r.includes('links'))).toBe(true)
    expect(res.reasons.some((r) => r.includes('caseSensitive'))).toBe(true)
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

  it('rejects multi-source templates (sources.length > 1, reserved for Sprint 3)', () => {
    const template = {
      templateVersion: 1,
      rowCount: 3,
      columnCount: 3,
      sources: [
        { id: 's1', name: '本月', datasetId: 1, filters: [] },
        { id: 's2', name: '上月', datasetId: 1, filters: [] },
      ],
      cells: [],
    }
    const res = inspectTemplateCompatibility(template)
    expect(res.supported).toBe(false)
    expect(res.reasons.some((r) => r.includes('2 个数据来源'))).toBe(true)
  })

  it('rejects non-scalar filter.values (e.g. a parameter reference among the values) while accepting scalar values', () => {
    const valid = {
      templateVersion: 1,
      rowCount: 2,
      columnCount: 2,
      sources: [
        {
          id: 's1',
          name: '订单',
          datasetId: 1,
          filters: [{ fieldId: 1, operator: 'IN', values: ['华东', 100, true] }],
        },
      ],
      cells: [],
    }
    expect(inspectTemplateCompatibility(valid)).toEqual({ supported: true, reasons: [] })

    const withParamRef = {
      templateVersion: 1,
      rowCount: 2,
      columnCount: 2,
      sources: [
        {
          id: 's1',
          name: '订单',
          datasetId: 1,
          filters: [{ fieldId: 1, operator: 'EQ', values: [{ parameterId: 'p1' }] }],
        },
      ],
      cells: [],
    }
    const resParam = inspectTemplateCompatibility(withParamRef)
    expect(resParam.supported).toBe(false)
    expect(resParam.reasons.some((r) => r.includes('筛选值'))).toBe(true)

    const withNonArrayValues = {
      templateVersion: 1,
      rowCount: 2,
      columnCount: 2,
      sources: [
        {
          id: 's1',
          name: '订单',
          datasetId: 1,
          filters: [{ fieldId: 1, operator: 'EQ', values: '华东' }],
        },
      ],
      cells: [],
    }
    expect(inspectTemplateCompatibility(withNonArrayValues).supported).toBe(false)
  })
})

describe('parameters, text parts, parameterId and dateOffset (#565)', () => {
  it.each(['t1-with-parameter', 'parameter-date-offset'])('accepts sample %s and writes it back unchanged', (name) => {
    const template = sampleTemplate(name)
    for (const cell of template.cells) delete cell.columnSpan // left to #567
    expect(inspectTemplateCompatibility(template)).toEqual({ supported: true, reasons: [] })
    const written = canonicalizeTemplate(cloneTemplate(template))
    const byId = (t: ReportTemplate) => ({ ...t, cells: [...t.cells].sort((a, b) => a.id.localeCompare(b.id)) })
    expect(byId(written)).toEqual(byId(template))
  })

  it('writes no empty parameters or parts', () => {
    const template: ReportTemplate = {
      templateVersion: 1,
      rowCount: 1,
      columnCount: 1,
      parameters: [],
      sources: [],
      cells: [{ id: 'c1', row: 1, column: 1, content: { type: 'TEXT', text: '标题', parts: [] } }],
    }
    expect(inspectTemplateCompatibility(template).supported).toBe(true)
    const written = canonicalizeTemplate(template)
    expect(written).not.toHaveProperty('parameters')
    expect(written.cells[0].content).toEqual({ type: 'TEXT', text: '标题' })
  })

  const parameter = { id: 'p1', name: '区域', type: 'SINGLE_SELECT', valueType: 'STRING', required: false }
  const withParameter = (patch: object) => ({
    ...makeT1Template(),
    parameters: [{ ...parameter, ...patch }],
  })
  const withFilter = (patch: object) => {
    const base = makeT1Template()
    return {
      ...base,
      parameters: [parameter],
      sources: [{ ...base.sources[0], filters: [{ fieldId: 104, operator: 'EQ', parameterId: 'p1', ...patch }] }],
    }
  }
  const withText = (content: object) => ({
    ...makeT1Template(),
    parameters: [parameter],
    cells: [{ id: 'c1', row: 1, column: 1, content: { type: 'TEXT', text: '', ...content } }],
  })

  it.each<[string, unknown, string]>([
    ['unknown parameter field', withParameter({ visibleTo: 'ADMIN' }), 'visibleTo'],
    ['unknown parameter type', withParameter({ type: 'NUMBER_RANGE' }), 'NUMBER_RANGE'],
    ['unknown value type', withParameter({ valueType: 'DATE' }), 'DATE'],
    ['non-boolean required', withParameter({ required: 'yes' }), '必填'],
    ['parameter without an ID', withParameter({ id: undefined }), '参数 #1结构'],
    ['unknown option source field', withParameter({ optionSource: { datasetId: 1, fieldId: 2, labelFieldId: 3 } }), 'labelFieldId'],
    ['malformed option source', withParameter({ optionSource: { sql: 'x' } }), '候选值来源'],
    ['options on a month', withParameter({ type: 'MONTH', valueType: undefined, optionSource: { datasetId: 1, fieldId: 2 } }), '日期类参数'],
    ['unknown default mode', withParameter({ defaultValue: { mode: 'FORMULA', value: 'x' } }), 'FORMULA'],
    ['unknown default field', withParameter({ defaultValue: { mode: 'FIXED', value: 'x', label: 'y' } }), 'label'],
    ['array default for a single value', withParameter({ defaultValue: { mode: 'FIXED', value: ['x'] } }), '默认值写法'],
    ['relative default for a select', withParameter({ defaultValue: { mode: 'RELATIVE', preset: 'TODAY' } }), 'TODAY'],
    [
      'unknown preset',
      withParameter({ type: 'MONTH', valueType: undefined, defaultValue: { mode: 'RELATIVE', preset: 'NEXT_MONTH' } }),
      'NEXT_MONTH',
    ],
    ['parameters that are not a list', { ...makeT1Template(), parameters: { p1: parameter } }, '参数列表'],
    [
      'more parameters than this version handles',
      { ...makeT1Template(), parameters: Array.from({ length: 11 }, (_, i) => ({ ...parameter, id: `p${i}` })) },
      '11 个参数',
    ],
    [
      'integer default that may have been rounded',
      withParameter({ valueType: 'INTEGER', defaultValue: { mode: 'FIXED', value: JSON.parse('9007199254740993') } }),
      '参数 #1的默认值包含超出安全范围',
    ],
    [
      'the same inside a multi select default',
      withParameter({ type: 'MULTI_SELECT', valueType: 'DECIMAL', defaultValue: { mode: 'FIXED', value: [1.5, -1e20] } }),
      '参数 #1的默认值包含超出安全范围',
    ],
    [
      'integer filter value that may have been rounded',
      withFilter({ parameterId: undefined, operator: 'IN', values: [1, JSON.parse('9007199254740993')] }),
      '来源 #1的筛选条件 #1包含超出安全范围',
    ],
    ['parameterId with values', withFilter({ values: ['华东'] }), '同时写了参数和筛选值'],
    ['non-string parameterId', withFilter({ parameterId: { id: 'p1' } }), '引用的参数'],
    ['unknown offset unit', withFilter({ dateOffset: { unit: 'WEEK', amount: -1 } }), 'WEEK'],
    ['unknown offset field', withFilter({ dateOffset: { unit: 'DAY', amount: -1, anchor: 'END' } }), 'anchor'],
    ['fractional offset', withFilter({ dateOffset: { unit: 'DAY', amount: 0.5 } }), '偏移量'],
    ['offset without parameter', withFilter({ parameterId: undefined, dateOffset: { unit: 'DAY', amount: 1 } }), '没有引用参数'],
    ['unknown part type', withText({ parts: [{ type: 'FIELD', fieldId: 1 }] }), 'FIELD'],
    ['unknown part field', withText({ parts: [{ type: 'PARAMETER', parameterId: 'p1', format: 'YYYY' }] }), 'format'],
    ['malformed literal', withText({ parts: [{ type: 'LITERAL' }] }), '文字分段 #1'],
    ['parts that are not a list', withText({ parts: 'x' }), '文字分段'],
    ['parts together with text', withText({ text: '标题', parts: [{ type: 'LITERAL', text: 'x' }] }), '同时写了文字'],
  ])('goes read-only on %s', (_name, template, reason) => {
    const res = inspectTemplateCompatibility(template)
    expect(res.supported).toBe(false)
    expect(res.reasons.join('\n')).toContain(reason)
  })

  it('stays editable with safe integers, fractions and digits in text', () => {
    const values = [Number.MAX_SAFE_INTEGER, -Number.MAX_SAFE_INTEGER, 12345678901234.12]
    expect(inspectTemplateCompatibility(withFilter({ parameterId: undefined, operator: 'IN', values })).supported).toBe(true)
    expect(
      inspectTemplateCompatibility(withParameter({ defaultValue: { mode: 'FIXED', value: '9007199254740993' } })).supported,
    ).toBe(true)
  })

  it.each(['t2-crosstab', 'manual-merge-and-styles'])('still goes read-only on sample %s (#567)', (name) => {
    expect(inspectTemplateCompatibility(sampleTemplate(name)).supported).toBe(false)
  })
})
