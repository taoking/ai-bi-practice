// Reads an exported `.xlsx` the way a spreadsheet program stores it (#564, CR-008 §6.3): cell types, formulas, number
// formats, merges, widths. Reads the XML parts directly, because the usual libraries hide what has to be checked here
// (whether text is text or a formula, `quotePrefix`) and the backend writes the file with POI, so POI cannot check it.
import { XMLParser } from 'fast-xml-parser'
import { strFromU8, unzipSync } from 'fflate'
import { expect } from '@playwright/test'
import { SERVER_TIME_ZONE, serverDay } from './env'
import { columnName, type RenderedReportTable, tableOf } from './report'

export interface XlsxCell {
  row: number
  column: number
  type: 'number' | 'text' | 'boolean' | 'blank'
  /** Numbers as stored, not as shown. */
  value: number | string | boolean | null
  /** Excel format code, e.g. `General` or `0.0%`. */
  format: string
  /** Excel's own mark for "this is text", what a typed leading apostrophe sets. */
  quotePrefix: boolean
}

export interface XlsxSheet {
  name: string
  cells: Map<string, XlsxCell>
  /** `A1:D1` */
  merges: string[]
  /** Width in characters by column number. */
  columnWidths: Map<number, number>
}

const LISTS = new Set(['row', 'c', 'si', 'r', 'xf', 'numFmt', 'mergeCell', 'col', 'sheet', 'font', 'fill', 'border'])
const xml = new XMLParser({
  ignoreAttributes: false,
  attributeNamePrefix: '@',
  parseTagValue: false,
  parseAttributeValue: false,
  trimValues: false,
  isArray: (name) => LISTS.has(name),
})

type Node = Record<string, any> // eslint-disable-line @typescript-eslint/no-explicit-any

/** Built-in format codes this file may meet (ECMA-376 18.8.30). */
const BUILT_IN_FORMATS: Readonly<Record<number, string>> = {
  0: 'General', 1: '0', 2: '0.00', 3: '#,##0', 4: '#,##0.00', 9: '0%', 10: '0.00%',
}

function textOf(node: unknown): string {
  if (node === undefined || node === null) return ''
  return typeof node === 'object' ? String((node as Node)['#text'] ?? '') : String(node)
}

/** `<t>` of a plain string, or all runs of a rich one. */
function stringItem(item: Node | undefined): string {
  if (!item) return ''
  return item.r ? (item.r as Node[]).map((run) => textOf(run.t)).join('') : textOf(item.t)
}

function position(ref: string): { row: number; column: number } {
  const [, letters, digits] = /^([A-Z]+)(\d+)$/.exec(ref) ?? []
  expect(letters, `cell reference ${ref}`).toBeTruthy()
  return { row: Number(digits), column: [...letters].reduce((n, c) => n * 26 + c.charCodeAt(0) - 64, 0) }
}

/** The only sheet of the file. Fails when anything in it could be calculated or fetched by a spreadsheet program. */
export function readXlsx(file: Uint8Array, headerRows?: readonly [number, number]): XlsxSheet {
  const parts = unzipSync(file)
  const part = (name: string): string => {
    expect(Object.keys(parts), 'parts of the xlsx file').toContain(name)
    return strFromU8(parts[name])
  }
  const active = Object.keys(parts).filter((n) => /externalLinks|vbaProject|embeddings|connections|calcChain/i.test(n))
  expect(active, 'the file has no macros, links or calculations').toEqual([])

  const workbook = xml.parse(part('xl/workbook.xml')).workbook as Node
  const sheets = workbook.sheets.sheet as Node[]
  expect(sheets, 'one sheet').toHaveLength(1)
  if (headerRows) {
    // Only this sheet's exact, absolute print-title range may be a defined name.
    const [from, to] = headerRows
    const name = String(sheets[0]['@name'])
    const quoted = "'" + name.replaceAll("'", "''") + "'"
    const range = '!$' + from + ':$' + to
    const ref = workbook.definedNames?.definedName?.['#text']
    const prefixes = /^[A-Za-z_][A-Za-z0-9_.]*$/.test(name) ? [quoted, name] : [quoted]
    expect(prefixes.map((prefix) => prefix + range)).toContain(ref)
    expect(workbook.definedNames).toEqual({
      definedName: { '@name': '_xlnm.Print_Titles', '@localSheetId': '0', '#text': ref },
    })
  } else {
    expect(workbook.definedNames, 'no defined names').toBeUndefined()
  }

  const styles = xml.parse(part('xl/styles.xml')).styleSheet as Node
  const custom = new Map<number, string>(
    ((styles.numFmts?.numFmt ?? []) as Node[]).map((f) => [Number(f['@numFmtId']), String(f['@formatCode'])]),
  )
  const formats = (styles.cellXfs.xf as Node[]).map((xf) => {
    const id = Number(xf['@numFmtId'] ?? 0)
    const format = custom.get(id) ?? BUILT_IN_FORMATS[id]
    expect(format, `number format ${id}`).toBeDefined()
    return { format, quotePrefix: ['1', 'true'].includes(String(xf['@quotePrefix'])) }
  })
  const shared = parts['xl/sharedStrings.xml']
    ? ((xml.parse(part('xl/sharedStrings.xml')).sst.si ?? []) as Node[]).map(stringItem)
    : []

  const sheetXml = part('xl/worksheets/sheet1.xml')
  expect(sheetXml, 'the sheet has no formulas and no links').not.toMatch(/<(\w+:)?(f|hyperlink)[\s/>]/)
  const sheet = xml.parse(sheetXml).worksheet as Node
  const cells = new Map<string, XlsxCell>()
  for (const row of (sheet.sheetData?.row ?? []) as Node[]) {
    for (const c of (row.c ?? []) as Node[]) {
      const ref = String(c['@r'])
      const style = formats[Number(c['@s'] ?? 0)]
      const cell = { ...position(ref), ...style }
      const kind = String(c['@t'] ?? 'n')
      if (kind === 'inlineStr') cells.set(ref, { ...cell, type: 'text', value: stringItem(c.is) })
      else if (kind === 's') cells.set(ref, { ...cell, type: 'text', value: shared[Number(c.v)] })
      else if (kind === 'b') cells.set(ref, { ...cell, type: 'boolean', value: textOf(c.v) === '1' })
      else {
        expect(kind, `type of ${ref}`).toBe('n')
        const raw = textOf(c.v)
        cells.set(ref, raw === '' ? { ...cell, type: 'blank', value: null } : { ...cell, type: 'number', value: Number(raw) })
      }
    }
  }

  const columnWidths = new Map<number, number>()
  for (const col of (sheet.cols?.col ?? []) as Node[]) {
    for (let i = Number(col['@min']); i <= Number(col['@max']); i++) columnWidths.set(i, Number(col['@width']))
  }
  return {
    name: String(sheets[0]['@name']),
    cells,
    merges: ((sheet.mergeCells?.mergeCell ?? []) as Node[]).map((m) => String(m['@ref'])),
    columnWidths,
  }
}

