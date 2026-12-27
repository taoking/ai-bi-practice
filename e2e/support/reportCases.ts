// Report cases of v2.0 Sprint 2 (#564): the contract samples on real datasets, what they have to show, and publishing
// and exporting through the API. The numbers come from SQL written here and run in sample-pg, never from a report;
// `sample-data/verify.py` checks that the three sample databases hold the same rows.
import { readdirSync, readFileSync } from 'node:fs'
import { resolve } from 'node:path'
import { expect, type APIResponse } from '@playwright/test'
import type { Api } from './api'
import { createSyncedSampleDatasource, createTableDatasetApi, type DatasetDto } from './chart'
import { EXPECTED, REPO_ROOT, samplePgSql, type SampleDb } from './env'
import { fieldId } from './pivot'
import {
  tableOf,
  type RenderedReportTable,
  type ReportDto,
  type ReportResultDto,
  type ReportTemplateDetailDto,
  type ReportTemplateDto,
} from './report'
import { readExport, type ExportedReport } from './xlsx'

// ---------- Contract samples ----------

const SAMPLES = resolve(REPO_ROOT, 'docs/03-设计/report-samples')

function readJson<T>(path: string): T {
  return JSON.parse(readFileSync(resolve(SAMPLES, path), 'utf8')) as T
}

const FIXTURE = readJson<{
  datasets: { id: number; table: string; fields: { id: number; columnName: string }[] }[]
}>('dataset-fixture.json')

export interface ReportSample {
  requires?: string[]
  expect: {
    rowCount?: number
    columnCount?: number
    total?: number
    reason?: string
    cellId?: string
    relatedCellId?: string
  }
  template: ReportTemplateDto
}

export function reportSample(name: string): ReportSample {
  return readJson<ReportSample>(`${name}.json`)
}

/** The names, sorted, of all samples in `invalid/` that need one of these features. */
export function refusedSamples(...features: string[]): string[] {
  return readdirSync(resolve(SAMPLES, 'invalid'))
    .filter((file) => file.endsWith('.json'))
    .map((file) => file.slice(0, -'.json'.length))
    .filter((name) => reportSample(`invalid/${name}`).requires?.some((r) => features.includes(r)))
    .sort()
}

/** The datasets that stand in for the tables of the samples. */
export interface SampleDatasets {
  orders: DatasetDto
  regions: DatasetDto
}

export async function createSampleDatasets(
  api: Api, ds: { id: number; schema: string }, regionsDs: { id: number; schema: string } = ds,
): Promise<SampleDatasets> {
  return {
    orders: await createTableDatasetApi(api, ds.id, ds.schema, 'sales_orders'),
    regions: await createTableDatasetApi(api, regionsDs.id, regionsDs.schema, 'regions'),
  }
}

/** A datasource of `db` and the two datasets on it, made by `owner`. */
export async function sampleSource(admin: Api, owner: Api, db: SampleDb, prefix: string) {
  const ds = await createSyncedSampleDatasource(admin, db, prefix)
  return { ds, datasets: await createSampleDatasets(owner, ds) }
}

function replaceIds<T>(template: T, idOf: (key: 'datasetId' | 'fieldId', id: number) => number): T {
  return JSON.parse(JSON.stringify(template), (key, value: unknown) =>
    (key === 'datasetId' || key === 'fieldId') && typeof value === 'number' ? idOf(key, value) : value,
  ) as T
}

/** A sample template with the IDs of real datasets. IDs that no sample dataset has stay as they are. */
export function onDatasets(template: ReportTemplateDto, target: SampleDatasets): ReportTemplateDto {
  const ids = { datasetId: new Map<number, number>(), fieldId: new Map<number, number>() }
  for (const { id, table, fields } of FIXTURE.datasets) {
    const dataset = table === 'regions' ? target.regions : target.orders
    ids.datasetId.set(id, dataset.id)
    for (const field of fields) {
      const real = dataset.fields.find((f) => f.columnName === field.columnName)
      if (real) ids.fieldId.set(field.id, real.id)
    }
  }
  return replaceIds(template, (key, id) => ids[key].get(id) ?? id)
}

