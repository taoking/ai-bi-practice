// Reads formulas of report cells as they are stored, with `{cell ID}` for a reference (openapi.yaml
// `ReportFormulaContent`, 架构 §2.15.11, §3.7). Lexical and syntactic analysis only: types, directions and whether
// values can be added up are for the backend to tell (`problems`). The same rules, and the same words, as the
// backend's `FormulaParser`; both are held to `report-samples/formulas.json`.
// What the user types and sees, with `C4` for a reference, is in `input.ts`.

export const MAX_FORMULA_LENGTH = 500
/** What a reference counts for `MAX_FORMULA_LENGTH`, whatever its ID and its place. Positions of errors do not use it. */
const REFERENCE_LENGTH = 5
const MAX_DEPTH = 20
const MAX_DIGITS = 34
const MAX_PERIODS = 366
const MAX_DECIMALS = 8

export const AGGREGATE_FUNCTIONS = ['SUM', 'AVG', 'COUNT', 'MIN', 'MAX'] as const
export type AggregateFunction = (typeof AGGREGATE_FUNCTIONS)[number]

const FUNCTIONS: ReadonlySet<string> = new Set([
  ...AGGREGATE_FUNCTIONS,
  'PREV_PERIOD',
  'PREV_ROW',
  'RUNNING',
  'IF',
  'IFNULL',
  'ISNULL',
  'ROUND',
  'ABS',
])

const COMPARISONS = ['=', '<>', '<', '>', '<=', '>='] as const
export type FormulaOperator = '+' | '-' | '*' | '/' | (typeof COMPARISONS)[number]

export type FormulaExpr =
  /** As written: no floating point in between. */
  | { type: 'number'; text: string }
  | { type: 'text'; value: string }
  | { type: 'reference'; cellId: string }
  | { type: 'negate'; operand: FormulaExpr }
  | { type: 'binary'; operator: FormulaOperator; left: FormulaExpr; right: FormulaExpr }
  | { type: 'aggregate'; name: AggregateFunction; cellId: string; all: boolean }
  /** `directionId`: `null` when it is not written. */
  | { type: 'prevPeriod'; cellId: string; directionId: string | null; periods: number }
  | { type: 'prevRow' | 'running'; cellId: string; directionId: string | null }
  | { type: 'call'; name: 'IF' | 'IFNULL' | 'ISNULL' | 'ABS'; args: FormulaExpr[] }
  | { type: 'round'; value: FormulaExpr; digits: number }

export class FormulaSyntaxError extends Error {
  /** Where, as an index in the source; `null` when it is about the whole formula. */
  readonly index: number | null
  /** Something is missing after the last character. */
  readonly incomplete: boolean

  constructor(what: string, index: number | null = null, incomplete = false) {
    super(what)
    this.name = 'FormulaSyntaxError'
    this.index = index
    this.incomplete = incomplete
  }
}

/** The only white space of a formula, around it and in it: neither `trim()` nor `\s`, which know more of them. */
export function isFormulaBlank(char: string): boolean {
  return char === ' ' || char === '\t' || char === '\r' || char === '\n'
}

/** Without the white space around it, as it is stored. */
export function stripFormula(source: string): string {
  let start = 0
  let end = source.length
  while (start < end && isFormulaBlank(source[start])) start++
  while (end > start && isFormulaBlank(source[end - 1])) end--
  return source.slice(start, end)
}

const REFERENCE = /\{([A-Za-z0-9_-]{1,64})\}/y
const NUMBER = /[0-9]+(?:\.[0-9]+)?/y
const NAME = /[A-Za-z][A-Za-z0-9_]*/y

function matchAt(pattern: RegExp, source: string, index: number): RegExpExecArray | null {
  pattern.lastIndex = index
  return pattern.exec(source)
}

/** The ID of the reference that is written at `index`, if there is one. */
export function referenceAt(source: string, index: number): string | undefined {
  return matchAt(REFERENCE, source, index)?.[1]
}

