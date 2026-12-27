// Reports with several sources and formulas (#594, CR-008 §5.4 and §5.5): T3 and T4 with the numbers they have to show,
// and short ways to change the formulas of a contract sample. The numbers come from SQL in sample-pg; where an order
// matters that differs between the databases (running sums over cities), from the order shown and the numbers of the SQL.
import { expect, type APIResponse } from '@playwright/test'
import { Api, seedUser } from './api'
import type { SampleDb } from './env'
import {
  tableOf,
  type RenderedReportTable,
  type ReportCellDto,
  type ReportResultDto,
  type ReportTemplateDto,
} from './report'
import { orders, resultTable, sampleSource, shown } from './reportCases'

// ---------- Templates ----------

const PLACE = /"[^"]*"|\b([A-Z]{1,2})(\d{1,3})\b/g

/** `C3 / D3 - 1` as the samples store it: `{c-c3} / {c-d3} - 1`. Texts in quotes stay. */
export function stored(formula: string): string {
  return formula.replace(PLACE, (all: string, column?: string, row?: string) => (column ? `{c-${column.toLowerCase()}${row}}` : all))
}

/** A formula cell for a template whose IDs go by the place, like those of the samples: `E4`, parent `A3`. */
export function formulaCell(place: string, formula: string, leftParent?: string): ReportCellDto {
  const [, letter, row] = /^([A-Z])(\d+)$/.exec(place)!
  return {
    id: `c-${place.toLowerCase()}`,
    row: Number(row),
    column: letter.charCodeAt(0) - 64,
    ...(leftParent ? { leftParent: { mode: 'CELL', cellId: `c-${leftParent.toLowerCase()}` } } : {}),
    content: { type: 'FORMULA', expression: stored(formula) },
  }
}

/** The template with these cells instead of what is there; larger where needed. */
export function withCells(template: ReportTemplateDto, cells: ReportCellDto[]): ReportTemplateDto {
  const ids = new Set(cells.map((c) => c.id))
  return {
    ...template,
    rowCount: Math.max(template.rowCount, ...cells.map((c) => c.row)),
    columnCount: Math.max(template.columnCount, ...cells.map((c) => c.column)),
    cells: [...template.cells.filter((c) => !ids.has(c.id)), ...cells],
  }
}

/** An editor with a sample database of each kind that is asked for, made when it is. */
export async function reportAuthor(prefix: string) {
  const admin = await Api.admin()
  const user = await seedUser(admin, 'EDITOR', prefix)
  const api = await Api.login(user.username, user.password)
  return {
    admin, user, api,
    source: async (db: SampleDb) => (await sampleSource(admin, api, db, prefix)).datasets,
    dispose: () => Promise.all([api.dispose(), admin.dispose()]),
  }
}

// ---------- Results ----------

export function previewReport(api: Api, template: ReportTemplateDto): Promise<APIResponse> {
  return api.post('/api/reports/preview', { template })
}

export interface Previewed {
  table: RenderedReportTable
  /** Text of every place, with that of a merged cell in all of its places. */
  grid: string[][]
  notices: ReportResultDto['notices']
}

export async function previewed(api: Api, template: ReportTemplateDto): Promise<Previewed> {
  const res = await previewReport(api, template)
  expect(res.status(), await res.text()).toBe(200)
  const result = (await res.json()) as ReportResultDto
  const table = resultTable(result)
  return { table, grid: filled(table), notices: result.notices }
}

export function filled(table: RenderedReportTable): string[][] {
  const grid = table.matrix.map((line) => line.map((text) => text ?? ''))
  for (const { row, col, rowSpan, colSpan, text } of table.anchors.values()) {
    for (let r = row; r < row + rowSpan; r++) for (let c = col; c < col + colSpan; c++) grid[r - 1][c - 1] = text
  }
  return grid
}

/** The table without a row and a column, which have to be blank. */
export function withoutBlank(table: RenderedReportTable, row: number, column: number): RenderedReportTable {
  const own = [...table.anchors.values()].filter((c) => c.row === row || c.col === column)
  expect(own.map((c) => c.text).filter((t) => t !== ''), `row ${row} and column ${column} are blank`).toEqual([])
  return tableOf(table.rowCount - 1, table.columnCount - 1, [...table.anchors.values()]
    .filter((c) => c.row !== row && c.col !== column)
    .map((c) => ({ ...c, row: c.row > row ? c.row - 1 : c.row, col: c.col > column ? c.col - 1 : c.col })))
}

// ---------- SQL ----------

/** As a report writes a number: at most 8 decimals, no zeros at the end, no exponent. */
export const exact = (sql: string) => `trim_scale(round(${sql}, 8))::text`
/** As `0.0%` shows it. */
export const percent = (sql: string) => `round((${sql}) * 100, 1) || '%'`

/** Sum of the numbers up to each one, without errors of binary fractions. */
export function runningSums(numbers: string[]): string[] {
  let cents = 0
  return numbers.map((n) => shown((cents += Math.round(Number(n) * 100)) / 100))
}

export function sumOf(numbers: string[]): string {
  return runningSums(numbers).at(-1) ?? ''
}

export function monthBefore(month: string, months = 1): string {
  const [year, number] = month.split('-').map(Number)
  return new Date(Date.UTC(year, number - 1 - months, 1)).toISOString().slice(0, 7)
}

// ---------- T3 ----------

export const T3_HEADERS = ['区域', '负责人', '本月', '上月', '环比', '占比', '客户数']

export interface T3Data {
  /** By region: manager, this month, last month, change, share, customers. */
  regions: Record<string, string[]>
  total: string[]
}