const FETCHED_AT = '取数时间：'

/** Day of an Excel date serial. */
function isoDate(serial: number): string {
  return new Date(Date.UTC(1899, 11, 30) + serial * 86_400_000).toISOString().slice(0, 10)
}

export interface ExportedReport {
  sheet: XlsxSheet
  /** The report itself, without the lines below it. Numbers as stored, dates as `YYYY-MM-DD`. */
  table: RenderedReportTable
  /** Lines below the report; the first one is the query time. */
  footer: string[]
  /** From the footer. */
  generatedAt: Date
  /** Its date as written in the footer, in the zone of the server. */
  generatedDay: string
}

/** Splits the file into the report, which starts at A1, and the lines after the blank row below it (PRD US-97). */
export function readExport(file: Uint8Array, headerRows?: readonly [number, number]): ExportedReport {
  const sheet = readXlsx(file, headerRows)
  const cells = [...sheet.cells.values()]
  const first = cells.filter((c) => c.column === 1 && String(c.value ?? '').startsWith(FETCHED_AT)).at(-1)
  expect(first, 'line with the query time').toBeDefined()
  const start = first!.row
  expect(cells.filter((c) => c.row === start - 1), 'blank row between the report and the query time').toEqual([])
  const footer = cells.filter((c) => c.row >= start)
  for (const cell of footer) expect(cell, 'footer line').toMatchObject({ column: 1, type: 'text' })

  const [, day, time, zone, offset] =
    /^取数时间：(\d{4}-\d\d-\d\d) (\d\d:\d\d:\d\d)（([^，]+)，UTC([+-]\d\d:\d\d)）$/.exec(String(first!.value)) ?? []
  expect(zone, `query time with the time zone of the server: ${first!.value}`).toBe(SERVER_TIME_ZONE)
  const generatedAt = new Date(`${day}T${time}${offset}`)
  expect(serverDay(generatedAt), `date and offset belong to that zone: ${first!.value}`).toBe(day)

  const spans = new Map(
    sheet.merges.map((ref) => {
      const [from, to] = ref.split(':').map(position)
      return [`${from.row}:${from.column}`, { rowSpan: to.row - from.row + 1, colSpan: to.column - from.column + 1 }]
    }),
  )
  const columnCount = Math.max(...sheet.columnWidths.keys())
  const table = tableOf(start - 2, columnCount, cells.filter((c) => c.row < start).map((c) => ({
    row: c.row,
    col: c.column,
    ...(spans.get(`${c.row}:${c.column}`) ?? { rowSpan: 1, colSpan: 1 }),
    text: c.value === null ? '' : c.type === 'number' && c.format === 'yyyy-mm-dd' ? isoDate(c.value as number) : String(c.value),
  })))
  return { sheet, table, footer: footer.map((c) => String(c.value)), generatedAt, generatedDay: day }
}

export function xlsxCell(sheet: XlsxSheet, row: number, column: number): XlsxCell {
  const cell = sheet.cells.get(`${columnName(column)}${row}`)
  expect(cell, `cell ${columnName(column)}${row} of the file`).toBeDefined()
  return cell!
}

/** Excel stores widths in characters of 7 pixels. */
export function widthInPixels(sheet: XlsxSheet, column: number): number {
  return (sheet.columnWidths.get(column) ?? 0) * 7
}

/** Resolve style indices in the actual sheet, including cells hidden by a merge. */
export function readPrintLayout(file: Uint8Array) {
  const parts = unzipSync(file)
  const sheet = xml.parse(strFromU8(parts['xl/worksheets/sheet1.xml'])).worksheet as Node
  const styles = xml.parse(strFromU8(parts['xl/styles.xml'])).styleSheet as Node
  const refs = new Map<string, Node>()
  for (const row of sheet.sheetData.row) {
    for (const cell of row.c ?? []) refs.set(cell['@r'], styles.cellXfs.xf[Number(cell['@s'] ?? 0)])
  }
  return {
    setup: sheet.pageSetup, margins: sheet.pageMargins, fit: sheet.sheetPr.pageSetUpPr,
    footer: sheet.headerFooter.oddFooter, options: sheet.printOptions,
    style(ref: string) {
      const xf = refs.get(ref)!
      expect(xf, ref).toBeDefined()
      return {
        font: styles.fonts.font[Number(xf['@fontId'])],
        fill: styles.fills.fill[Number(xf['@fillId'])].patternFill,
        border: styles.borders.border[Number(xf['@borderId'])],
      }
    },
  }
}
