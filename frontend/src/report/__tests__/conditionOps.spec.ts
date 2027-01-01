// Conditional formats in the designer (#671; PRD US-96, openapi.yaml `ReportCondition`).
import { describe, expect, it } from 'vitest'
import fixture from '../../../../docs/03-设计/report-samples/dataset-fixture.json'
import type { DatasetField, ReportCell, ReportCellContent, ReportCondition, ReportTemplate } from '../../api/types'
import { copyCells, pasteCells } from '../clipboardOps'
import {
  conditionCellType,
  conditionErrors,
  conditionMisfit,
  conditionNumberError,
  conditionPlace,
  conditionSets,
  describeCondition,
  kindOf,
  kindsFor,
  misfitCellIds,
  setConditions,
  unfinishedCondition,
  withComparison,
  withEffect,
  withValue,
} from '../conditionOps'
import {
  canonicalizeTemplate,
  clearCell,
  deleteColumn,
  deleteRow,
  insertColumnLeft,
  insertRowAbove,
  setTextCell,
  snapshotReportDraft,
} from '../gridModel'
import { cellsClearedByMerge, mergeCells, splitCells } from '../mergeOps'
import { setCellContentKind, updateBoundCellField, updateFormula } from '../templateOps'

const samples = import.meta.glob<{ expect: { reason: string; cellId: string; path: string }; template: ReportTemplate }>(
  '../../../../docs/03-设计/report-samples/invalid/condition-*.json',
  { eager: true, import: 'default' },
)
const fields = (id: number) =>
  (fixture.datasets as unknown as { id: number; fields: DatasetField[] }[]).find((d) => d.id === id)?.fields

const red = { color: '#C00000' }
const below: ReportCondition = { operator: 'LT', values: [0], style: red }
const soldOut: ReportCondition = { operator: 'EQ', values: ['缺货'], style: { backgroundColor: '#FFEB9C', bold: true } }

function cell(id: string, row: number, column: number, more: Partial<ReportCell> = {}): ReportCell {
  return { id, row, column, content: { type: 'TEXT', text: id }, ...more }
}
const sum: ReportCellContent = { type: 'AGGREGATE', sourceId: 's1', fieldId: 110, aggregation: 'SUM' }
function make(...cells: ReportCell[]): ReportTemplate {
  return {
    templateVersion: 1, rowCount: 5, columnCount: 5, cells,
    sources: [{ id: 's1', name: '订单', datasetId: 1, filters: [] }],
  }
}
const conditionsAt = (t: ReportTemplate, row: number, column: number) =>
  t.cells.find((c) => c.row === row && c.column === column)?.conditions

describe('which cells can have which', () => {
  it.each<[string, ReportCellContent]>([
    ['text', { type: 'TEXT', text: '' }],
    ['formula', { type: 'FORMULA', expression: '1' }],
    ['number', sum],
    ['number', { ...sum, fieldId: 102, aggregation: 'COUNT' } as ReportCellContent],
    ['date', { ...sum, fieldId: 102, aggregation: 'MAX' } as ReportCellContent],
    ['date', { type: 'GROUP', sourceId: 's1', fieldId: 102, timeGrain: 'MONTH' }],
    ['date', { type: 'VALUE', sourceId: 's1', fieldId: 102 }],
    ['text', { type: 'GROUP', sourceId: 's1', fieldId: 105 }],
    ['number', { type: 'VALUE', sourceId: 's1', fieldId: 110 }],
    ['unknown', { type: 'VALUE', sourceId: 's1', fieldId: 99999 }],
    ['unknown', { type: 'VALUE', sourceId: 'gone', fieldId: 110 }],
  ])('%s: %j', (type, content) => {
    expect(conditionCellType(make(), cell('a', 1, 1, { content }), fields)).toBe(type)
  })

  it('a boolean field, and dates: none, with the reason', () => {
    const type = conditionCellType(
      make(), cell('a', 1, 1, { content: { type: 'VALUE', sourceId: 's1', fieldId: 1 } }),
      () => [{ id: 1, dataType: 'BOOLEAN' } as DatasetField],
    )
    expect(type).toBe('boolean')
    expect([kindsFor('boolean'), kindsFor('date')]).toEqual([[], []])
    expect(conditionMisfit('boolean', below)).toBe('布尔格不能设条件格式')
  })

  it('what does not fit is pointed out; formulas and unknown types are left to the backend', () => {
    expect(conditionMisfit('number', below)).toBeNull()
    expect(conditionMisfit('text', below)).toContain('现在是文字格')
    expect(conditionMisfit('text', soldOut)).toBeNull()
    expect(conditionMisfit('number', soldOut)).toContain('现在是数字格')
    expect(conditionMisfit('number', { operator: 'IS_EMPTY', style: red })).toBeNull()
    for (const type of ['formula', 'unknown'] as const) {
      expect([below, soldOut].map((c) => conditionMisfit(type, c))).toEqual([null, null])
    }
  })
})

