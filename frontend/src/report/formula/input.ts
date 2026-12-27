// Formulas as the user types and sees them, with `C4` for a reference, and back to what is stored, with `{cell ID}`
// (架构 §3.7). Where a cell is comes from the template each time and is never stored, so inserting and deleting rows
// or columns changes what a formula looks like, not what it refers to. Texts in double quotes are left alone.
import type { ReportTemplate } from '../../api/types'
import { cellLabel, findCellAt, findCellById } from '../gridModel'
import { anchorCoord } from '../mergeOps'
import {
  countCharacters,
  formulaReferences,
  FormulaSyntaxError,
  isFormulaBlank,
  parseFormula,
  referenceAt,
  replaceReferences,
  stripFormula,
} from './parser'

/** The place of the cell, e.g. `C4`; `undefined` when it is gone. */
export function cellNameById(template: ReportTemplate, cellId: string): string | undefined {
  const cell = findCellById(template, cellId)
  return cell && cellLabel(cell.row, cell.column)
}

/** For the input. A reference to a cell that is gone stays as it is stored, so that it can be stored again. */
export function toFormulaDisplay(template: ReportTemplate, expression: string): string {
  return replaceReferences(expression, (cellId) => cellNameById(template, cellId) ?? `{${cellId}}`)
}

export interface FormulaInputProblem {
  message: string
  /** Where in the typed text; `null` when it is about the whole formula. */
  index: number | null
  /** Behind the character or word it is about; the same as `index` when something is missing there. */
  end: number | null
  /** The formula only ends too early: nothing to worry about while it is being typed. */
  incomplete: boolean
}

export interface FormulaInputCheck {
  /** What to store, without the white space around it; `null` when it cannot be stored like this. */
  expression: string | null
  /** Why it cannot. */
  error: FormulaInputProblem | null
  /** A reference to a cell that is gone: can be stored, but the backend will refuse it. */
  missing: FormulaInputProblem | null
}

/** Full-width ASCII characters; `“` and `”` are looked at on their own. */
function toHalfWidth(char: string): string {
  return char >= '！' && char <= '～' ? String.fromCharCode(char.charCodeAt(0) - 0xfee0) : char
}

const isCurlyQuote = (char: string) => char === '“' || char === '”' || char === '＂'
const isQuote = (char: string | undefined) => char !== undefined && (char === '"' || isCurlyQuote(char))

const NAME = /[A-Za-zＡ-Ｚａ-ｚ][A-Za-z0-9_Ａ-Ｚａ-ｚ０-９＿]*/y
const PLACE = /^([A-Z]+)([0-9]+)$/
/** `C3D3`: easily made by clicking a cell without an operator before it. */
const JOINED_PLACES = /^(?:[A-Z]+[0-9]+){2,}$/

/** The ID of the cell at a place like `C4`, or why there is none. In a merged area it is the one at the top left. */
function cellAtPlace(template: ReportTemplate, name: string): { cellId: string } | { reason: string } | null {
  if (JOINED_PLACES.test(name)) return { reason: `${name} 中间缺少运算符或逗号` }
  const place = PLACE.exec(name)
  if (!place) return null
  const column = [...place[1]].reduce((sum, letter) => sum * 26 + letter.charCodeAt(0) - 64, 0)
  const row = Number(place[2])
  if (row < 1 || row > template.rowCount || column > template.columnCount) {
    return { reason: `表格里没有 ${name}，现在是 ${template.rowCount} 行 ${template.columnCount} 列` }
  }
  const anchor = anchorCoord(template, { row, column })
  const cell = findCellAt(template, anchor.row, anchor.column)
  return cell ? { cellId: cell.id } : { reason: `${name} 是空格子，不能引用` }
}

/** Stands for a reference that could not be found, to look at the rest of the formula. */
const UNKNOWN_REFERENCE = '{-}'

interface StoredText {
  stored: string
  /** For each character of `stored`, and for its end, the index in the typed text it comes from. */
  origin: number[]
  /** The first place without a cell. */
  unknownPlace: { index: number; reason: string } | null
}