/** Changes and shares as stored, or as `0.0%` shows them. `without`: a region that this month has no orders of. */
export function expectedT3(month: string, format: 'stored' | 'percent' = 'stored', without = ''): T3Data {
  const ratio = format === 'stored' ? exact : percent
  type Row = { region: string | null; manager: string | null; cur: string; prev: string; change: string; share: string; customers: number }
  const rows = orders<Row>(
    `WITH o AS (
       SELECT *, to_char(order_date, 'YYYY-MM') = '${month}' AND region <> '${without}' AS cur,
         to_char(order_date, 'YYYY-MM') = '${monthBefore(month)}' AS prev FROM {orders}
     ), s AS (
       SELECT region, sum(amount) FILTER (WHERE cur) AS cur, sum(amount) FILTER (WHERE prev) AS prev,
         count(DISTINCT customer_name) FILTER (WHERE cur) AS customers FROM o GROUP BY ROLLUP (region)
     )
     SELECT r.region_name AS region, r.manager, ${exact('s.cur')} AS cur, ${exact('s.prev')} AS prev,
       ${ratio('s.cur / nullif(s.prev, 0) - 1')} AS change,
       CASE WHEN r.region_name IS NOT NULL THEN ${ratio('s.cur / (SELECT cur FROM s WHERE region IS NULL)')} END AS share,
       coalesce(s.customers, 0) AS customers
     FROM s FULL JOIN {regions} r ON r.region_name = s.region WHERE s.region IS NULL OR r.region_name IS NOT NULL`,
  )
  const line = (r: Row) => [r.manager, r.cur, r.prev, r.change, r.share, r.customers].map(shown)
  return {
    regions: Object.fromEntries(rows.filter((r) => r.region !== null).map((r) => [r.region, line(r)])),
    total: line(rows.find((r) => r.region === null)!),
  }
}

/** Reads a T3 table back into data; fails where the layout is not the one of CR-008 §3.5. */
export function readT3(table: RenderedReportTable, title: string): T3Data {
  const [heading, headers, ...lines] = filled(table)
  expect(heading).toEqual([title, ...T3_HEADERS.slice(1).map(() => '')])
  expect(headers).toEqual(T3_HEADERS)
  const [label, ...total] = lines.pop()!
  expect(label).toBe('合计')
  const regions = Object.fromEntries(lines.map(([region, ...values]) => [region, values]))
  expect(Object.keys(regions), 'each region once').toHaveLength(lines.length)
  return { regions, total }
}

// ---------- T4 ----------

export interface T4Data {
  amount: string
  orders: string
  /** Month, sales, change on the month before, sum so far; by month. */
  months: string[][]
  /** Sales and share by category. */
  categories: Record<string, string[]>
}

export function expectedT4(year: number, format: 'stored' | 'percent' = 'stored'): T4Data {
  const ratio = format === 'stored' ? exact : percent
  const from = `FROM {orders} WHERE extract(year FROM order_date) = ${year}`
  const [total] = orders<{ amount: string; orders: number }>(`SELECT ${exact('sum(amount)')} AS amount, count(*) AS orders ${from}`)
  type Month = { month: string; amount: string; change: string | null; total: string }
  // Joined by the month, not with `lag`: that would be the row before.
  const months = orders<Month>(
    `WITH m AS (SELECT date_trunc('month', order_date) AS month, sum(amount) AS amount ${from} GROUP BY 1)
     SELECT to_char(m.month, 'YYYY-MM') AS month, ${exact('m.amount')} AS amount,
       ${ratio('m.amount / nullif(p.amount, 0) - 1')} AS change,
       ${exact('(SELECT sum(amount) FROM m b WHERE b.month <= m.month)')} AS total
     FROM m LEFT JOIN m p ON p.month = m.month - interval '1 month' ORDER BY m.month`,
  )
  const categories = orders<{ category: string; amount: string; share: string }>(
    `SELECT category, ${exact('sum(amount)')} AS amount, ${ratio(`sum(amount) / (SELECT sum(amount) ${from})`)} AS share
     ${from} GROUP BY category`,
  )
  return {
    amount: total.amount,
    orders: shown(total.orders),
    months: months.map((m) => [m.month, m.amount, shown(m.change), m.total]),
    categories: Object.fromEntries(categories.map((c) => [c.category, [c.amount, c.share]])),
  }
}

/** Reads a T4 table back into data; fails where the layout is not the one of CR-008 §3.5. */
export function readT4(table: RenderedReportTable): T4Data {
  expect(table.columnCount).toBe(8)
  const [top, headers, ...lines] = filled(table)
  expect(top).toEqual(['销售额', top[1], '', '订单数', top[4], '', '', ''])
  expect(headers).toEqual(['月份', '销售额', '环比', '累计', '', '品类', '销售额', '占比'])
  expect(lines.pop()).toEqual(['制表人：报表组', '', '', '', '', '', '', ''])
  expect(lines.map((l) => l[4]).join(''), 'the column between the blocks is blank').toBe('')
  // The shorter block is filled up with blank cells below.
  const block = (from: number, to: number) => {
    const own = lines.map((l) => l.slice(from, to))
    const end = own.findIndex((l) => l.every((t) => t === ''))
    if (end >= 0) expect(own.slice(end).flat().join('')).toBe('')
    return end < 0 ? own : own.slice(0, end)
  }
  const months = block(0, 4).map(([month, ...rest]) => [month.replace(/^(\d{4}-\d\d)-01$/, '$1'), ...rest])
  return {
    amount: top[1],
    orders: top[4],
    months,
    categories: Object.fromEntries(block(5, 8).map(([category, ...rest]) => [category, rest])),
  }
}