describe('values', () => {
  it.each([
    ['0', null],
    ['-1.50', null],
    ['1e-8', null],
    ['0.12345678', null],
    ['0.123456789', '最多 8 位小数'],
    ['0.1234567800', null],
    ['1234567.12345678', null],
    ['12345678.12345678', '带小数的数最多 15 位有效数字'],
    ['9007199254740991', null],
    ['-9007199254740992', '整数不能超出 ±9007199254740991'],
    ['1e20', '整数不能超出 ±9007199254740991'],
    ['', '请填写数字'],
    ['-', '请填写数字'],
    ['10%', '请填写数字'],
  ])('the number %j: %j', (raw, error) => {
    if (error === null) expect(conditionNumberError(raw)).toBeNull()
    else expect(conditionNumberError(raw)).toContain(error)
  })

  it('every invalid sample is refused here, does not fit its cell, or cannot be opened', () => {
    const leftToBackend = Object.entries(samples).filter(([, { template, expect: { cellId } }]) => {
      const found = template.cells.find((c) => c.id === cellId)!
      const type = conditionCellType(template, found, fields)
      return !found.conditions!.some((c) => conditionMisfit(type, c) || unfinishedCondition({ ...template, cells: [{ ...found, conditions: [c] }] }))
    })
    const names = leftToBackend.map(([path]) => /condition-(.*)\.json/.exec(path)![1])
    // Limits; a formula's type; and what only compatibility.ts knows, as the panel cannot make it.
    expect(names.sort()).toEqual([
      'bold-false', 'color-name', 'on-boolean-formula', 'operator-unknown', 'over-500', 'six-on-one-cell',
      'style-unknown-field', 'text-formula-between', 'unknown-field',
    ])
  })

  it('names the first condition that cannot be sent', () => {
    const unfinished = withValue(below, 0, null)
    const template = make(cell('b', 2, 1, { conditions: [below, unfinished] }), cell('a', 1, 2, { conditions: [soldOut] }))
    expect(unfinishedCondition(template)).toEqual({ cellId: 'b', index: 1, message: 'A2 的第 2 条条件：数字没填或不能用' })
    expect(unfinishedCondition(make(cell('a', 1, 1, { conditions: [below, soldOut] })))).toBeNull()
  })

  it('BETWEEN needs both, in order; equal ones are fine', () => {
    const between = withComparison(below, 'number', 'BETWEEN')
    expect(conditionErrors(between).values).toEqual([null, '数字没填或不能用'])
    expect(conditionErrors(withValue(between, 1, -1)).whole).toBe('前一个数不能大于后一个')
    expect(conditionErrors(withValue(between, 1, 0))).toEqual({ values: [null, null], whole: null })
  })

  it('needs an effect', () => {
    expect(conditionErrors(withEffect(below, { color: null })).whole).toContain('至少设一样')
  })
})

describe('changing a condition', () => {
  it('keeps the values the new comparison takes', () => {
    expect(withComparison(below, 'number', 'GTE').values).toEqual([0])
    expect(withComparison(below, 'empty', 'IS_EMPTY')).toEqual({ operator: 'IS_EMPTY', style: red })
    expect(withComparison(below, 'text', 'CONTAINS').values).toEqual(['0'])
    const text: ReportCondition = { ...below, operator: 'EQ', values: ['1.5'] }
    expect(withComparison(text, 'number', 'EQ').values).toEqual([1.5])
    expect(withComparison(soldOut, 'number', 'EQ').values).toEqual([null])
  })

  it('等于 is a text or a number by its value, also while there is none', () => {
    expect(kindOf(soldOut)).toBe('text')
    expect(kindOf(withComparison(below, 'text', 'EQ'))).toBe('text')
    expect(kindOf(withValue(soldOut, 0, ''))).toBe('text')
    expect(kindOf({ ...below, operator: 'EQ' })).toBe('number')
    expect(kindOf(withValue({ ...below, operator: 'EQ' }, 0, null))).toBe('number')
  })

  it('leaves out effects that are off', () => {
    expect(withEffect(soldOut, { color: '#C00000', bold: false }).style).toEqual({ color: '#C00000', backgroundColor: '#FFEB9C' })
  })

  it('is put into words', () => {
    expect(describeCondition(soldOut)).toBe('等于 “缺货”：底色 #FFEB9C、加粗')
    expect(describeCondition({ operator: 'BETWEEN', values: [0, 1.5], style: red })).toBe('介于 0 ～ 1.5：字色 #C00000')
    expect(describeCondition({ operator: 'IS_EMPTY', style: { bold: true } })).toBe('为空：加粗')
  })
})

