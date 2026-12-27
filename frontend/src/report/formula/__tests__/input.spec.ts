// What the user types and sees (`C4`) and what is stored (`{cell ID}`): 架构 §3.7.
import { describe, expect, it } from 'vitest'
import samples from '../../../../../docs/03-设计/report-samples/formulas.json'
import type { ReportTemplate } from '../../../api/types'
import { deleteColumn, deleteRow, insertColumnLeft, insertRowAbove } from '../../gridModel'
import { checkFormulaInput, toFormulaDisplay } from '../input'

/** With the cells of `formulas.json`, and a cell `gone` that is not there. */
function sampleTemplate(): ReportTemplate {
  return {
    templateVersion: 1,
    rowCount: 12,
    columnCount: 30,
    sources: [],
    cells: Object.entries(samples.cells).map(([id, [row, column]]) => ({
      id,
      row,
      column,
      content: { type: 'FORMULA', expression: '1' },
    })),
  }
}
const template = sampleTemplate()
const stored = (typed: string) => checkFormulaInput(template, typed).expression
const message = (typed: string) => checkFormulaInput(template, typed).error?.message

describe('between what is stored and what is shown', () => {
  it.each(samples.valid)('$expression is $display, both ways', ({ expression, display }) => {
    expect(toFormulaDisplay(template, expression)).toBe(display)
    // White space around it is not stored.
    expect(checkFormulaInput(template, display)).toEqual({
      expression: expression.replace(/^[ \t\r\n]+|[ \t\r\n]+$/g, ''),
      error: null,
      missing: null,
    })
  })

  /** Written with places, `=` in front and in lower case they are fine: the input converts that. */
  const CONVERTED = new Set(['={c-c3}', 'sum({c-c3})', 'SUM({c-c3}, all)', 'C3 + 1'])

  it.each(samples.invalid.filter((s) => !CONVERTED.has(s.expression)))(
    'does not take $expression: $why',
    ({ expression }) => {
      const check = checkFormulaInput(template, toFormulaDisplay(template, expression))
      expect(check.expression).toBeNull()
      expect(check.error?.message).toMatch(/^公式/)
    },
  )

  it('places change with the rows and columns, references do not', () => {
    const expression = '{c-c3} / SUM({c-aa10}, ALL) & "C3"'
    const shown = (t: ReportTemplate) => toFormulaDisplay(t, expression)
    expect(shown(template)).toBe('C3 / SUM(AA10, ALL) & "C3"')
    const wider = insertColumnLeft(insertRowAbove(template, 3).template, 1).template
    expect(shown(wider)).toBe('D4 / SUM(AB11, ALL) & "C3"')
    expect(shown(deleteColumn(deleteRow(wider, 1).template, 1).template)).toBe('C3 / SUM(AA10, ALL) & "C3"')
    expect(shown(deleteRow(template, 1).template)).toBe('C2 / SUM(AA9, ALL) & "C3"')
  })

  it('a reference to a removed cell is shown and stored as it is', () => {
    const after = deleteColumn(template, 3).template // C
    const shown = toFormulaDisplay(after, '{c-c3} / {c-d3}')
    expect(shown).toBe('{c-c3} / C3')
    const check = checkFormulaInput(after, shown)
    expect(check.expression).toBe('{c-c3} / {c-d3}')
    expect(check.error).toBeNull()
    expect(check.missing).toMatchObject({ index: 0, message: expect.stringContaining('公式第 1 个字符有误：引用的格子已经删除') })
    // Only the first one is told.
    expect(checkFormulaInput(after, 'C3 + {c-c3} + {x}').missing?.index).toBe(5)
  })
})