function toStored(template: ReportTemplate, typed: string): StoredText {
  let stored = ''
  const origin: number[] = []
  let unknownPlace: StoredText['unknownPlace'] = null
  const add = (text: string, from: number) => {
    for (let k = 0; k < text.length; k++) origin.push(from)
    stored += text
  }

  let i = 0
  while (i < typed.length && isFormulaBlank(typed[i])) i++
  if (typed[i] === '=' || typed[i] === '＝') i++

  /** The quote the text around began with. One that began with `“` ends with any quote, as input methods write them. */
  let openedBy: string | null = null
  while (i < typed.length) {
    const char = typed[i]
    if (openedBy !== null) {
      const ends = openedBy === '"' ? (c: string | undefined) => c === '"' : isQuote
      if (!ends(char)) {
        add(char, i++)
      } else {
        const escaped = ends(typed[i + 1])
        add('"', i++)
        if (escaped) add('"', i++)
        else openedBy = null
      }
      continue
    }
    if (isQuote(char)) {
      openedBy = char
      add('"', i++)
      continue
    }
    const cellId = referenceAt(typed, i)
    if (cellId !== undefined) {
      add(`{${cellId}}`, i)
      i += cellId.length + 2
      continue
    }
    NAME.lastIndex = i
    const written = NAME.exec(typed)?.[0]
    if (written === undefined) {
      add(toHalfWidth(char), i++)
      continue
    }
    const name = [...written].map(toHalfWidth).join('').toUpperCase()
    const found = cellAtPlace(template, name)
    if (found === null) {
      for (let k = 0; k < name.length; k++) add(name[k], i + k)
    } else if ('cellId' in found) {
      add(`{${found.cellId}}`, i)
    } else {
      unknownPlace ??= { index: i, reason: found.reason }
      add(UNKNOWN_REFERENCE, i)
    }
    i += written.length
  }
  origin.push(typed.length)
  return { stored, origin, unknownPlace }
}

/** `公式第 5 个字符有误：…`, counted from 1 in what the user sees, in the words of the backend. */
function problemAt(typed: string, index: number, what: string): FormulaInputProblem {
  const position = countCharacters(typed.slice(0, index)) + 1
  return { message: `公式第 ${position} 个字符有误：${what}`, index, end: wordEnd(typed, index), incomplete: false }
}

/** A name, number or reference as a whole, otherwise one character. */
function wordEnd(typed: string, index: number): number {
  const word = /^(?:[\wＡ-Ｚａ-ｚ０-９＿]+|\{[\w-]+\}|.)/u.exec(typed.slice(index))
  return index + (word?.[0].length ?? 0)
}

/** Reads what the user typed: what to store, or what is wrong and where. Types and directions are left to the backend. */
export function checkFormulaInput(template: ReportTemplate, typed: string): FormulaInputCheck {
  const refused = (error: FormulaInputProblem): FormulaInputCheck => ({ expression: null, error, missing: null })
  if (typed.includes('\0')) return refused({ message: '公式不能包含空字符（NUL）', index: null, end: null, incomplete: false })

  const { stored, origin, unknownPlace } = toStored(template, typed)
  const unknown = unknownPlace && problemAt(typed, unknownPlace.index, unknownPlace.reason)
  try {
    parseFormula(stored)
  } catch (e) {
    if (!(e instanceof FormulaSyntaxError)) throw e
    // The first one from the left: what comes after it often only follows from it.
    const index = e.index === null ? null : origin[e.index]
    if (unknown && (index === null || unknown.index! <= index)) return refused(unknown)
    if (index === null) return refused({ message: e.message, index: null, end: null, incomplete: stripFormula(stored) === '' })
    if (!e.incomplete) return refused(problemAt(typed, index, e.message))
    const message = `公式在第 ${countCharacters(typed.slice(0, index))} 个字符后面没有写完：${e.message}`
    return refused({ message, index, end: index, incomplete: true })
  }
  if (unknown) return refused(unknown)

  const gone = formulaReferences(stored).find(({ cellId }) => !findCellById(template, cellId))
  return {
    expression: stripFormula(stored),
    error: null,
    missing: gone ? problemAt(typed, origin[gone.index], '引用的格子已经删除，请改成引用其他格子') : null,
  }
}
