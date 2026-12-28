// Pivot tables (US-53, #444): expected tables from `sales_orders.pivots` of expected.json, and the
// table the page really shows, read cell by cell from the DOM. Neither side adds anything up.
import { expect, type Locator, type Page } from '@playwright/test'
import type { Api } from './api'
import { formatExpectedNumber, waitForChartReady, type ChartDto, type DatasetDto } from './chart'
import { EXPECTED, uniq, type ExpectedPivot } from './env'
import { openToAll } from './visibility'

type Key = string | boolean | null
type PivotName = keyof typeof EXPECTED.sales_orders.pivots

/** One line of the table. `path` is the text of its row headers, from the outside in. */
export interface PivotLine {
  kind: 'row' | 'subtotal' | 'total'
  path: string[]
  /** Texts of the values: every measure of the first column, then of the next; the row total last. */
  cells: string[]
}

export interface PivotTable {
  /** Texts of the headers above each column of values, from the outside in, the measure last. */
  columns: string[][]
  lines: PivotLine[]
}

export const TOTAL = '总计'
export const SUBTOTAL = ' 小计'
export const CONTINUED = '（续）'
export const NOT_RETURNED = '未返回'

/** The measures of expected.json's pivots, as fields of a chart spec and as column headers. */
export const PIVOT_MEASURES = [
  { column: 'amount', aggregation: 'SUM', header: 'amount（求和）' },
  { column: 'order_date', aggregation: 'COUNT_DISTINCT', header: 'order_date（去重计数）' },
  { column: 'quantity', aggregation: 'AVG', header: 'quantity（平均值）' },
  { column: 'customer_name', aggregation: 'COUNT_DISTINCT', header: 'customer_name（去重计数）' },
] as const

const GRAINS: Record<string, 'YEAR' | 'QUARTER'> = { order_date: 'YEAR', order_time: 'QUARTER' }

function keyText(dimension: string, key: Key): string {
  if (key === null) return '—'
  if (typeof key === 'boolean') return key ? '是' : '否'
  if (GRAINS[dimension] === 'YEAR') return key.slice(0, 4)
  if (GRAINS[dimension] === 'QUARTER') return `${key.slice(0, 4)} Q${(Number(key.slice(5, 7)) + 2) / 3}`
  return key
}

export const fieldId = (dataset: DatasetDto, column: string): number => {
  const field = dataset.fields.find((f) => f.columnName === column)
  expect(field, `dataset has field ${column}`).toBeDefined()
  return field!.id
}

export const measure = (dataset: DatasetDto, column: string, aggregation: string) => ({
  fieldId: fieldId(dataset, column),
  aggregation,
})

/** Spec of the pivot table that expected.json describes, with the default options. */
export function pivotSpec(dataset: DatasetDto, name: PivotName, extra: Record<string, unknown> = {}) {
  const pivot = EXPECTED.sales_orders.pivots[name]
  const dimension = (column: string) => ({
    fieldId: fieldId(dataset, column),
    ...(GRAINS[column] ? { timeGrain: GRAINS[column] } : {}),
  })
  return {
    specVersion: 1,
    datasetId: dataset.id,
    chartType: 'PIVOT',
    dimensions: pivot.row_dimensions.map(dimension),
    series: pivot.column_dimensions.map(dimension),
    measures: PIVOT_MEASURES.map((m) => measure(dataset, m.column, m.aggregation)),
    filters: [],
    sorts: [],
    ...extra,
  }
}

export async function createChartApi(api: Api, prefix: string, spec: Record<string, unknown>): Promise<ChartDto> {
  const res = await api.post('/api/charts', { name: uniq(prefix), spec })
  expect(res.status(), await res.text()).toBe(201)
  return (await res.json()) as ChartDto
}

/** A new chart that other people than its owner and the ADMINs are to see. */
export async function createPublicChartApi(api: Api, prefix: string, spec: Record<string, unknown>): Promise<ChartDto> {
  return openToAll(api, 'charts', await createChartApi(api, prefix, spec))
}

// ---------- expected ----------

