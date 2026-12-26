import { describe, expect, it } from 'vitest'
import type { DatasetField, ReportParameter, ReportTemplate } from '../../api/types'
import {
  addParameter,
  bindFilterToParameter,
  effectiveValueType,
  parameterOperators,
  parameterUsage,
  removeParameter,
  setTextCellContent,
  textContentFromParts,
  toParameterSummary,
  updateParameter,
  validateParameterName,
  validateTextParts,
} from '../parameterOps'
import { setTextCell, TEXT_HAS_PARAMETERS_MESSAGE } from '../gridModel'
import { formatCellSummary, setCellContentKind, updateSourceFilters, updateTextCellValue } from '../templateOps'

const field = (id: number, dataType: DatasetField['dataType'], displayName: string): DatasetField => ({
  id,
  columnName: `c${id}`,
  displayName,
  dataType,
  role: 'DIMENSION',
  ordinal: id,
  hidden: false,
})
const FIELDS = [field(102, 'DATE', '日期'), field(104, 'STRING', '区域'), field(108, 'INTEGER', '数量'), field(109, 'BOOLEAN', '有效'), field(110, 'DECIMAL', '金额'), field(103, 'DATETIME', '下单时间')]
const lookup = (id: number) => (id === 1 ? FIELDS : undefined)
const SEL = { row: 1, column: 1 }

const MONTH: ReportParameter = { id: 'p-month', name: '月份', type: 'MONTH', required: true }
const REGION: ReportParameter = {
  id: 'p-region',
  name: '区域',
  type: 'SINGLE_SELECT',
  valueType: 'STRING',
  optionSource: { datasetId: 1, fieldId: 104 },
  defaultValue: { mode: 'FIXED', value: '华东' },
}

function template(): ReportTemplate {
  return {
    templateVersion: 1,
    rowCount: 2,
    columnCount: 2,
    parameters: [MONTH, REGION],
    sources: [
      {
        id: 's1',
        name: '订单',
        datasetId: 1,
        filters: [
          { fieldId: 102, operator: 'GTE', parameterId: 'p-month', dateOffset: { unit: 'MONTH', amount: -1 } },
          { fieldId: 104, operator: 'EQ', parameterId: 'p-region' },
          { fieldId: 104, operator: 'NE', values: ['华南'] },
        ],
      },
    ],
    cells: [
      {
        id: 'c1',
        row: 1,
        column: 1,
        content: {
          type: 'TEXT',
          text: '',
          parts: [
            { type: 'PARAMETER', parameterId: 'p-region' },
            { type: 'LITERAL', text: ' ' },
            { type: 'PARAMETER', parameterId: 'p-month' },
            { type: 'LITERAL', text: ' 明细' },
          ],
        },
      },
      {
        id: 'c2',
        row: 2,
        column: 1,
        content: { type: 'TEXT', text: '', parts: [{ type: 'LITERAL', text: '截至 ' }, { type: 'PARAMETER', parameterId: 'p-month' }] },
      },
    ],
  }
}

describe('adding and naming', () => {
  it('adds with a free ID and name, up to 10', () => {
    let t = template()
    t.parameters = [{ id: 'p1', name: '参数2', type: 'MONTH' }]
    const first = addParameter(t, SEL)
    expect(first.template.parameters?.[1]).toEqual({
      id: 'p2',
      name: '参数1',
      type: 'SINGLE_SELECT',
      valueType: 'STRING',
      required: false,
    })
    t = first.template
    for (let i = 0; i < 8; i += 1) t = addParameter(t, SEL).template
    expect(t.parameters).toHaveLength(10)
    expect(new Set(t.parameters?.map((p) => p.id)).size).toBe(10)
    expect(addParameter(t, SEL).blockedReason).toContain('10')
  })

  it('checks names', () => {
    expect(validateParameterName('  ', [MONTH])).toContain('请输入')
    expect(validateParameterName(' 月份 ', [MONTH])).toContain('已存在')
    expect(validateParameterName('月份', [MONTH], 'p-month')).toBeNull()
    expect(validateParameterName('a\0', [])).toContain('NUL')
    expect(validateParameterName('😀'.repeat(64), [])).toBeNull()
    expect(validateParameterName('😀'.repeat(65), [])).toContain('64')
  })
})