export interface FormulaReference {
  cellId: string
  /** In the source. */
  index: number
}

/** In order, repeated ones too. Not those inside a text, which are no references. Needs no correct formula. */
export function formulaReferences(source: string): FormulaReference[] {
  const references: FormulaReference[] = []
  let inText = false
  for (let index = 0; index < source.length; index++) {
    if (source[index] === '"') {
      inText = !inText // an escaped quote is two of them: out and in again
    } else if (!inText && source[index] === '{') {
      const cellId = referenceAt(source, index)
      if (cellId === undefined) continue
      references.push({ cellId, index })
      index += cellId.length + 1
    }
  }
  return references
}

/** The formula with something else in the place of each reference; texts stay as they are. */
export function replaceReferences(source: string, replacement: (cellId: string) => string): string {
  let out = ''
  let from = 0
  for (const { cellId, index } of formulaReferences(source)) {
    out += source.slice(from, index) + replacement(cellId)
    from = index + cellId.length + 2
  }
  return out + source.slice(from)
}

/** Unicode code points. */
export function countCharacters(text: string): number {
  return [...text].length
}

interface Token {
  kind: 'number' | 'text' | 'reference' | 'name' | 'symbol' | 'end'
  index: number
  /** The cell ID of a reference, the unescaped content of a text, otherwise as written. */
  value: string
}

const SYMBOLS = '+-*/=<>(),'

function unknownSymbol(char: string): string {
  switch (char) {
    case '{':
      return '格子的引用没有写对'
    case '.':
      return '小数点前后都要有数字'
    case "'":
    case '‘':
    case '’':
      return '文字要用双引号'
    case '$':
      return '不支持 $，请直接写格子的位置'
    case ':':
      return '不支持一片格子，一次只能引用一个格子'
    default:
      return /[\s\u001c-\u001f\u0085\ufeff]/.test(char) ? '不支持这种空白字符，请换成半角空格' : '不认识这个符号'
  }
}

function unknownName(name: string): string {
  if (name === 'PREV') return '没有 PREV，请在 PREV_PERIOD（上一期）和 PREV_ROW（上一行）里选一个'
  if (name === 'ALL') return 'ALL 只能写在 SUM、AVG、COUNT、MIN、MAX 的第二个参数里'
  return FUNCTIONS.has(name.toUpperCase()) ? '函数名要大写' : '没有这个函数'
}

/** Recursive descent. Every level of recursion counts as nesting, so its depth is limited. */
class Parser {
  private readonly source: string
  private readonly end: number
  private next: number
  private token: Token = { kind: 'end', index: 0, value: '' }

  constructor(source: string) {
    this.source = source
    let start = 0
    while (start < source.length && isFormulaBlank(source[start])) start++
    this.next = start
    this.end = start + stripFormula(source).length
  }

  read(): FormulaExpr {
    if (this.next >= this.end) throw new FormulaSyntaxError('公式是空的，请填写公式')
    const formula = this.source.slice(this.next, this.end)
    const length = countCharacters(replaceReferences(formula, () => ' '.repeat(REFERENCE_LENGTH)))
    if (length > MAX_FORMULA_LENGTH) {
      throw new FormulaSyntaxError(
        `公式最多 ${MAX_FORMULA_LENGTH} 个字符（引用一个格子算 ${REFERENCE_LENGTH} 个），现在有 ${length} 个，请拆成几个公式格`,
      )
    }
    this.advance()
    const expr = this.formula(0)
    if (this.token.kind !== 'end') {
      throw this.error(this.is(')') ? '右括号多了，或缺少左括号' : '前面缺少运算符，或有多余的内容')
    }
    return expr
  }

  // ---- grammar; `depth` is how many parentheses, functions and minus signs it is in ----

  private formula(depth: number): FormulaExpr {
    const left = this.additive(depth)
    const operator = this.comparison()
    if (!operator) return left
    this.advance()
    const right = this.additive(depth)
    if (this.comparison()) throw this.error('比较不能连写，请加括号')
    return { type: 'binary', operator, left, right }
  }