describe('several cells', () => {
  const base: ReportCondition = { operator: 'LT', values: [0], style: { color: '#C00000', backgroundColor: '#FFEB9C', bold: true } }

  it('groups them by what they have, whatever the order of the properties', () => {
    const same = { style: red, values: [0], operator: 'LT' } as ReportCondition
    const sets = conditionSets([
      cell('a', 1, 1, { conditions: [below] }), cell('b', 1, 2, { conditions: [same] }),
      cell('c', 1, 3), cell('d', 1, 4, { conditions: [] }), cell('e', 1, 5, { conditions: [soldOut, below] }),
      cell('f', 2, 1, { conditions: [below, soldOut] }),
    ])
    expect(sets.map((s) => s.cells.map((c) => c.id).join())).toEqual(['a,b', 'c,d', 'e', 'f'])
  })

  it.each<[string, ReportCondition]>([
    ['the operator', { ...base, operator: 'LTE' }],
    ['the value', { ...base, values: [1] }],
    ['the kind of the value', { ...base, operator: 'EQ', values: ['0'] }],
    ['the color', { ...base, style: { ...base.style, color: '#C00001' } }],
    ['the background', { ...base, style: { ...base.style, backgroundColor: '#FFEB9D' } }],
    ['bold', { ...base, style: { color: '#C00000', backgroundColor: '#FFEB9C' } }],
  ])('conditions that differ only in %s are different ones', (_, other) => {
    const first = other.operator === 'EQ' ? { ...base, operator: 'EQ' as const } : base
    const sets = conditionSets([cell('a', 1, 1, { conditions: [first] }), cell('b', 1, 2, { conditions: [other] })])
    expect(sets.map((s) => s.conditions)).toEqual([[first], [other]])
  })

  it('changes only the cells named, and leaves no empty list', () => {
    const template = make(cell('a', 1, 1), cell('b', 1, 2, { conditions: [soldOut] }), cell('c', 1, 3))
    const { template: next } = setConditions(template, { row: 1, column: 1 }, ['a', 'c'], [below])
    expect(next.cells.map((c) => c.conditions)).toEqual([[below], [soldOut], [below]])
    expect(template.cells[0]).not.toHaveProperty('conditions')
    expect(setConditions(next, { row: 1, column: 1 }, ['a'], []).template.cells[0]).not.toHaveProperty('conditions')
  })

  it('stops at 5 in a cell and 500 in all, also when pasting', () => {
    const at = { row: 1, column: 1 }
    const five = Array<ReportCondition>(5).fill(below)
    const many = Array.from({ length: 100 }, (_, i) => cell(`c${i}`, i + 1, 1, { conditions: five }))
    const full = { ...make(...many, cell('x', 1, 2)), rowCount: 200 }
    expect(setConditions(full, at, ['x'], [...five, below]).blockedReason).toContain('每个格子最多 5 条')
    expect(setConditions(full, at, ['x'], [below]).blockedReason).toContain('整份报表最多 500 条条件，这样改会有 501 条')
    expect(setConditions(full, at, ['c0'], [soldOut]).blockedReason).toBeUndefined()
    const block = copyCells(full, { top: 1, left: 1, bottom: 1, right: 1 })
    expect(pasteCells(full, { row: 1, column: 2 }, block)).toEqual({ error: expect.stringContaining('最多 500 条') })
    expect(pasteCells(full, { row: 2, column: 1 }, block)).toHaveProperty('result')
  })
})