describe('updateParameter', () => {
  it('takes the value type of the option field and drops a default of the old type', () => {
    const res = updateParameter(template(), 'p-region', { optionSource: { datasetId: 1, fieldId: 108 } }, SEL, lookup)
    expect(res.template.parameters?.[1]).toEqual({
      id: 'p-region',
      name: '区域',
      type: 'SINGLE_SELECT',
      valueType: 'INTEGER',
      optionSource: { datasetId: 1, fieldId: 108 },
    })
    // The string filter cannot take an integer: kept, and said.
    expect(res.template.sources[0].filters?.[1].parameterId).toBe('p-region')
    expect(res.notice).toContain('不符')
  })

  it('keeps the type and default when the options are switched off', () => {
    const res = updateParameter(template(), 'p-region', { optionSource: null }, SEL, lookup)
    expect(res.template.parameters?.[1]).toEqual({
      id: 'p-region',
      name: '区域',
      type: 'SINGLE_SELECT',
      valueType: 'STRING',
      defaultValue: { mode: 'FIXED', value: '华东' },
    })
    expect(res.notice).toBeUndefined()
  })

  it('writes nothing a date parameter must not have, and adjusts referring filters', () => {
    const toMonth = updateParameter(template(), 'p-region', { type: 'MONTH' }, SEL, lookup)
    expect(toMonth.template.parameters?.[1]).toEqual({ id: 'p-region', name: '区域', type: 'MONTH' })

    const toRange = updateParameter(template(), 'p-month', { type: 'DATE_RANGE' }, SEL, lookup)
    expect(toRange.template.sources[0].filters?.[0]).toEqual({
      fieldId: 102,
      operator: 'BETWEEN',
      parameterId: 'p-month',
      dateOffset: { unit: 'MONTH', amount: -1 },
    })
    expect(toRange.notice).toContain('已按新类型调整 1 条')

    const toMulti = updateParameter(template(), 'p-region', { type: 'MULTI_SELECT' }, SEL, lookup)
    expect(toMulti.template.sources[0].filters?.[1].operator).toBe('IN')
    expect(toMulti.template.parameters?.[1].optionSource).toEqual({ datasetId: 1, fieldId: 104 })
    expect(toMulti.template.parameters?.[1]).not.toHaveProperty('defaultValue')
  })

  it.each(['MONTH', 'DATE_RANGE'] as const)('an integer parameter turned into %s: filters on numbers stay and are reported', (type) => {
    const t = template()
    t.parameters = [{ id: 'p-qty', name: '数量', type: 'SINGLE_SELECT', valueType: 'INTEGER' }]
    t.sources[0].filters = [{ fieldId: 108, operator: 'GTE', parameterId: 'p-qty' }]
    const res = updateParameter(t, 'p-qty', { type }, SEL, lookup)
    expect(res.template.sources[0].filters).toEqual([{ fieldId: 108, operator: 'GTE', parameterId: 'p-qty' }])
    expect(res.notice).toBe('有 1 条引用「数量」的筛选条件与新类型不符，请在「数据来源」中修改')
  })

  it('a boolean parameter turned into a multi select loses its boolean options', () => {
    const t = template()
    t.parameters = [
      { id: 'p1', name: '有效', type: 'SINGLE_SELECT', valueType: 'BOOLEAN', optionSource: { datasetId: 1, fieldId: 109 } },
    ]
    expect(updateParameter(t, 'p1', { type: 'MULTI_SELECT' }, SEL, lookup).template.parameters?.[0]).toEqual({
      id: 'p1',
      name: '有效',
      type: 'MULTI_SELECT',
      valueType: 'STRING',
    })
  })

  it('refuses a duplicate name', () => {
    const t = template()
    const res = updateParameter(t, 'p-region', { name: '月份' }, SEL, lookup)
    expect(res.blockedReason).toContain('已存在')
    expect(res.template).toBe(t)
  })
})

describe('removeParameter', () => {
  it('leaves no reference behind: filters go, parts are taken out, a cell without parameters is plain text', () => {
    const t = template()
    expect(parameterUsage(t, 'p-month', lookup)).toEqual({ filters: ['订单 · 日期'], cells: ['A1', 'A2'] })
    const res = removeParameter(t, 'p-month', SEL)
    expect(JSON.stringify(res.template)).not.toContain('p-month')
    expect(res.template.parameters).toEqual([REGION])
    expect(res.template.sources[0].filters).toEqual(t.sources[0].filters?.slice(1))
    expect(res.template.cells[0].content).toEqual({
      type: 'TEXT',
      text: '',
      parts: [
        { type: 'PARAMETER', parameterId: 'p-region' },
        { type: 'LITERAL', text: '  明细' },
      ],
    })
    expect(res.template.cells[1].content).toEqual({ type: 'TEXT', text: '截至 ' })
    expect(res.notice).toContain('1 条')
    expect(res.notice).toContain('A1、A2')

    const last = removeParameter(res.template, 'p-region', SEL)
    expect(last.template).not.toHaveProperty('parameters')
  })
})