describe('what is converted', () => {
  it.each([
    ['=C3 / D3', '{c-c3} / {c-d3}'],
    [' \n＝ C3', '{c-c3}'],
    ['c3 + sum(aa10, all)', '{c-c3} + SUM({c-aa10}, ALL)'],
    ['ｓｕｍ（Ｃ３，ＡＬＬ）＊１．５', 'SUM({c-c3},ALL)*1.5'],
    ['C3＋D3－1＜＞２', '{c-c3}+{c-d3}-1<>2'],
    ['if(C3＞＝1, “有，c3”, ＂无＂)', 'IF({c-c3}>=1, "有，c3", "无")'],
    ['“他说””好”', '"他说""好"'],
    ['"c3 ＋ “好” （{c-a3}）"', '"c3 ＋ “好” （{c-a3}）"'],
    ['{c-c3}+C3', '{c-c3}+{c-c3}'],
  ])('%s', (typed, expression) => {
    expect(checkFormulaInput(template, typed)).toEqual({ expression, error: null, missing: null })
  })

  it('a place in a merged area is that of its cell', () => {
    const merged = sampleTemplate()
    Object.assign(merged.cells.find((c) => c.id === 'c-d3')!, { rowSpan: 2, columnSpan: 2 })
    expect(checkFormulaInput(merged, 'E4 + D3').expression).toBe('{c-d3} + {c-d3}')
  })

  it('other white space is not converted or removed', () => {
    for (const blank of ['\u3000', '\u00a0', '\ufeff']) {
      expect(message(`${blank}C3`)).toBe('公式第 1 个字符有误：不支持这种空白字符，请换成半角空格')
      expect(message(`C3${blank}`)).toBe('公式第 3 个字符有误：不支持这种空白字符，请换成半角空格')
      expect(stored(`"${blank}"`)).toBe(`"${blank}"`)
    }
  })
})

describe('messages', () => {
  it.each([
    ['', '公式是空的，请填写公式'],
    [' \n', '公式是空的，请填写公式'],
    ['=', '公式是空的，请填写公式'],
    ['C9', '公式第 1 个字符有误：C9 是空格子，不能引用'],
    ['1 + sum(c9)', '公式第 9 个字符有误：C9 是空格子，不能引用'],
    ['C13', '公式第 1 个字符有误：表格里没有 C13，现在是 12 行 30 列'],
    ['AE1', '公式第 1 个字符有误：表格里没有 AE1，现在是 12 行 30 列'],
    ['C0', '公式第 1 个字符有误：表格里没有 C0，现在是 12 行 30 列'],
    ['1 + C3D3', '公式第 5 个字符有误：C3D3 中间缺少运算符或逗号'],
    ['$C$3', '公式第 1 个字符有误：不支持 $，请直接写格子的位置'],
    ['SUM(A3:C3)', '公式第 7 个字符有误：不支持一片格子，一次只能引用一个格子'],
    ['foo(C3)', '公式第 1 个字符有误：没有这个函数'],
    ['PREV(C3)', '公式第 1 个字符有误：没有 PREV，请在 PREV_PERIOD（上一期）和 PREV_ROW（上一行）里选一个'],
    ['1\0', '公式不能包含空字符（NUL）'],
  ])('%j: %s', (typed, expected) => {
    expect(message(typed)).toBe(expected)
  })

  /** The same cases as in the backend's `FormulaParserTest`; there as stored, here as shown. */
  it.each([
    ['1 + ?', '第 5 个字符有误'],
    ['{c-c3} + ?', '第 6 个字符有误'],
    ['{c-aa10} + ?', '第 8 个字符有误'],
    ['{gone} + ?', '第 10 个字符有误'],
    ['IF({c-c3} = 1, "😀{c-c3}", ?)', '第 23 个字符有误'],
    ['1 = 1 = 1', '第 7 个字符有误'],
    ['{c-c3} {c-c3}', '第 4 个字符有误'],
    ['SUM(1)', '第 5 个字符有误'],
    ['1 + "abc', '第 5 个字符有误'],
    ['{c-c3} +', '第 4 个字符后面没有写完'],
    ['(1', '第 2 个字符后面没有写完'],
  ])('%s: %s', (expression, position) => {
    expect(message(toFormulaDisplay(template, expression))).toContain(position)
  })

  it('counts what is in the input, not what it is converted to', () => {
    expect(checkFormulaInput(template, '= c3 + ?').error).toMatchObject({ index: 7, incomplete: false })
    expect(message('= c3 + ?')).toContain('第 8 个字符')
    expect(checkFormulaInput(template, ' C3 / \n').error).toMatchObject({ index: 5, incomplete: true })
    expect(message(' C3 / \n')).toContain('第 5 个字符后面没有写完')
  })

  it('tells the first of several mistakes', () => {
    expect(message('C9 + ?')).toContain('C9 是空格子')
    expect(message('? + C9')).toContain('第 1 个字符有误：不认识这个符号')
    expect(message('SUM(C9')).toContain('第 5 个字符有误：C9 是空格子')
  })

  it('a formula stays as long as it was when its cells move far away', () => {
    const typed = `${'C3+'.repeat(83)}10`
    expect(stored(typed)).not.toBeNull()
    expect(message(`${typed}0`)).toContain('现在有 501 个')
  })
})