/** The same template on the datasets of another database. */
export function moveTemplate(template: ReportTemplateDto, from: SampleDatasets, to: SampleDatasets): ReportTemplateDto {
  const datasets = new Map([[from.orders.id, to.orders.id], [from.regions.id, to.regions.id]])
  const fields = new Map(
    (['orders', 'regions'] as const).flatMap((k) => from[k].fields.map((f) => [f.id, fieldId(to[k], f.columnName)])),
  )
  return replaceIds(template, (key, id) => (key === 'datasetId' ? datasets : fields).get(id)!)
}

// ---------- Expected values ----------

/** Rows of a query in sample-pg, with `{orders}` and `{regions}` for the two tables. */
export function orders<T>(sql: string): T[] {
  const query = sql
    .replaceAll('{orders}', `"${EXPECTED.schema.pg}"."sales_orders"`)
    .replaceAll('{regions}', `"${EXPECTED.schema.pg}"."regions"`)
  return JSON.parse(samplePgSql(`SELECT coalesce(json_agg(q)::jsonb, '[]') FROM (${query}) q`).join('')) as T[]
}

/** How a report shows it without a number format. */
export function shown(value: string | number | boolean | null): string {
  return value === null ? '' : String(value)
}

export function quoted(value: string): string {
  return `'${value.replaceAll("'", "''")}'`
}

export interface T1Data {
  /** By city, `''` for orders without one. A detail row is order ID, date, customer, amount. */
  groups: Record<string, { details: string[][]; customers: string; amount: string }>
  customers: string
  amount: string
}

export function expectedT1(region: string, month: string): T1Data {
  const where = `WHERE region = ${quoted(region)} AND to_char(order_date, 'YYYY-MM') = ${quoted(month)}`
  const measures = 'count(DISTINCT customer_name) AS customers, sum(amount) AS amount'
  type Totals = { city: string | null; customers: number; amount: number | null }
  const groups: T1Data['groups'] = {}
  for (const t of orders<Totals>(`SELECT city, ${measures} FROM {orders} ${where} GROUP BY city`)) {
    groups[shown(t.city)] = { details: [], customers: shown(t.customers), amount: shown(t.amount) }
  }
  type Detail = { city: string | null; order_id: number; order_date: string; customer_name: string; amount: number }
  for (const d of orders<Detail>(
    `SELECT city, order_id, order_date, customer_name, amount FROM {orders} ${where} ORDER BY order_date, order_id`,
  )) {
    groups[shown(d.city)].details.push([shown(d.order_id), d.order_date, d.customer_name, shown(d.amount)])
  }
  const [total] = orders<Totals>(`SELECT ${measures} FROM {orders} ${where}`)
  return { groups, customers: shown(total.customers), amount: shown(total.amount) }
}

/** Reads a T1 table back into data; fails where the layout is not the one of CR-008 §3.5. */
export function readT1(table: RenderedReportTable, title: string): T1Data {
  expect(table.columnCount).toBe(5)
  expect(table.matrix[0][0]).toBe(title)
  expect(table.matrix[1], 'headers in row 2').toEqual(['城市', '订单号', '日期', '客户', '金额'])
  const groups: T1Data['groups'] = {}
  let row = 3
  while (row < table.rowCount) {
    const city = table.anchors.get(`${row}:1`)!
    expect(Object.keys(groups), `city of row ${row} shown once`).not.toContain(city.text)
    const lines = table.matrix.slice(row - 1, row - 1 + city.rowSpan)
    row += city.rowSpan
    const [, label, , customers, amount] = table.matrix[row - 1]
    expect(label, `label below "${city.text}"`).toBe('小计')
    groups[city.text] = { details: lines.map((l) => l.slice(1) as string[]), customers: customers!, amount: amount! }
    row++
  }
  if ('' in groups) expect(Object.keys(groups).at(-1), 'orders without a city come last').toBe('')
  const total = table.matrix[table.rowCount - 1]
  expect(total[0]).toBe('总计')
  return { groups, customers: total[3]!, amount: total[4]! }
}

export interface T2Data {
  quarters: string[]
  /** Values of a row: one per quarter, then the total of the row and, in the extended table, the average discount. */
  regions: Record<string, { cities: Record<string, string[]>; subtotal: string[] }>
  total: string[]
}