describe('conditions go with their cell', () => {
  const at = { row: 2, column: 2 }
  const template = make(cell('a', 1, 1), cell('b', 2, 2, { conditions: [soldOut] }), cell('c', 2, 3))

  it('when lines are inserted and removed', () => {
    expect(conditionsAt(insertRowAbove(template, 1).template, 3, 2)).toEqual([soldOut])
    expect(conditionsAt(insertColumnLeft(template, 1).template, 2, 3)).toEqual([soldOut])
    expect(conditionsAt(deleteRow(template, 1).template, 1, 2)).toEqual([soldOut])
    expect(conditionsAt(deleteColumn(template, 1).template, 2, 1)).toEqual([soldOut])
    expect(JSON.stringify(deleteRow(template, 2).template)).not.toContain('conditions')
  })

  it('when it is merged and split; those of the others go with their contents, which is asked for', () => {
    const range = { top: 2, left: 2, bottom: 2, right: 3 }
    const merged = mergeCells(template, range).template
    expect(conditionsAt(merged, 2, 2)).toEqual([soldOut])
    expect(conditionsAt(splitCells(merged, range).template, 2, 2)).toEqual([soldOut])
    expect(conditionsAt(clearCell(merged, at).template, 2, 2)).toEqual([soldOut])
    const empty = make(cell('b', 2, 2), cell('c', 2, 3, { content: { type: 'TEXT', text: '' }, conditions: [soldOut] }))
    expect(cellsClearedByMerge(empty, range).map((c) => c.id)).toEqual(['c'])
  })

  it('when it is pasted: the copy has its own', () => {
    const paste = pasteCells(template, { row: 4, column: 4 }, copyCells(template, { top: 2, left: 2, bottom: 2, right: 2 }))
    if ('error' in paste) throw new Error(paste.error)
    const next = paste.result.template
    expect(conditionsAt(next, 4, 4)).toEqual([soldOut])
    const id = next.cells.find((c) => c.row === 4)!.id
    const changed = setConditions(next, at, [id], [below]).template
    expect([conditionsAt(changed, 4, 4), conditionsAt(changed, 2, 2)]).toEqual([[below], [soldOut]])
  })

  it('whatever it is changed to, and says which do not fit any more', () => {
    const number = make(cell('a', 1, 1, { content: sum, conditions: [below] }))
    const pos = { row: 1, column: 1 }
    const date = fields(1)!.find((f) => f.id === 102)!
    const results = [
      setCellContentKind(number, pos, 'TEXT'),
      setTextCell(setCellContentKind(number, pos, 'TEXT').template, pos, '文字'),
      setCellContentKind(number, pos, 'GROUP'),
      updateBoundCellField(setCellContentKind(number, pos, 'VALUE').template, pos, 102, date),
      setCellContentKind(number, pos, 'FORMULA'),
      updateFormula(setCellContentKind(number, pos, 'FORMULA').template, pos, '"x"'),
    ].map((r) => r.template)
    for (const t of results) expect(conditionsAt(t, 1, 1)).toEqual([below])
    expect(misfitCellIds(number, fields).size).toBe(0)
    expect(results.map((t) => misfitCellIds(t, fields).has('a'))).toEqual([true, true, false, true, false, false])
  })

  it('a text that is emptied keeps the cell, so that they are still there for the next one', () => {
    const emptied = setTextCell(template, at, '').template
    expect(emptied.cells.find((c) => c.id === 'b')).toMatchObject({ content: { text: '' }, conditions: [soldOut] })
    expect(setTextCell(template, { row: 1, column: 1 }, '').template.cells.some((c) => c.id === 'a')).toBe(false)
  })
})

describe('what is saved', () => {
  it('no empty lists, and they are no change', () => {
    const a = make(cell('a', 1, 1, { conditions: [{ operator: 'IS_EMPTY', values: [], style: red }] }), cell('b', 1, 2, { conditions: [] }))
    const b = make(cell('a', 1, 1, { conditions: [{ style: red, operator: 'IS_EMPTY' }] }), cell('b', 1, 2))
    expect(canonicalizeTemplate(a)).toEqual(b)
    expect(snapshotReportDraft('', '', a)).toBe(snapshotReportDraft('', '', b))
  })

  it('the order is kept: it says which one counts', () => {
    const a = make(cell('a', 1, 1, { conditions: [soldOut, below] }))
    const b = make(cell('a', 1, 1, { conditions: [below, soldOut] }))
    expect(snapshotReportDraft('', '', a)).not.toBe(snapshotReportDraft('', '', b))
  })
})

it.each<[string, unknown]>([
  ['cells[3].conditions[1].operator', { index: 1 }],
  ['cells[12].conditions[0].values[1]', { index: 0 }],
  ['cells[3].conditions', { index: null }],
  ['cells[3].style.color', null],
  ['sources[0].filters[1].values', null],
])('%s is %j', (path, place) => {
  expect(conditionPlace({ path })).toEqual(place)
})
