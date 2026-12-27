// The syntax of stored formulas, against the samples the backend uses too (`report-samples/formulas.json`), and the
// same limits as the backend's `FormulaParserTest`.
import { describe, expect, it } from 'vitest'
import samples from '../../../../../docs/03-设计/report-samples/formulas.json'
import {
  formulaReferences,
  FormulaSyntaxError,
  parseFormula,
  replaceReferences,
  stripFormula,
  type FormulaExpr,
} from '../parser'

/** The tree in the notation of `formulas.json`. */
function tree(expr: FormulaExpr): string {
  const call = (...parts: Array<string | number>) => `(${parts.join(' ')})`
  const cell = (id: string | null) => (id === null ? 'auto' : `{${id}}`)
  switch (expr.type) {
    case 'number':
      return expr.text
    case 'text':
      return `"${expr.value.replaceAll('"', '""')}"`
    case 'reference':
      return cell(expr.cellId)
    case 'negate':
      return call('neg', tree(expr.operand))
    case 'binary':
      return call(expr.operator, tree(expr.left), tree(expr.right))
    case 'aggregate':
      return expr.all ? call(expr.name, cell(expr.cellId), 'ALL') : call(expr.name, cell(expr.cellId))
    case 'prevPeriod':
      return call('PREV_PERIOD', cell(expr.cellId), cell(expr.directionId), expr.periods)
    case 'prevRow':
      return call('PREV_ROW', cell(expr.cellId), cell(expr.directionId))
    case 'running':
      return call('RUNNING', cell(expr.cellId), cell(expr.directionId))
    case 'call':
      return call(expr.name, ...expr.args.map(tree))
    case 'round':
      return call('ROUND', tree(expr.value), expr.digits)
  }
}

function refused(source: string): FormulaSyntaxError {
  try {
    parseFormula(source)
  } catch (e) {
    if (e instanceof FormulaSyntaxError) return e
    throw e
  }
  throw new Error(`accepted: ${source}`)
}

describe('parseFormula against formulas.json', () => {
  it('there are samples', () => {
    expect(samples.valid.length).toBeGreaterThanOrEqual(27)
    expect(samples.invalid.length).toBeGreaterThanOrEqual(55)
  })

  it.each(samples.valid)('reads $expression', ({ expression, tree: expected }) => {
    expect(tree(parseFormula(expression))).toBe(expected)
  })

  it.each(samples.invalid)('refuses $expression: $why', ({ expression }) => {
    expect(refused(expression).message).not.toBe('')
  })
})

describe('parseFormula: limits', () => {
  it('a reference counts 5 characters whatever its ID', () => {
    const atLimit = `${'{c}+'.repeat(83)}10`
    const longId = `{${'x'.repeat(64)}}`
    parseFormula(atLimit)
    parseFormula(atLimit.replaceAll('{c}', longId))
    expect(refused(`${atLimit}0`).message).toContain('现在有 501 个')
    expect(refused(`${atLimit.replaceAll('{c}', longId)}0`).message).toContain('501')
  })

  it('counts code points, braces inside a text as they are, and no white space around it', () => {
    expect(parseFormula(`"${'😀'.repeat(498)}"`)).toEqual({ type: 'text', value: '😀'.repeat(498) })
    expect(refused(`"${'😀'.repeat(499)}"`).message).toContain('501')
    expect(refused(`"${'{c-c3}'.repeat(83)}x"`).message).toContain('501')
    parseFormula(` \n1${'+1'.repeat(249)}\t `)
    expect(refused(`1${'+1'.repeat(250)}`).message).toContain('501')
  })

  it.each([
    ['(', ')'],
    ['-', ''],
    ['ABS(', ')'],
    ['IF(1=1,1,', ')'],
    ['IFNULL(', ',0)'],
  ])('20 levels of %s and no more', (open, close) => {
    parseFormula(`${open.repeat(20)}1${close.repeat(20)}`)
    expect(refused(`${open.repeat(21)}1${close.repeat(21)}`).message).toContain('20 层')
  })

  it('numbers have at most 34 digits, without leading zeros', () => {
    parseFormula('0'.repeat(20) + '1'.repeat(34))
    parseFormula(`0.${'0'.repeat(20)}${'1'.repeat(34)}`)
    parseFormula(`0.${'0'.repeat(40)}`)
    expect(refused(`${'1'.repeat(20)}.${'1'.repeat(15)}`).message).toContain('34 位')
    expect(refused(`1.${'0'.repeat(34)}`).message).toContain('34 位')
  })

  it.each(['PREV_PERIOD({c-c3}, 366)', 'PREV_PERIOD({c-c3}, 001)', 'ROUND(1, 0)', 'ROUND(1, 8)', 'SUM ({c-c3})'])(
    'accepts %s',
    (source) => {
      parseFormula(source)
    },
  )

  it.each([
    'PREV_PERIOD({c-c3}, 4294967297)', 'PREV_PERIOD({c-c3},)', 'PREV_PERIOD({c-c3}, {c-c2}, 0)',
    'PREV_PERIOD({c-c3}, {c-c2}, 1, 1)', 'PREV_PERIOD(1)', 'PREV_ROW({c-c3}, {c-c2}, {c-c2})', 'RUNNING(1)',
    'RUNNING({c-c3}, ALL)', 'IF(1=1, 1, 2, 3)', 'IFNULL(1, 2, 3)', 'ISNULL()', 'ISNULL(1, 2)', 'ROUND(1, 2.0)',
    'ROUND(1, 2, 3)', 'ABS(1, 2)', 'SUM({c-c3}, ALL, ALL)', 'SUM(({c-c3}))', '< 1', '1 < = 2', '1 == 2',
    '()', ')', '1)', '1,2', '{}', '{ c-c3 }', 'SUM（{c-c3}）', '１',
  ])('refuses %s', (source) => {
    refused(source)
  })
})

describe('formula text', () => {
  it('only 4 characters are blank', () => {
    expect(stripFormula(' \t\r\n1 + 2\n\r\t ')).toBe('1 + 2')
    expect(stripFormula(' \t\r\n')).toBe('')
    for (const other of ['\u3000', '\u00a0', '\ufeff', '\f', '\v', '\u001f', '\u2003', '\u2028', '\u0085']) {
      expect(stripFormula(`${other}1${other}`)).toBe(`${other}1${other}`)
      expect(refused(`${other}1`)).toMatchObject({ index: 0, message: '不支持这种空白字符，请换成半角空格' })
      expect(refused(`1${other}`).index).toBe(1)
    }
  })

  it('finds references without needing a correct formula, but none inside a text', () => {
    expect(formulaReferences('{a} + ? "{b}""{b}" {c d} {d}{a}')).toEqual([
      { cellId: 'a', index: 0 },
      { cellId: 'd', index: 25 },
      { cellId: 'a', index: 28 },
    ])
    expect(replaceReferences('{a}+"{a}"+{b}', (id) => id.toUpperCase())).toBe('A+"{a}"+B')
  })
})