/** With `discount` the table has one more column, the average discount: as stored, or as `0.0%` shows it. */
export function expectedT2(discount?: 'stored' | 'percent'): T2Data {
  type Row = {
    region: string; city: string | null; quarter: string | null; amount: number; stored: number | null; percent: string | null
    all_regions: number; all_cities: number; all_quarters: number
  }
  const rows = orders<Row>(
    `SELECT region, city, quarter, sum(amount) AS amount,
       round(avg(discount), 8) AS stored, round(avg(discount) * 100, 1) || '%' AS percent,
       grouping(region) AS all_regions, grouping(city) AS all_cities, grouping(quarter) AS all_quarters
     FROM (SELECT *, to_char(order_date, 'YYYY "Q"Q') AS quarter FROM {orders}) o
     GROUP BY GROUPING SETS ((region, city, quarter), (region, city), (region, quarter), (region), (quarter), ())`,
  )
  const quarters = [...new Set(rows.filter((r) => r.all_quarters === 0).map((r) => r.quarter!))].sort()
  const line = (own: Row[]): string[] => {
    const all = own.find((r) => r.all_quarters === 1)!
    return [
      ...quarters.map((q) => shown(own.find((r) => r.all_quarters === 0 && r.quarter === q)?.amount ?? null)),
      shown(all.amount),
      ...(discount ? [shown(all[discount])] : []),
    ]
  }
  const regions: T2Data['regions'] = {}
  for (const { region } of rows.filter((r) => r.all_regions === 0 && r.all_cities === 1 && r.all_quarters === 1)) {
    const own = rows.filter((r) => r.region === region && r.all_regions === 0)
    const byCity = own.filter((r) => r.all_cities === 0)
    regions[region] = {
      cities: Object.fromEntries(
        [...new Set(byCity.map((r) => r.city))].map((city) => [shown(city), line(byCity.filter((r) => r.city === city))]),
      ),
      subtotal: line(own.filter((r) => r.all_cities === 1)),
    }
  }
  return { quarters, regions, total: line(rows.filter((r) => r.all_regions === 1)) }
}

/** Reads a T2 table back into data; fails where the layout is not the one of CR-008 §3.5. */
export function readT2(table: RenderedReportTable, title: string, extraHeaders: string[] = []): T2Data {
  const heading = table.anchors.get('1:1')!
  expect(heading.text).toBe(title)
  expect(heading.colSpan, 'the merged title is stretched over all quarters').toBe(table.columnCount - extraHeaders.length)
  const quarters = table.matrix[1].slice(2, table.columnCount - 1 - extraHeaders.length) as string[]
  expect(table.matrix[1]).toEqual(['区域', '城市', ...quarters, '合计', ...extraHeaders])

  const regions: T2Data['regions'] = {}
  let row = 3
  while (row < table.rowCount) {
    const region = table.anchors.get(`${row}:1`)!
    expect(Object.keys(regions), `region of row ${row} shown once`).not.toContain(region.text)
    const cities: Record<string, string[]> = {}
    for (const line of table.matrix.slice(row - 1, row - 1 + region.rowSpan)) cities[line[1]!] = line.slice(2) as string[]
    expect(Object.keys(cities), `cities of ${region.text}`).toHaveLength(region.rowSpan)
    if ('' in cities) expect(Object.keys(cities).at(-1), 'orders without a city come last').toBe('')
    row += region.rowSpan
    const [, label, ...subtotal] = table.matrix[row - 1]
    expect(label, `label below "${region.text}"`).toBe('小计')
    regions[region.text] = { cities, subtotal: subtotal as string[] }
    row++
  }
  const [label, , ...total] = table.matrix[table.rowCount - 1]
  expect(label).toBe('总计')
  return { quarters, regions, total: total as string[] }
}

export interface RegionQuarter { region: string; quarter: string; amount: string; orders: string }

export function expectedRegionQuarters(): RegionQuarter[] {
  return orders<{ region: string; quarter: string; amount: number; orders: number }>(
    `SELECT region, to_char(order_date, 'YYYY "Q"Q') AS quarter, sum(amount) AS amount, count(order_id) AS orders
     FROM {orders} GROUP BY 1, 2`,
  ).map((r) => ({ ...r, amount: shown(r.amount), orders: shown(r.orders) }))
}