describe('filters with a parameter', () => {
  it.each<[ReportParameter, number, readonly string[]]>([
    [REGION, 104, ['EQ', 'NE', 'CONTAINS']],
    [REGION, 108, []],
    [{ ...REGION, valueType: 'INTEGER' }, 108, ['EQ', 'NE', 'GT', 'GTE', 'LT', 'LTE']],
    [{ ...REGION, type: 'MULTI_SELECT' }, 104, ['IN', 'NOT_IN']],
    [MONTH, 102, ['BETWEEN', 'GTE', 'LTE', 'GT', 'LT']],
    [MONTH, 104, []],
    [MONTH, 103, ['BETWEEN', 'GTE', 'LTE', 'GT', 'LT']],
    [{ ...MONTH, type: 'DATE_RANGE' }, 102, ['BETWEEN']],
    [{ ...MONTH, type: 'DATE_RANGE' }, 103, ['BETWEEN']],
    // Numeric fields have BETWEEN and comparisons too, but not with dates.
    [MONTH, 108, []],
    [MONTH, 110, []],
    [{ ...MONTH, type: 'DATE_RANGE' }, 108, []],
    [{ ...MONTH, type: 'DATE_RANGE' }, 110, []],
  ])('operators of %o on field %i', (param, fieldId, expected) => {
    expect(parameterOperators(param, FIELDS.find((f) => f.id === fieldId), lookup)).toEqual(expected)
  })

  it('binding drops values and an offset unit the parameter does not allow', () => {
    expect(
      bindFilterToParameter(
        { fieldId: 102, operator: 'EQ', values: ['2026-01-01'], dateOffset: { unit: 'DAY', amount: 1 } },
        MONTH,
        ['BETWEEN'],
      ),
    ).toEqual({ fieldId: 102, operator: 'BETWEEN', parameterId: 'p-month' })
  })

  it('updateSourceFilters keeps the reference and offset, without adding values', () => {
    const t = template()
    const res = updateSourceFilters(t, 's1', t.sources[0].filters ?? [], SEL)
    expect(res.template).toEqual(t)
  })
})

describe('summaries', () => {
  it('derives the value type from the option field when it is not written', () => {
    const p: ReportParameter = { id: 'p1', name: '数量', type: 'SINGLE_SELECT', optionSource: { datasetId: 1, fieldId: 108 } }
    expect(effectiveValueType(p, lookup)).toBe('INTEGER')
    expect(effectiveValueType(p)).toBe('STRING')
    expect(toParameterSummary(p, lookup)).toEqual({
      id: 'p1',
      name: '数量',
      type: 'SINGLE_SELECT',
      valueType: 'INTEGER',
      required: false,
      hasOptions: true,
    })
    expect(toParameterSummary(MONTH)).toEqual({ id: 'p-month', name: '月份', type: 'MONTH', required: true, hasOptions: false })
  })
})

describe('text cells with parameters', () => {
  it('shows parameter names, and plain text editing cannot throw the parts away', () => {
    const t = template()
    expect(formatCellSummary(t, t.cells[0])).toBe('{区域} {月份} 明细')
    for (const res of [setTextCell(t, SEL, 'x'), setTextCell(t, SEL, ''), updateTextCellValue(t, SEL, 'x')]) {
      expect(res.blockedReason).toBe(TEXT_HAS_PARAMETERS_MESSAGE)
      expect(res.template).toBe(t)
    }
    expect(setCellContentKind(t, SEL, 'TEXT').template).toEqual(t)
  })

  it('joins literals and limits them', () => {
    expect(textContentFromParts([])).toEqual({ type: 'TEXT', text: '' })
    expect(validateTextParts([{ type: 'LITERAL', text: '😀'.repeat(600) }, { type: 'LITERAL', text: 'x'.repeat(400) }])).toBeNull()
    expect(validateTextParts([{ type: 'LITERAL', text: '😀'.repeat(600) }, { type: 'LITERAL', text: 'x'.repeat(401) }])).toContain('1000')
    expect(validateTextParts(Array.from({ length: 51 }, () => ({ type: 'PARAMETER' as const, parameterId: 'p' })))).toContain('50')
    const res = setTextCellContent(template(), SEL, { type: 'TEXT', text: '', parts: [{ type: 'LITERAL', text: 'a\0' }] })
    expect(res.blockedReason).toContain('NUL')
  })
})