function levelRows(pivot: ExpectedPivot, rowDimensions: number, byColumns: boolean) {
  const level = pivot.levels.find((l) => l.row_dimensions === rowDimensions && l.by_columns === byColumns)
  if (!level) throw new Error(`expected.json: pivot without level ${rowDimensions}, ${byColumns}`)
  const keys = rowDimensions + (byColumns ? pivot.column_dimensions.length : 0)
  return level.rows.map((row) => ({ keys: row.slice(0, keys) as Key[], values: row.slice(keys) }))
}

/**
 * The same pivot after filtering its first row dimension to `value`: totals over all rows become
 * those of that one group, which expected.json has as a level of its own.
 */
export function filterFirstRow(pivot: ExpectedPivot, value: Key): ExpectedPivot {
  const of = (rowDimensions: number, byColumns: boolean) =>
    pivot.levels.find((l) => l.row_dimensions === rowDimensions && l.by_columns === byColumns)!
      .rows.filter((row) => row[0] === value)
  return {
    ...pivot,
    levels: pivot.levels.map((l) => ({
      ...l,
      rows: l.row_dimensions > 0
        ? of(l.row_dimensions, l.by_columns)
        : of(1, l.by_columns).map((row) => row.slice(1)),
    })),
  }
}

/** The same pivot after filtering its only column dimension to `value`: the row totals become that column. */
export function filterColumn(pivot: ExpectedPivot, value: Key): ExpectedPivot {
  expect(pivot.column_dimensions).toHaveLength(1)
  return {
    ...pivot,
    levels: pivot.levels.map((l) => {
      const at = l.row_dimensions
      const rows = pivot.levels.find((o) => o.row_dimensions === at && o.by_columns)!
        .rows.filter((row) => row[at] === value)
      return { ...l, rows: l.by_columns ? rows : rows.map((row) => row.filter((_, i) => i !== at)) }
    }),
  }
}

/** The whole table (every page) with the default options, in the order of expected.json. */
export function expectedPivotTable(pivot: ExpectedPivot): PivotTable {
  const depth = pivot.row_dimensions.length
  const columnKeys = levelRows(pivot, 0, true).map(({ keys }) => keys)
  const text = (values: ExpectedPivot['levels'][number]['rows'][number]) => values.map((v) => formatExpectedNumber(Number(v)))
  /** Cells of the line whose row keys are `keys`; blank where there is no data. */
  const cells = (rowKeys: Key[]): string[] => {
    const at = (byColumns: boolean, keys: Key[]) =>
      levelRows(pivot, rowKeys.length, byColumns).find((r) => JSON.stringify(r.keys) === JSON.stringify(keys))
    return [
      ...columnKeys.flatMap((columns) => {
        const cell = at(true, [...rowKeys, ...columns])
        return cell ? text(cell.values) : PIVOT_MEASURES.map(() => '')
      }),
      ...text(at(false, rowKeys)!.values),
    ]
  }
  const path = (keys: Key[]) => keys.map((key, i) => keyText(pivot.row_dimensions[i], key))

  const rows = levelRows(pivot, depth, false).map(({ keys }) => keys)
  const lines: PivotLine[] = []
  rows.forEach((keys, i) => {
    lines.push({ kind: 'row', path: path(keys), cells: cells(keys) })
    for (let level = depth - 1; level > 0; level--) {
      const group = keys.slice(0, level)
      const next = rows[i + 1]?.slice(0, level)
      if (next && JSON.stringify(next) === JSON.stringify(group)) continue
      const names = path(group)
      lines.push({ kind: 'subtotal', path: [...names.slice(0, -1), names.at(-1)! + SUBTOTAL], cells: cells(group) })
    }
  })
  lines.push({ kind: 'total', path: [TOTAL], cells: cells([]) })
  const headers = PIVOT_MEASURES.map((m) => m.header)
  return {
    columns: [
      ...columnKeys.flatMap((keys) =>
        headers.map((h) => [...keys.map((key, i) => keyText(pivot.column_dimensions[i], key)), h])),
      ...headers.map((h) => [TOTAL, h]),
    ],
    lines,
  }
}

// ---------- shown ----------

