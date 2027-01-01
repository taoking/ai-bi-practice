// Forward-compatibility checks for loaded ReportTemplate objects (架构 §3.7, #536).
import { describe, expect, it } from 'vitest'
import type { ReportFormulaContent, ReportPageSettings, ReportTemplate } from '../../api/types'
import { inspectTemplateCompatibility } from '../compatibility'
import { canonicalizeTemplate, cloneTemplate } from '../gridModel'

const samples = import.meta.glob<{ requires?: string[]; template: ReportTemplate }>(
  '../../../../docs/03-设计/report-samples/valid/*.json',
  { eager: true, import: 'default' },
)

const invalidSamples = import.meta.glob<{ expect: { reason: string }; template: ReportTemplate }>(
  '../../../../docs/03-设计/report-samples/invalid/page-*.json',
  { eager: true, import: 'default' },
)

/** Values of `requires` in the samples the designer can edit. */
const EDITABLE_FEATURES: ReadonlySet<string> = new Set(['LINKS', 'FORMULA', 'PAGE', 'STYLE', 'CONDITION'])

function sampleNames(editable: boolean): string[] {
  return Object.entries(samples)
    .filter(([, sample]) => (sample.requires ?? []).every((feature) => EDITABLE_FEATURES.has(feature)) === editable)
    .map(([path]) => path.split('/').pop()!.replace('.json', ''))
}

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

  it('rejects unrecognized top-level fields (e.g. conditional formats)', () => {
    const res = inspectTemplateCompatibility({ ...makeT1Template(), conditionalFormats: [] })
    expect(res.supported).toBe(false)
    expect(res.reasons.some((r) => r.includes('conditionalFormats'))).toBe(true)
  })

  it('rejects unrecognized cell content type (e.g. a future PIVOT)', () => {
    const base = makeT1Template()
    const template = {
      ...base,
      cells: [
        ...base.cells,
        { id: 'c-f3', row: 3, column: 6, content: { type: 'PIVOT', expression: 'C3 / D3' } },
      ],
    }
    const res = inspectTemplateCompatibility(template)
    expect(res.supported).toBe(false)
    expect(res.reasons.some((r) => r.includes('PIVOT'))).toBe(true)
  })

  it('rejects future source / filter / content extra fields', () => {
    const base = makeT1Template()
    const template = {
      ...base,
      sources: [
        {
          ...base.sources[0],
          joins: [{ fieldId: 104, cellId: 'c-a3' }],
          filters: [{ fieldId: 102, operator: 'EQ', parameterId: 'p1', caseSensitive: true }],
        },
      ],
      cells: [
        { id: 'c-a1', row: 1, column: 1, content: { type: 'TEXT', text: '标题', parameterRefs: ['p1'] } },
      ],
    }
    const res = inspectTemplateCompatibility(template)
    expect(res.supported).toBe(false)
    expect(res.reasons.some((r) => r.includes('joins'))).toBe(true)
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

  it('accepts 10 sources with links, rejects more, and links it does not understand (#592)', () => {
    const base = makeT1Template()
    const source = (n: number) => ({ id: `s${n}`, name: `来源 ${n}`, datasetId: 1 })
    const withSources = (count: number, links?: unknown) => ({
      ...base,
      sources: [base.sources[0], ...Array.from({ length: count - 1 }, (_, i) => ({ ...source(i + 2), ...(links ? { links } : {}) }))],
    })
    const link = { fieldId: 105, cellId: 'c-a3' }
    expect(inspectTemplateCompatibility(withSources(10, [link])).supported).toBe(true)
    expect(inspectTemplateCompatibility(withSources(11)).reasons).toEqual(['模板包含 11 个数据来源（当前版本最多支持 10 个）'])
    expect(inspectTemplateCompatibility(withSources(2, 'c-a3')).supported).toBe(false)
    expect(inspectTemplateCompatibility(withSources(2, ['c-a3'])).supported).toBe(false)
    expect(inspectTemplateCompatibility(withSources(2, [{ fieldId: '105', cellId: 'c-a3' }])).supported).toBe(false)
    expect(inspectTemplateCompatibility(withSources(2, [{ ...link, match: 'LOOSE' }])).reasons).toEqual([
      '来源 #2的来源关联 #1包含未识别字段：match',
    ])
    expect(inspectTemplateCompatibility(withSources(2, Array.from({ length: 21 }, () => link))).supported).toBe(false)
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

describe('several sources, links and formulas (#587)', () => {
  it('opens the samples with several sources and formulas for editing', () => {
    expect(sampleNames(true)).toContain('t3-multi-source')
    expect(sampleNames(true)).toContain('t4-monthly-page')
  })

  it.each([
    ['a field this version does not know', { expression: '{c-c3} * 2', format: 'x' }, '公式内容包含未识别字段：format'],
    ['a formula that is no text', { expression: { op: '+' } }, '公式无法识别'],
    ['no formula', {}, '公式无法识别'],
  ])('opens a formula cell with %s read-only (#593)', (_, content, reason) => {
    const template = sampleTemplate('t4-monthly-page')
    const cell = template.cells.find((c) => c.content.type === 'FORMULA')!
    cell.content = { type: 'FORMULA', ...content } as unknown as ReportFormulaContent
    const res = inspectTemplateCompatibility(template)
    expect(res.supported).toBe(false)
    expect(res.reasons).toHaveLength(1)
    expect(res.reasons[0]).toContain(reason)
  })

  it('a function this version does not know does not lock the report: the text is kept as it is (#593)', () => {
    const template = sampleTemplate('t4-monthly-page')
    const cell = template.cells.find((c) => c.content.type === 'FORMULA')!
    cell.content = { type: 'FORMULA', expression: 'MEDIAN({c-b3})' }
    expect(inspectTemplateCompatibility(template)).toEqual({ supported: true, reasons: [] })
  })
})

it('includes the style samples among editable templates (#612)', () => {
  expect(sampleNames(true)).toEqual(expect.arrayContaining(['style-fonts-fill-borders', 'style-crosstab-every-copy']))
})

it('all samples can be edited', () => {
  expect(sampleNames(false)).toEqual([])
})

describe('conditional formats (#671)', () => {
  const condition = { operator: 'GT', values: [0], style: { color: '#C00000' } }
  const withConditions = (conditions: unknown) => {
    const template = makeT1Template()
    return { ...template, cells: [{ ...template.cells[0], conditions }] }
  }

  it.each<[string, unknown, string]>([
    ['no list', {}, '条件格式结构'],
    ['more than five', Array(6).fill(condition), '6 条条件格式'],
    ['no condition', [null], '条件 #1结构'],
    ['no style', [{ operator: 'IS_EMPTY' }], '条件 #1结构'],
    ['an unknown field', [condition, { ...condition, cellId: 'c-a1' }], '格子 #1的条件 #2包含未识别字段：cellId'],
    ['an unknown comparison', [{ ...condition, operator: 'STARTS_WITH' }], 'STARTS_WITH'],
    ['values that are no list', [{ ...condition, values: 1 }], '条件值写法'],
    ['a boolean value', [{ ...condition, values: [true] }], '条件值写法'],
    ['an unknown effect', [{ ...condition, style: { italic: true } }], 'italic'],
    ['bold off', [{ ...condition, style: { bold: false } }], '加粗'],
    ['a color by name', [{ ...condition, style: { color: 'red' } }], '字色'],
    ['a fill that is no color', [{ ...condition, style: { backgroundColor: 'url(x)' } }], '底色'],
    [
      'an integer that may have been rounded',
      [{ ...condition, operator: 'BETWEEN', values: [0, JSON.parse('9007199254740993')] }],
      '格子 #1的条件 #1包含超出安全范围（±9007199254740991）的整数',
    ],
  ])('goes read-only on %s', (_name, conditions, reason) => {
    const { supported, reasons } = inspectTemplateCompatibility(withConditions(conditions))
    expect(supported).toBe(false)
    expect(reasons.join('\n')).toContain(reason)
  })

  it('stays editable with safe integers, decimals, long digits in a text, and none', () => {
    const values = [Number.MAX_SAFE_INTEGER, -Number.MAX_SAFE_INTEGER, 1234567.12345678, '9007199254740993']
    const conditions = values.map((v) => ({ ...condition, operator: 'EQ', values: [v] }))
    expect(inspectTemplateCompatibility(withConditions(conditions)).reasons).toEqual([])
    expect(inspectTemplateCompatibility(withConditions([])).reasons).toEqual([])
  })
})

describe('page settings (#611)', () => {
  const withPage = (page: unknown) => ({ ...makeT1Template(), page })

  it('has samples that can be edited', () => {
    expect(sampleNames(true)).toEqual(
      expect.arrayContaining(['page-header-below-title', 'page-header-of-second-block', 'page-auto-header-crosstab']),
    )
  })

  it('opens the invalid samples read-only when their page settings are none it knows, and only then', () => {
    const readonly = Object.values(invalidSamples).filter((s) => !inspectTemplateCompatibility(s.template).supported)
    expect(Object.keys(invalidSamples)).toHaveLength(15)
    expect(readonly).toHaveLength(11)
    for (const sample of Object.values(invalidSamples)) {
      expect(readonly.includes(sample), sample.expect.reason).toBe(sample.expect.reason === 'INVALID_STRUCTURE')
    }
  })

  const margins = { top: 10, right: 10, bottom: 15, left: 10 }
  it.each<[string, unknown, string]>([
    ['page settings that are no object', 'A4', '页面设置结构'],
    ['an unknown field', { pageNumbers: false }, 'pageNumbers'],
    ['an unknown paper', { paper: 'B5' }, '不支持的纸张：B5'],
    ['an unknown orientation', { orientation: 'AUTO' }, '不支持的方向：AUTO'],
    ['margins that are no object', { margins: 10 }, '页边距结构'],
    ['an unknown margin', { margins: { ...margins, gutter: 5 } }, 'gutter'],
    ['a missing margin', { margins: { ...margins, left: undefined } }, '缺少一边'],
    ['a margin that is too small', { margins: { ...margins, bottom: 9 } }, '不支持的值'],
    ['a margin that is too large', { margins: { ...margins, top: 51 } }, '不支持的值'],
    ['a fractional margin', { margins: { ...margins, top: 10.5 } }, '不支持的值'],
    ['header rows that are no object', { headerRows: [1, 2] }, '重复表头行结构'],
    ['an unknown field of the header rows', { headerRows: { mode: 'NONE', columns: 1 } }, 'columns'],
    ['an unknown way to repeat', { headerRows: { mode: 'FIRST' } }, '重复表头方式：FIRST'],
    ['row numbers with AUTO', { headerRows: { mode: 'AUTO', from: 1 } }, 'AUTO 写了行号'],
    ['row numbers that are missing', { headerRows: { mode: 'ROWS', from: 1 } }, '行号无法识别'],
    ['row 0', { headerRows: { mode: 'ROWS', from: 0, to: 1 } }, '行号无法识别'],
    ['a row after the last possible one', { headerRows: { mode: 'ROWS', from: 200, to: 201 } }, '行号无法识别'],
    ['the wrong way round', { headerRows: { mode: 'ROWS', from: 2, to: 1 } }, '行号无法识别'],
    ['11 rows', { headerRows: { mode: 'ROWS', from: 1, to: 11 } }, '行号无法识别'],
  ])('goes read-only on %s', (_name, page, reason) => {
    const res = inspectTemplateCompatibility(withPage(page))
    expect(res.supported).toBe(false)
    expect(res.reasons).toHaveLength(1)
    expect(res.reasons[0]).toContain(reason)
  })

  it.each<[string, ReportPageSettings]>([
    ['the smallest margins', { margins: { top: 5, right: 5, bottom: 10, left: 5 } }],
    ['the largest margins', { margins: { top: 50, right: 50, bottom: 50, left: 50 } }],
    ['10 rows', { headerRows: { mode: 'ROWS', from: 191, to: 200 } }],
  ])('stays editable with %s', (_name, page) => {
    expect(inspectTemplateCompatibility(withPage(page))).toEqual({ supported: true, reasons: [] })
  })

  it('writes nothing that only says the default way to repeat, but defaults written down stay', () => {
    const base = makeT1Template()
    expect(canonicalizeTemplate({ ...base, page: {} })).not.toHaveProperty('page')
    expect(canonicalizeTemplate({ ...base, page: { headerRows: { mode: 'AUTO' } } })).not.toHaveProperty('page')
    expect(canonicalizeTemplate({ ...base, page: { paper: 'A4', headerRows: { mode: 'AUTO' } } }).page).toEqual({ paper: 'A4' })
  })
})

describe('parameters, text parts, parameterId and dateOffset (#565)', () => {
  it.each(sampleNames(true))('accepts sample %s and writes it back unchanged', (name) => {
    const template = sampleTemplate(name)
    expect(inspectTemplateCompatibility(template)).toEqual({ supported: true, reasons: [] })
    const written = canonicalizeTemplate(cloneTemplate(template))
    const byId = (t: ReportTemplate) => ({ ...t, cells: [...t.cells].sort((a, b) => a.id.localeCompare(b.id)) })
    expect(byId(written)).toEqual(byId(withoutEmptyConditions(template)))
  })

  /** One sample has them; the backend never returns them. */
  function withoutEmptyConditions(template: ReportTemplate): ReportTemplate {
    const text = JSON.stringify(template).replaceAll(',"values":[],"style"', ',"style"').replaceAll('"conditions":[],', '')
    return JSON.parse(text.replaceAll(',"conditions":[]', '')) as ReportTemplate
  }

  it('writes links in the order of their cells, and none at all into a template that has none (#592)', () => {
    const template = sampleTemplate('links-two-levels-unmatched')
    template.sources[0].links = []
    template.sources[1].links!.reverse()
    const written = canonicalizeTemplate(template)
    expect(written.sources[0]).not.toHaveProperty('links')
    expect(written.sources[1].links!.map((l) => l.cellId)).toEqual(['c-a2', 'c-b2'])
    expect(JSON.stringify(canonicalizeTemplate(sampleTemplate('t1-group-detail-subtotal')))).not.toContain('links')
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
})

describe('widths, spans, up parents, styles and expanding right (#567)', () => {
  const withCell = (patch: object) => {
    const base = makeT1Template()
    return { ...base, cells: [{ ...base.cells[0], ...patch }] }
  }

  it.each<[string, unknown, string]>([
    ['widths that are not a list', { ...makeT1Template(), columnWidths: { 1: 100 } }, '列宽列表'],
    ['malformed width', { ...makeT1Template(), columnWidths: [100] }, '列宽 #1结构'],
    ['unknown width field', { ...makeT1Template(), columnWidths: [{ column: 1, width: 100, unit: 'cm' }] }, 'unit'],
    ['width out of range', { ...makeT1Template(), columnWidths: [{ column: 1, width: 900 }] }, '900'],
    ['malformed column', { ...makeT1Template(), columnWidths: [{ column: 'A', width: 90 }] }, '列号'],
    ['unknown expansion', withCell({ expand: 'BOTH' }), 'BOTH'],
    ['unknown up parent mode', withCell({ upParent: { mode: 'NEAREST' } }), '不支持的上父格模式：NEAREST'],
    ['unknown up parent field', withCell({ upParent: { mode: 'NONE', offset: 1 } }), 'offset'],
    ['malformed up parent', withCell({ upParent: 'c-a3' }), '上父格结构'],
    ['malformed row span', withCell({ rowSpan: 0 }), '合并行数'],
    ['malformed column span', withCell({ columnSpan: '2' }), '合并列数'],
    ['unknown style field', withCell({ style: { underline: true } }), 'underline'],
    ['bad bold', withCell({ style: { bold: 1 } }), '字体'],
    ['bad italic', withCell({ style: { italic: 'false' } }), '字体'],
    ['bad size', withCell({ style: { fontSize: 6.5 } }), '字号'],
    ['large size', withCell({ style: { fontSize: 73 } }), '字号'],
    ['small size', withCell({ style: { fontSize: 5 } }), '字号'],
    ['bad color', withCell({ style: { color: 'red' } }), '字色'],
    ['bad fill', withCell({ style: { backgroundColor: '#abcdefaa' } }), '底色'],
    ['bad borders', withCell({ style: { borders: [] } }), '边框'],
    ['unknown side', withCell({ style: { borders: { diagonal: {} } } }), 'diagonal'],
    ['unknown border', withCell({ style: { borders: { right: { style: 'DOUBLE' } } } }), '边框'],
    ['unknown line key', withCell({ style: { borders: { top: { style: 'THIN', dash: true } } } }), 'dash'],
    ['bad line color', withCell({ style: { borders: { bottom: { style: 'THICK', color: '#abc' } } } }), '边框'],
    ['malformed style', withCell({ style: 'bold' }), '样式结构'],
    ['unknown alignment', withCell({ style: { align: 'JUSTIFY' } }), 'JUSTIFY'],
    ['malformed number format', withCell({ style: { numberFormat: '0.0%' } }), '数字格式结构'],
    ['unknown number format', withCell({ style: { numberFormat: { type: 'CURRENCY' } } }), 'CURRENCY'],
    ['unknown number format field', withCell({ style: { numberFormat: { type: 'DECIMAL', prefix: '¥' } } }), 'prefix'],
    ['too many decimals', withCell({ style: { numberFormat: { type: 'DECIMAL', decimals: 9 } } }), '小数位数：9'],
    ['decimals of an integer', withCell({ style: { numberFormat: { type: 'INTEGER', decimals: 0 } } }), 'INTEGER'],
    ['malformed grouping', withCell({ style: { numberFormat: { type: 'DECIMAL', grouping: 'yes' } } }), '千分位'],
  ])('goes read-only on %s', (_name, template, reason) => {
    const res = inspectTemplateCompatibility(template)
    expect(res.supported).toBe(false)
    expect(res.reasons.join('\n')).toContain(reason)
  })

  it('writes nothing that only says the default', () => {
    const base = makeT1Template()
    const [cell] = base.cells
    const template: ReportTemplate = {
      ...base,
      columnWidths: [],
      cells: [
        { ...cell, rowSpan: 1, columnSpan: 1, upParent: { mode: 'AUTO' }, style: { numberFormat: { type: 'AUTO' } } },
      ],
    }
    expect(inspectTemplateCompatibility(template)).toEqual({ supported: true, reasons: [] })
    expect(canonicalizeTemplate(template)).toEqual({ ...base, cells: [cell] })
  })
})