/** Averages by region with 8 decimals, `''` for all orders. */
export function expectedAverages(): Record<string, number[]> {
  type Row = { region: string | null; amount: number; unit_price: number; quantity: number; discount: number }
  const rows = orders<Row>(
    `SELECT region, ${['amount', 'unit_price', 'quantity', 'discount'].map((c) => `round(avg(${c}), 8) AS ${c}`).join(', ')}
     FROM {orders} GROUP BY ROLLUP (region)`,
  )
  return Object.fromEntries(rows.map((r) => [r.region ?? '', [r.amount, r.unit_price, r.quantity, r.discount]]))
}

export function expectedAmountByRegion(regions: string[], month: string): Record<string, string> {
  const rows = orders<{ region: string; amount: number }>(
    `SELECT region, sum(amount) AS amount FROM {orders}
     WHERE region IN (${regions.map(quoted).join(', ')}) AND to_char(order_date, 'YYYY-MM') = ${quoted(month)} GROUP BY region`,
  )
  return Object.fromEntries(rows.map((r) => [r.region, shown(r.amount)]))
}

// ---------- API ----------

export type ReportParameterInput = Record<string, unknown>

export async function publishReport(api: Api, id: number): Promise<ReportDto> {
  return changeVisibility(api, id, 'publish')
}

export async function unpublishReport(api: Api, id: number): Promise<ReportDto> {
  return changeVisibility(api, id, 'unpublish')
}

async function changeVisibility(api: Api, id: number, action: 'publish' | 'unpublish'): Promise<ReportDto> {
  const { version } = await reportDetail(api, id)
  const res = await api.post(`/api/reports/${id}/${action}`, { version })
  expect(res.status(), `${action} report ${id}: ${await res.text()}`).toBe(200)
  const report = (await res.json()) as ReportDto
  expect(report).toMatchObject({ visibility: action === 'publish' ? 'ALL_USERS' : 'UNPUBLISHED', version: version + 1 })
  return report
}

export async function reportDetail(api: Api, id: number): Promise<ReportDto> {
  const res = await api.get(`/api/reports/${id}`)
  expect(res.status(), await res.text()).toBe(200)
  return (await res.json()) as ReportDto
}

export async function reportTemplate(api: Api, id: number): Promise<ReportTemplateDto> {
  const res = await api.get(`/api/reports/${id}/template`)
  expect(res.status(), await res.text()).toBe(200)
  return ((await res.json()) as ReportTemplateDetailDto).template
}

export async function renderReport(api: Api, id: number, parameters?: ReportParameterInput): Promise<ReportResultDto> {
  const res = await api.post(`/api/reports/${id}/render`, parameters ? { parameters } : {})
  expect(res.status(), `render report ${id}: ${await res.text()}`).toBe(200)
  return (await res.json()) as ReportResultDto
}

/** The plain values of a result, without the number formats of the page. */
export function resultTable(result: ReportResultDto): RenderedReportTable {
  return tableOf(result.rowCount, result.columnCount, result.cells.map((c) => ({
    row: c.row, col: c.column, rowSpan: c.rowSpan ?? 1, colSpan: c.columnSpan ?? 1, text: shown(c.value),
  })))
}

export const XLSX_TYPE = 'application/vnd.openxmlformats-officedocument.spreadsheetml.sheet'

export interface DownloadedReport extends ExportedReport {
  res: APIResponse
  /** From `Content-Disposition`. */
  filename: string
  bytes: number
}

export async function exportReport(
  api: Api, id: number, parameters?: ReportParameterInput, headerRows?: readonly [number, number],
): Promise<DownloadedReport> {
  const from = Date.now()
  const res = await api.post(`/api/reports/${id}/export`, parameters ? { parameters } : {})
  const body = await res.body()
  expect(res.status(), `export report ${id}: ${res.ok() ? '' : body.toString('utf8')}`).toBe(200)
  expect(res.headers()['content-type']).toBe(XLSX_TYPE)
  expect(res.headers()['cache-control']).toContain('no-store')
  const encoded = /^attachment; filename="[\x20-\x7e]+"; filename\*=UTF-8''([^;"\s]+)$/.exec(res.headers()['content-disposition'])
  expect(encoded, res.headers()['content-disposition']).not.toBeNull()
  const exported = readExport(body, headerRows)
  // Whole seconds in the file. Backend and host clocks are the same machine; allow for a little drift of its VM.
  expect(Math.abs(exported.generatedAt.getTime() - from), 'query time of the file').toBeLessThan(60_000)
  return { ...exported, res, filename: decodeURIComponent(encoded![1]), bytes: body.length }
}