/** The page of the table that is shown, with merged headers spread over the lines they belong to. */
export async function readPivotTable(root: Page | Locator): Promise<PivotTable> {
  await waitForChartReady(root)
  return root.getByTestId('pivot-table').locator('table').evaluate((table) => {
    const text = (cell: Element) => (cell.textContent ?? '').trim()
    // Header rows: spread colspan and rowspan over the columns of values.
    const headerRows = [...table.querySelectorAll('thead tr')]
    const columns: string[][] = []
    headerRows.forEach((tr) => {
      let at = 0
      tr.querySelectorAll('[data-testid="pivot-column"], [data-testid="pivot-measure"]').forEach((th) => {
        for (let i = 0; i < (th as HTMLTableCellElement).colSpan; i++) (columns[at++] ??= []).push(text(th))
      })
    })
    // Row headers: a cell stays open for `rowSpan` lines.
    const depth = table.querySelectorAll('thead [data-testid="pivot-dimension"]').length
    const open: { text: string; left: number }[] = []
    const lines = [...table.querySelectorAll('tbody tr, tfoot tr')].map((tr) => {
      const own = [...tr.querySelectorAll('th')]
      const width = own.reduce((sum, th) => sum + th.colSpan, 0)
      const path = open.slice(0, depth - width).map((header) => {
        if (header.left-- <= 0) throw new Error('row header does not reach this line')
        return header.text
      })
      let level = depth - width
      for (const th of own) {
        path.push(text(th))
        open[level] = { text: text(th), left: th.rowSpan - 1 }
        level += th.colSpan
      }
      return {
        kind: (tr as HTMLElement).dataset.testid!.replace('pivot-', '') as 'row' | 'subtotal' | 'total',
        path,
        cells: [...tr.querySelectorAll('td')].map(text),
      }
    })
    return { columns, lines }
  })
}

/** Lines or columns in the order US-53 promises on every database: groups in one piece, NULL last. */
function expectGrouped(paths: string[][], context: string): void {
  const seen = new Set<string>()
  paths.forEach((path, i) => path.forEach((name, level) => {
    const group = path.slice(0, level + 1).join(' / ')
    const parent = path.slice(0, level).join(' / ')
    const previous = paths[i - 1]
    if (previous?.slice(0, level + 1).join(' / ') === group) return
    expect(seen.has(group), `${context}: ${group} in one piece`).toBe(false)
    seen.add(group)
    if (previous && previous.slice(0, level).join(' / ') === parent) {
      expect(previous[level], `${context}: NULL last, before ${group}`).not.toBe('—')
    }
  }))
}

/**
 * Compares a whole table (one page) with expected.json where the databases sort the keys (Chinese
 * text) differently: every cell under its own headers, and of the order only what US-53 promises
 * everywhere: groups in one piece, their subtotals right after them, NULL last, the totals last.
 */
export function expectSamePivot(actual: PivotTable, expected: PivotTable, context: string): void {
  const flat = ({ columns, lines }: PivotTable) =>
    lines
      .flatMap((line) => {
        expect(line.cells, `${context}: ${line.path.join(' / ')} has a cell for every column`).toHaveLength(columns.length)
        return line.cells.map((cell, i) => `${line.kind} ${line.path.join(' / ')} | ${columns[i].join(' / ')} = ${cell}`)
      })
      .sort()
  expect(flat(actual), `${context}: cells, subtotals and totals`).toEqual(flat(expected))

  const totalsFrom = actual.columns.length - PIVOT_MEASURES.length
  expect(actual.columns.slice(totalsFrom).every((c) => c[0] === TOTAL), `${context}: row totals last`).toBe(true)
  expectGrouped(actual.columns.slice(0, totalsFrom).map((c) => c.slice(0, -1)), `${context}, columns`)

  const rows = actual.lines.filter((l) => l.kind === 'row').map((l) => l.path)
  expectGrouped(rows, `${context}, rows`)
  const order = rows.flatMap((path, i) => {
    const ended = [path]
    for (let level = path.length - 1; level > 0; level--) {
      const group = path.slice(0, level)
      if (rows[i + 1]?.slice(0, level).join(' / ') === group.join(' / ')) break
      ended.push([...group.slice(0, -1), group.at(-1)! + SUBTOTAL])
    }
    return ended
  })
  expect(actual.lines.map((l) => l.path), `${context}: a subtotal right after each group, the total last`)
    .toEqual([...order, [TOTAL]])
}