  private comparison(): FormulaOperator | undefined {
    return COMPARISONS.find((symbol) => this.is(symbol))
  }

  private additive(depth: number): FormulaExpr {
    let left = this.multiplicative(depth)
    while (this.is('+') || this.is('-')) {
      const operator = this.token.value as FormulaOperator
      this.advance()
      left = { type: 'binary', operator, left, right: this.multiplicative(depth) }
    }
    return left
  }

  private multiplicative(depth: number): FormulaExpr {
    let left = this.unary(depth)
    while (this.is('*') || this.is('/')) {
      const operator = this.token.value as FormulaOperator
      this.advance()
      left = { type: 'binary', operator, left, right: this.unary(depth) }
    }
    return left
  }

  private unary(depth: number): FormulaExpr {
    if (!this.is('-')) return this.primary(depth)
    const inside = this.nested(depth)
    this.advance()
    return { type: 'negate', operand: this.unary(inside) }
  }

  private primary(depth: number): FormulaExpr {
    const { kind, value } = this.token
    switch (kind) {
      case 'number':
        this.advance()
        return { type: 'number', text: value }
      case 'text':
        this.advance()
        return { type: 'text', value }
      case 'reference':
        this.advance()
        return { type: 'reference', cellId: value }
      case 'name':
        return this.call(depth)
      default: {
        if (!this.is('(')) throw this.error('这里应该是数字、文字、格子、函数或左括号')
        const inside = this.nested(depth)
        this.advance()
        const expr = this.formula(inside)
        this.expect(')', '括号没有配对，缺少右括号')
        return expr
      }
    }
  }

  private call(depth: number): FormulaExpr {
    const name = this.token.value
    if (!FUNCTIONS.has(name)) throw this.error(unknownName(name))
    const inside = this.nested(depth)
    this.advance()
    this.expect('(', '函数名后面要有左括号')
    const call = this.args(name, inside)
    this.expect(')', this.is(',') ? '参数多了' : '参数写法不对，或缺少右括号')
    return call
  }

  private args(name: string, depth: number): FormulaExpr {
    switch (name) {
      case 'PREV_PERIOD':
        return this.prevPeriod()
      case 'PREV_ROW':
      case 'RUNNING':
        return {
          type: name === 'RUNNING' ? 'running' : 'prevRow',
          cellId: this.reference(`${name} 的第一个参数只能是格子`),
          directionId: this.direction(),
        }
      case 'IF': {
        const usage = 'IF 要写三个参数：条件、是、否'
        const condition = this.formula(depth)
        this.expect(',', usage)
        const then = this.formula(depth)
        this.expect(',', usage)
        return { type: 'call', name, args: [condition, then, this.formula(depth)] }
      }
      case 'IFNULL': {
        const value = this.formula(depth)
        this.expect(',', 'IFNULL 要写两个参数：值、为空时的代替')
        return { type: 'call', name, args: [value, this.formula(depth)] }
      }
      case 'ISNULL':
      case 'ABS':
        return { type: 'call', name, args: [this.formula(depth)] }
      case 'ROUND': {
        const value = this.formula(depth)
        this.expect(',', 'ROUND 要写两个参数：数、小数位数')
        return { type: 'round', value, digits: this.integer(0, MAX_DECIMALS, '小数位数') }
      }
      default:
        return this.aggregate(name as AggregateFunction)
    }
  }

  private aggregate(name: AggregateFunction): FormulaExpr {
    const cellId = this.reference(`${name} 的参数只能是一个格子`)
    if (!this.is(',')) return { type: 'aggregate', name, cellId, all: false }
    this.advance()
    if (this.token.kind !== 'name' || this.token.value !== 'ALL') throw this.error(`${name} 的第二个参数只能是 ALL`)
    this.advance()
    return { type: 'aggregate', name, cellId, all: true }
  }

  private prevPeriod(): FormulaExpr {
    const cellId = this.reference('PREV_PERIOD 的第一个参数只能是格子')
    let directionId: string | null = null
    let periods = 1
    if (this.is(',')) {
      this.advance()
      if (this.token.kind === 'reference') {
        directionId = this.reference('')
        if (this.is(',')) {
          this.advance()
          periods = this.integer(1, MAX_PERIODS, '期数')
        }
      } else {
        periods = this.integer(1, MAX_PERIODS, '期数')
      }
    }
    return { type: 'prevPeriod', cellId, directionId, periods }
  }

  /** An optional last parameter. */
  private direction(): string | null {
    if (!this.is(',')) return null
    this.advance()
    return this.reference('方向只能是一个向下或向右展开的格子')
  }

  private reference(otherwise: string): string {
    if (this.token.kind !== 'reference') throw this.error(otherwise)
    const cellId = this.token.value
    this.advance()
    return cellId
  }

  private integer(min: number, max: number, what: string): number {
    const { kind, value } = this.token
    const number = kind === 'number' && !value.includes('.') ? Number(value) : NaN
    if (!(number >= min && number <= max)) throw this.error(`${what}必须是 ${min}～${max} 的整数`)
    this.advance()
    return number
  }

  private is(symbol: string): boolean {
    return this.token.kind === 'symbol' && this.token.value === symbol
  }

  private expect(symbol: string, otherwise: string): void {
    if (!this.is(symbol)) throw this.error(otherwise)
    this.advance()
  }

  private nested(depth: number): number {
    if (depth === MAX_DEPTH) throw this.error(`括号、函数和负号最多套 ${MAX_DEPTH} 层，请拆成几个公式格`)
    return depth + 1
  }

  private error(what: string): FormulaSyntaxError {
    return new FormulaSyntaxError(what, this.token.index, this.token.kind === 'end')
  }

  // ---- tokens ----

  private advance(): void {
    while (this.next < this.end && isFormulaBlank(this.source[this.next])) this.next++
    if (this.next >= this.end) this.token = { kind: 'end', index: this.end, value: '' }
    else this.token = this.readToken(this.next)
  }

  /** Moves `next` behind it. */
  private readToken(index: number): Token {
    const { source } = this
    if (source[index] === '"') return this.text(index)
    const cellId = referenceAt(source, index)
    if (cellId !== undefined) {
      this.next = index + cellId.length + 2
      return { kind: 'reference', index, value: cellId }
    }
    const number = matchAt(NUMBER, source, index)?.[0]
    if (number !== undefined) {
      this.next = index + number.length
      if (number.replace('.', '').replace(/^0+/, '').length > MAX_DIGITS) {
        throw new FormulaSyntaxError(`数字最多 ${MAX_DIGITS} 位`, index)
      }
      return { kind: 'number', index, value: number }
    }
    const name = matchAt(NAME, source, index)?.[0]
    if (name !== undefined) {
      this.next = index + name.length
      return { kind: 'name', index, value: name }
    }
    const two = source.slice(index, index + 2)
    const symbol = two === '<>' || two === '<=' || two === '>=' ? two : source[index]
    if (!SYMBOLS.includes(symbol[0])) throw new FormulaSyntaxError(unknownSymbol(symbol), index)
    this.next = index + symbol.length
    return { kind: 'symbol', index, value: symbol }
  }

  private text(index: number): Token {
    let value = ''
    for (let i = index + 1; i < this.end; i++) {
      const char = this.source[i]
      if (char !== '"') {
        value += char
      } else if (this.source[i + 1] === '"' && i + 1 < this.end) {
        value += char
        i++
      } else {
        this.next = i + 1
        return { kind: 'text', index, value }
      }
    }
    throw new FormulaSyntaxError('文字的双引号没有配对', index)
  }
}

/** @throws FormulaSyntaxError also when it is too long or nested too deep */
export function parseFormula(source: string): FormulaExpr {
  return new Parser(source).read()
}
