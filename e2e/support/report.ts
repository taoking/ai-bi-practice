// Helpers for report E2E specs (#538, CR-008 Sprint 1, PRD US-96 / US-97):
// - Reads T1 expectations from `docs/03-设计/report-samples/valid/t1-group-detail-subtotal.json`
//   (same source of truth as backend/frontend contract tests and CR-008 §3.5).
// - Provides API builders for T1, limit triggers (QUERY_ROWS / RESULT_CELLS), and VALUE_NOT_UNIQUE.
// - Provides DOM reader (`readReportTable`) and strict T1 verifier (`assertT1ReportTable`), plus
//   real UI interactions (`buildT1InDesigner`) driving `/reports/new`.
import { readFileSync } from 'node:fs'
import { resolve } from 'node:path'
import { expect, type Locator, type Page } from '@playwright/test'
import type { Api } from './api'
import type { DatasetDto } from './chart'
import { REPO_ROOT, uniq } from './env'
import { fieldId } from './pivot'

// ---------- Contract sample expectations (no hard-coded business numbers) ----------

export interface T1GroupExpectation {
  city: string | null
  detailRows: number
  B4: string
  D4: number
  E4: number
}

export interface T1Expectation {
  leftParents: Record<string, string | null>
  queryCount: number
  rowCount: number
  columnCount: number
  groups: T1GroupExpectation[]
  total: { A5: string; D5: number; E5: number }
}

interface T1SampleFile {
  description: string
  expect: T1Expectation
  template: ReportTemplateDto
}

const T1_SAMPLE = JSON.parse(
  readFileSync(resolve(REPO_ROOT, 'docs/03-设计/report-samples/valid/t1-group-detail-subtotal.json'), 'utf8'),
) as T1SampleFile

export const T1_EXPECT: T1Expectation = T1_SAMPLE.expect
export const T1_TITLE = (
  T1_SAMPLE.template.cells.find((c) => c.row === 1 && c.column === 1)?.content as { text: string }
).text
export const T1_HEADERS = [1, 2, 3, 4, 5].map(
  (col) => (T1_SAMPLE.template.cells.find((c) => c.row === 2 && c.column === col)?.content as { text: string }).text,
)

// ---------- Report API DTOs ----------

export type ReportVisibility = 'UNPUBLISHED' | 'ALL_USERS'

export interface ReportDto {
  id: number
  name: string
  description: string | null
  visibility: ReportVisibility
  ownerId: number
  ownerName: string
  version: number
  createdAt: string
  updatedAt: string
}

export interface ReportPageDto {
  items: ReportDto[]
  page: number
  size: number
  total: number
}

export interface ReportParentDto {
  mode: 'AUTO' | 'NONE' | 'CELL'
  cellId?: string
}

export interface ReportFilterDto {
  fieldId: number
  operator: string
  values?: (string | number | boolean)[]
  parameterId?: string
  dateOffset?: { unit: 'DAY' | 'MONTH' | 'YEAR'; amount: number }
}

export interface ReportParameterDto {
  id: string
  name: string
  type: 'SINGLE_SELECT' | 'MULTI_SELECT' | 'DATE_RANGE' | 'MONTH'
  valueType?: 'STRING' | 'INTEGER' | 'DECIMAL' | 'BOOLEAN'
  required?: boolean
  optionSource?: { datasetId: number; fieldId: number }
  defaultValue?: { mode: 'FIXED'; value: unknown } | { mode: 'RELATIVE'; preset: string }
}

export interface ReportSourceDto {
  id: string
  name: string
  datasetId: number
  filters?: ReportFilterDto[]
  links?: { fieldId: number; cellId: string }[]
}

export type ReportTextPartDto = { type: 'LITERAL'; text: string } | { type: 'PARAMETER'; parameterId: string }

export type ReportCellContentDto =
  | { type: 'TEXT'; text: string; parts?: ReportTextPartDto[] }
  | { type: 'GROUP'; sourceId: string; fieldId: number; timeGrain?: string; direction?: 'ASC' | 'DESC' }
  | { type: 'DETAIL'; sourceId: string; fieldId: number; sorts: { fieldId: number; direction: 'ASC' | 'DESC' }[] }
  | { type: 'VALUE'; sourceId: string; fieldId: number }
  | { type: 'AGGREGATE'; sourceId: string; fieldId: number; aggregation: string }
  | { type: 'FORMULA'; expression: string }

export interface ReportCellDto {
  id: string
  row: number
  column: number
  rowSpan?: number
  columnSpan?: number
  expand?: 'DOWN' | 'RIGHT'
  leftParent?: ReportParentDto
  upParent?: ReportParentDto
  style?: {
    numberFormat?: { type: string; decimals?: number; grouping?: boolean }
    align?: string
    fontSize?: number
    bold?: boolean
    italic?: boolean
    color?: string
    backgroundColor?: string
    borders?: Record<string, { style: string; color?: string }>
  }
  content: ReportCellContentDto
}

export interface ReportTemplateDto {
  templateVersion: 1
  rowCount: number
  columnCount: number
  columnWidths?: { column: number; width: number }[]
  parameters?: ReportParameterDto[]
  sources: ReportSourceDto[]
  cells: ReportCellDto[]
}

export interface ReportTemplateDetailDto {
  id: number
  name: string
  description: string | null
  version: number
  template: ReportTemplateDto
}

export interface ReportResultDto {
  rowCount: number
  columnCount: number
  columnWidths?: (number | null)[]
  cells: {
    row: number
    column: number
    rowSpan?: number
    columnSpan?: number
    value: string | number | boolean | null
    style: number
  }[]
  styles: { dataType: string; timeGrain?: string; numberFormat?: { type: string; decimals?: number }; align?: string }[]
  notices: { code: string; message: string }[]
  generatedAt: string
}

// ---------- API builders ----------

/** Maps the contract T1 sample template onto a real `sales_orders` dataset's field IDs. */
export function buildT1Template(
  dataset: DatasetDto,
  options: { region?: string; dateFrom?: string; dateTo?: string; sourceName?: string } = {},
): ReportTemplateDto {
  const orderId = fieldId(dataset, 'order_id')
  const orderDate = fieldId(dataset, 'order_date')
  const region = fieldId(dataset, 'region')
  const city = fieldId(dataset, 'city')
  const customer = fieldId(dataset, 'customer_name')
  const amount = fieldId(dataset, 'amount')

  return {
    templateVersion: 1,
    rowCount: 5,
    columnCount: 5,
    sources: [
      {
        id: 's1',
        name: options.sourceName ?? '订单',
        datasetId: dataset.id,
        filters: [
          {
            fieldId: orderDate,
            operator: 'BETWEEN',
            values: [options.dateFrom ?? '2026-06-01', options.dateTo ?? '2026-06-30'],
          },
          {
            fieldId: region,
            operator: 'EQ',
            values: [options.region ?? '华东'],
          },
        ],
      },
    ],
    cells: [
      { id: 'c-a1', row: 1, column: 1, content: { type: 'TEXT', text: T1_TITLE } },
      { id: 'c-a2', row: 2, column: 1, content: { type: 'TEXT', text: T1_HEADERS[0] } },
      { id: 'c-b2', row: 2, column: 2, content: { type: 'TEXT', text: T1_HEADERS[1] } },
      { id: 'c-c2', row: 2, column: 3, content: { type: 'TEXT', text: T1_HEADERS[2] } },
      { id: 'c-d2', row: 2, column: 4, content: { type: 'TEXT', text: T1_HEADERS[3] } },
      { id: 'c-e2', row: 2, column: 5, content: { type: 'TEXT', text: T1_HEADERS[4] } },
      {
        id: 'c-a3',
        row: 3,
        column: 1,
        expand: 'DOWN',
        content: { type: 'GROUP', sourceId: 's1', fieldId: city, direction: 'ASC' },
      },
      {
        id: 'c-b3',
        row: 3,
        column: 2,
        expand: 'DOWN',
        content: {
          type: 'DETAIL',
          sourceId: 's1',
          fieldId: orderId,
          sorts: [
            { fieldId: orderDate, direction: 'ASC' },
            { fieldId: orderId, direction: 'ASC' },
          ],
        },
      },
      { id: 'c-c3', row: 3, column: 3, content: { type: 'VALUE', sourceId: 's1', fieldId: orderDate } },
      { id: 'c-d3', row: 3, column: 4, content: { type: 'VALUE', sourceId: 's1', fieldId: customer } },
      { id: 'c-e3', row: 3, column: 5, content: { type: 'VALUE', sourceId: 's1', fieldId: amount } },
      { id: 'c-b4', row: 4, column: 2, content: { type: 'TEXT', text: '小计' } },
      {
        id: 'c-d4',
        row: 4,
        column: 4,
        leftParent: { mode: 'CELL', cellId: 'c-a3' },
        content: { type: 'AGGREGATE', sourceId: 's1', fieldId: customer, aggregation: 'COUNT_DISTINCT' },
      },
      {
        id: 'c-e4',
        row: 4,
        column: 5,
        leftParent: { mode: 'CELL', cellId: 'c-a3' },
        content: { type: 'AGGREGATE', sourceId: 's1', fieldId: amount, aggregation: 'SUM' },
      },
      { id: 'c-a5', row: 5, column: 1, content: { type: 'TEXT', text: '总计' } },
      {
        id: 'c-d5',
        row: 5,
        column: 4,
        content: { type: 'AGGREGATE', sourceId: 's1', fieldId: customer, aggregation: 'COUNT_DISTINCT' },
      },
      {
        id: 'c-e5',
        row: 5,
        column: 5,
        content: { type: 'AGGREGATE', sourceId: 's1', fieldId: amount, aggregation: 'SUM' },
      },
    ],
  }
}

/**
 * Unfiltered `DETAIL(order_id)` over `sales_orders` (10,952 rows > default BI_QUERY_MAX_ROWS = 10,000),
 * deterministically triggering 422 `REPORT_TOO_LARGE` (`limit: 'QUERY_ROWS'`).
 */
export function buildQueryRowsOverflowTemplate(dataset: DatasetDto): ReportTemplateDto {
  const orderId = fieldId(dataset, 'order_id')
  return {
    templateVersion: 1,
    rowCount: 2,
    columnCount: 2,
    sources: [{ id: 's1', name: '全量订单', datasetId: dataset.id, filters: [] }],
    cells: [
      { id: 'c-a1', row: 1, column: 1, content: { type: 'TEXT', text: '订单号' } },
      {
        id: 'c-a2',
        row: 2,
        column: 1,
        expand: 'DOWN',
        content: {
          type: 'DETAIL',
          sourceId: 's1',
          fieldId: orderId,
          sorts: [{ fieldId: orderId, direction: 'ASC' }],
        },
      },
    ],
  }
}

/**
 * Filtered `DETAIL(order_id)` (2026-01-01..2026-12-31, 2,732 rows < 10,000) placed inside a 50-column
 * template so `(2,732 + 1) * 50 = 136,650 > 100,000`, deterministically triggering
 * 422 `REPORT_TOO_LARGE` (`limit: 'RESULT_CELLS'`).
 */
export function buildResultCellsOverflowTemplate(dataset: DatasetDto): ReportTemplateDto {
  const orderId = fieldId(dataset, 'order_id')
  const orderDate = fieldId(dataset, 'order_date')
  return {
    templateVersion: 1,
    rowCount: 2,
    columnCount: 50,
    sources: [
      {
        id: 's1',
        name: '2026订单',
        datasetId: dataset.id,
        filters: [{ fieldId: orderDate, operator: 'BETWEEN', values: ['2026-01-01', '2026-12-31'] }],
      },
    ],
    cells: [
      { id: 'c-a1', row: 1, column: 1, content: { type: 'TEXT', text: '订单号' } },
      {
        id: 'c-a2',
        row: 2,
        column: 1,
        expand: 'DOWN',
        content: {
          type: 'DETAIL',
          sourceId: 's1',
          fieldId: orderId,
          sorts: [{ fieldId: orderId, direction: 'ASC' }],
        },
      },
    ],
  }
}

/** Valid to save, but triggers runtime 422 `REPORT_DATA_INVALID` (`VALUE_NOT_UNIQUE`): region has multiple cities. */
export function buildValueNotUniqueTemplate(dataset: DatasetDto): ReportTemplateDto {
  const region = fieldId(dataset, 'region')
  const city = fieldId(dataset, 'city')
  return {
    templateVersion: 1,
    rowCount: 2,
    columnCount: 2,
    sources: [{ id: 's1', name: '订单', datasetId: dataset.id, filters: [] }],
    cells: [
      { id: 'c-a1', row: 1, column: 1, content: { type: 'TEXT', text: '区域' } },
      { id: 'c-b1', row: 1, column: 2, content: { type: 'TEXT', text: '城市' } },
      {
        id: 'c-a2',
        row: 2,
        column: 1,
        expand: 'DOWN',
        content: { type: 'GROUP', sourceId: 's1', fieldId: region, direction: 'ASC' },
      },
      { id: 'c-b2', row: 2, column: 2, content: { type: 'VALUE', sourceId: 's1', fieldId: city } },
    ],
  }
}

export async function createReportApi(
  api: Api,
  template: ReportTemplateDto,
  name = uniq('e2e-report-'),
  description?: string,
): Promise<ReportDto> {
  const res = await api.post('/api/reports', {
    name,
    ...(description !== undefined ? { description } : {}),
    template,
  })
  expect(res.status(), `create report ${name}: ${await res.text()}`).toBe(201)
  return (await res.json()) as ReportDto
}

// ---------- DOM table reader & T1 assertions ----------

export interface RenderedCell {
  row: number
  col: number
  rowSpan: number
  colSpan: number
  text: string
}

export interface RenderedReportTable {
  rowCount: number
  columnCount: number
  /** Rendered cells keyed by "row:col" (anchors only; covered merged slots are omitted). */
  anchors: Map<string, RenderedCell>
  /** Dense text grid where merged cells fill only their anchor; covered slots are `null`. */
  matrix: (string | null)[][]
}

/** Reads `[data-testid="report-table"]` from the DOM, preserving rowSpan/colSpan metadata. */
export async function readReportTable(scope: Page | Locator): Promise<RenderedReportTable> {
  const table = scope.getByTestId('report-table')
  await expect(table).toBeVisible()
  const raw = await table.evaluate((el) => {
    const trs = Array.from(el.querySelectorAll('tbody > tr'))
    const cells: { row: number; col: number; rowSpan: number; colSpan: number; text: string }[] = []
    let maxCol = 0
    for (const tr of trs) {
      const tds = Array.from(tr.querySelectorAll('td'))
      for (const td of tds) {
        const row = Number(td.getAttribute('data-row'))
        const col = Number(td.getAttribute('data-col'))
        const rowSpan = Number(td.getAttribute('rowspan') ?? '1')
        const colSpan = Number(td.getAttribute('colspan') ?? '1')
        maxCol = Math.max(maxCol, col + colSpan - 1)
        cells.push({ row, col, rowSpan, colSpan, text: (td.textContent ?? '').trim() })
      }
    }
    return { rowCount: trs.length, columnCount: maxCol, cells }
  })

  return tableOf(raw.rowCount, raw.columnCount, raw.cells)
}

/** Same shape for what the page shows, what the API returns and what a file holds. */
export function tableOf(rowCount: number, columnCount: number, cells: RenderedCell[]): RenderedReportTable {
  const anchors = new Map<string, RenderedCell>()
  const matrix: (string | null)[][] = Array.from({ length: rowCount }, () =>
    Array.from({ length: columnCount }, () => null),
  )
  for (const cell of cells) {
    anchors.set(`${cell.row}:${cell.col}`, cell)
    matrix[cell.row - 1][cell.col - 1] = cell.text
  }
  return { rowCount, columnCount, anchors, matrix }
}

/** `3` → `C` */
export function columnName(column: number): string {
  return column > 26 ? columnName(Math.floor((column - 1) / 26)) + columnName(((column - 1) % 26) + 1) : String.fromCharCode(64 + column)
}

export interface T1DetailRow {
  orderId: string
  orderDate: string
  customer: string
  amount: string
}

/**
 * Verifies a rendered T1 table against `T1_EXPECT` (CR-008 §3.5 / contract sample):
 * - Dimensions (150 x 5), title, headers;
 * - All 4 city groups (empty city last; Chinese sort order not hard-coded across DB collations);
 * - City cell `rowSpan` equals the group's detail row count;
 * - Detail rows are ordered by `(order_date ASC, order_id ASC)`, within 2026-06, sum to subtotal,
 *   and have distinct customer count matching subtotal;
 * - Every group has "小计" in column B and exact subtotal numbers;
 * - Final row has "总计" in column A and exact grand total numbers.
 * Returns the per-city detail rows so PG / MySQL / MariaDB can be cross-checked row-for-row.
 */
export function assertT1ReportTable(table: RenderedReportTable, context: string): Map<string, T1DetailRow[]> {
  expect(table.rowCount, `${context}: rowCount`).toBe(T1_EXPECT.rowCount)
  expect(table.columnCount, `${context}: columnCount`).toBe(T1_EXPECT.columnCount)
  expect(table.matrix[0][0], `${context}: title`).toBe(T1_TITLE)
  expect(table.matrix[1], `${context}: headers`).toEqual(T1_HEADERS)

  const expectedByCity = new Map(T1_EXPECT.groups.map((g) => [g.city ?? '', g]))
  const detailsByCity = new Map<string, T1DetailRow[]>()
  const seenCities: string[] = []
  const allCustomers = new Set<string>()
  let grandTotalCents = 0

  let row = 3
  const lastGroupEnd = table.rowCount - 1
  while (row <= lastGroupEnd) {
    const cityCell = table.anchors.get(`${row}:1`)
    expect(cityCell, `${context}: city anchor at row ${row}`).toBeDefined()
    const cityKey = cityCell!.text
    const expectedGroup = expectedByCity.get(cityKey)
    expect(expectedGroup, `${context}: unexpected city group "${cityKey}" at row ${row}`).toBeDefined()
    expect(cityCell!.rowSpan, `${context}: city "${cityKey}" rowSpan`).toBe(expectedGroup!.detailRows)
    seenCities.push(cityKey)

    const rows: T1DetailRow[] = []
    const groupCustomers = new Set<string>()
    let groupCents = 0
    for (let i = 0; i < expectedGroup!.detailRows; i++) {
      const r = row + i
      const line = table.matrix[r - 1]
      const detail: T1DetailRow = {
        orderId: line[1] ?? '',
        orderDate: line[2] ?? '',
        customer: line[3] ?? '',
        amount: line[4] ?? '',
      }
      expect(detail.orderId, `${context}: orderId at row ${r}`).toMatch(/^\d+$/)
      expect(detail.orderDate >= '2026-06-01' && detail.orderDate <= '2026-06-30',
        `${context}: orderDate "${detail.orderDate}" at row ${r} in 2026-06`).toBe(true)
      expect(detail.customer.length, `${context}: customer at row ${r}`).toBeGreaterThan(0)
      const amt = Number(detail.amount)
      expect(Number.isFinite(amt), `${context}: numeric amount "${detail.amount}" at row ${r}`).toBe(true)
      if (i > 0) {
        const prev = rows[i - 1]
        const inOrder =
          prev.orderDate < detail.orderDate ||
          (prev.orderDate === detail.orderDate && Number(prev.orderId) <= Number(detail.orderId))
        expect(inOrder, `${context}: detail sort order at row ${r} (${prev.orderDate}/${prev.orderId} <= ${detail.orderDate}/${detail.orderId})`).toBe(true)
      }
      groupCustomers.add(detail.customer)
      allCustomers.add(detail.customer)
      groupCents += Math.round(amt * 100)
      rows.push(detail)
    }
    detailsByCity.set(cityKey, rows)

    // Subtotal row right after this group's detail rows.
    const subRow = row + expectedGroup!.detailRows
    const subLine = table.matrix[subRow - 1]
    expect(subLine[1], `${context}: "${cityKey}" subtotal label (B4)`).toBe(expectedGroup!.B4)
    expect(subLine[3], `${context}: "${cityKey}" subtotal distinct customers (D4)`).toBe(String(expectedGroup!.D4))
    expect(subLine[4], `${context}: "${cityKey}" subtotal amount (E4)`).toBe(String(expectedGroup!.E4))
    expect(groupCustomers.size, `${context}: "${cityKey}" detail distinct customers match subtotal`).toBe(expectedGroup!.D4)
    expect(groupCents, `${context}: "${cityKey}" detail sum matches subtotal`).toBe(Math.round(expectedGroup!.E4 * 100))
    grandTotalCents += groupCents

    row = subRow + 1
  }

  // All 4 groups must appear once, with NULL city last (ASC/DESC nulls last rule).
  expect(seenCities.length, `${context}: group count`).toBe(T1_EXPECT.groups.length)
  expect(new Set(seenCities), `${context}: exact city set`).toEqual(new Set(expectedByCity.keys()))
  expect(seenCities.at(-1), `${context}: empty city group must be last`).toBe('')

  // Final grand total row.
  const totalLine = table.matrix[table.rowCount - 1]
  expect(totalLine[0], `${context}: total label (A5)`).toBe(T1_EXPECT.total.A5)
  expect(totalLine[3], `${context}: total distinct customers (D5)`).toBe(String(T1_EXPECT.total.D5))
  expect(totalLine[4], `${context}: total amount (E5)`).toBe(String(T1_EXPECT.total.E5))
  expect(allCustomers.size, `${context}: detail total distinct customers`).toBe(T1_EXPECT.total.D5)
  expect(grandTotalCents, `${context}: detail grand total sum`).toBe(Math.round(T1_EXPECT.total.E5 * 100))

  return detailsByCity
}

// ---------- Designer UI interaction helpers ----------

export async function selectGridCell(page: Page, coord: string): Promise<void> {
  await page.locator(`[data-testid="report-design-table"] td[data-coord="${coord}"]`).click()
  await expect(page.locator('[data-test="selected-coord"]')).toHaveText(coord)
}

export async function setGridTextCell(page: Page, coord: string, text: string): Promise<void> {
  await selectGridCell(page, coord)
  const input = page.locator('[data-test="text-editor-input"] input, input[data-test="text-editor-input"]')
  await input.fill(text)
  await expect(page.locator(`[data-testid="report-design-table"] td[data-coord="${coord}"] [data-test="cell-text"]`)).toHaveText(text)
}

export async function pickVisibleOption(page: Page, locator: Locator): Promise<void> {
  await expect(locator).toBeVisible()
  await locator.click()
}

export async function addReportSourceInUi(page: Page, dataset: DatasetDto, sourceName: string): Promise<void> {
  await page.locator('[data-test="add-source-btn"]').click()
  await expect(page.locator('[data-test="add-source-form"]')).toBeVisible()
  const dsSelect = page.locator('[data-test="new-source-dataset-select"]')
  await dsSelect.click()
  await dsSelect.locator('input').fill(dataset.name)
  await pickVisibleOption(page, page.locator(`[data-test="dataset-option-${dataset.id}"]:visible`))
  const nameInput = page.locator('[data-test="new-source-name-input"] input, input[data-test="new-source-name-input"]')
  await nameInput.fill(sourceName)
  await page.locator('[data-test="confirm-add-source"]').click()
  const card = page.locator('[data-test="active-source-card"]')
  await expect(card.locator('input[data-test="source-name-input"], [data-test="source-name-input"] input')).toHaveValue(sourceName)
  // Only there with the fields of the dataset, which are not requested again for a second source of the same one.
  await expect(card.locator('[data-test="add-source-filter-select"]')).toBeVisible()
}

export async function setCellKindInUi(
  page: Page,
  coord: string,
  kind: 'EMPTY' | 'TEXT' | 'GROUP' | 'DETAIL' | 'VALUE' | 'AGGREGATE' | 'FORMULA',
): Promise<void> {
  await selectGridCell(page, coord)
  await page.locator('[data-test="cell-kind-select"]').click()
  await pickVisibleOption(page, page.locator(`[data-test="kind-opt-${kind}"]:visible`))
}

export async function setCellFieldInUi(page: Page, targetFieldId: number): Promise<void> {
  await page.locator('[data-test="cell-field-select"]').click()
  await pickVisibleOption(page, page.locator(`[data-test="field-opt-${targetFieldId}"]:visible`))
}

export async function setCellAggregateInUi(page: Page, aggregation: string): Promise<void> {
  await page.locator('[data-test="aggregate-select"]').click()
  await pickVisibleOption(page, page.locator(`[data-test="agg-opt-${aggregation}"]:visible`))
}

export async function setLeftParentCellInUi(page: Page, coordPrefix: string): Promise<void> {
  await page.locator('[data-test="left-parent-mode-select"]').click()
  await pickVisibleOption(page, page.locator('[data-test="parent-mode-CELL"]:visible'))
  await page.locator('[data-test="left-parent-cell-select"]').click()
  await pickVisibleOption(
    page,
    page.locator('.el-select-dropdown__item:visible').filter({ hasText: new RegExp(`^${coordPrefix}\\s*·`) }).first(),
  )
}

/** Common starting point for the wizard and the manual designer. */
export async function prepareT1(page: Page, dataset: DatasetDto): Promise<void> {
  const orderDate = fieldId(dataset, 'order_date')
  const region = fieldId(dataset, 'region')
  // 1. Resize default 8×6 grid down to 5×5 so result is exactly 150×5 like T1 sample.
  await expect(page.locator('[data-test="grid-dimensions"]')).toHaveText('8 行 × 6 列')
  for (let row = 8; row >= 6; row--) {
    await selectGridCell(page, `A${row}`)
    await page.locator('[data-test="delete-row"]').click()
  }
  await selectGridCell(page, 'F1')
  await page.locator('[data-test="delete-col"]').click()
  await expect(page.locator('[data-test="grid-dimensions"]')).toHaveText('5 行 × 5 列')

  // 2. Add data source "订单" and configure the two fixed filters.
  await addReportSourceInUi(page, dataset, '订单')

  // Filter 1: order_date BETWEEN 2026-06-01 and 2026-06-30.
  await page.locator('[data-test="add-source-filter-select"]').click()
  await pickVisibleOption(page, page.locator(`[data-test="filter-add-field-${orderDate}"]:visible`))
  const filter0 = page.locator('[data-test="source-filter-item"][data-filter-index="0"]')
  await expect(filter0).toBeVisible()
  await filter0.locator('[data-test="filter-operator-select"]').click()
  await pickVisibleOption(page, page.locator('[data-test="op-BETWEEN"]:visible'))
  const startInput = filter0.getByPlaceholder('开始')
  await startInput.click()
  await startInput.fill('2026-06-01')
  await startInput.press('Enter')
  const endInput = filter0.getByPlaceholder('结束')
  await endInput.click()
  await endInput.fill('2026-06-30')
  await endInput.press('Enter')

  // Filter 2: region EQ 华东.
  await page.locator('[data-test="add-source-filter-select"]').click()
  await pickVisibleOption(page, page.locator(`[data-test="filter-add-field-${region}"]:visible`))
  const filter1 = page.locator('[data-test="source-filter-item"][data-filter-index="1"]')
  await expect(filter1).toBeVisible()
  // Default operator for STRING is EQ; verify and enter "华东".
  await filter1.locator('[data-test="filter-value-input"] input, input[data-test="filter-value-input"]').fill('华东')
}

/**
 * Builds the full T1 report through the `/reports/new` UI:
 * - Resizes grid from default 8×6 to 5×5;
 * - Adds `sales_orders` source + 2 fixed filters (`order_date BETWEEN 2026-06-01..2026-06-30`, `region = 华东`);
 * - Configures title, headers, GROUP(city), DETAIL(order_id sorted by order_date, order_id),
 *   VALUE(order_date / customer_name / amount), subtotal TEXT("小计" with AUTO leftParent → A3) &
 *   AGGREGATEs (manual leftParent → A3), and grand total row.
 */
export async function buildT1InDesigner(page: Page, dataset: DatasetDto): Promise<void> {
  const orderId = fieldId(dataset, 'order_id')
  const orderDate = fieldId(dataset, 'order_date')
  const city = fieldId(dataset, 'city')
  const customer = fieldId(dataset, 'customer_name')
  const amount = fieldId(dataset, 'amount')

  await prepareT1(page, dataset)

  // 3. Static title, headers, subtotal/total text cells.
  await setGridTextCell(page, 'A1', T1_TITLE)
  const cols = ['A', 'B', 'C', 'D', 'E'] as const
  for (let i = 0; i < cols.length; i++) {
    await setGridTextCell(page, `${cols[i]}2`, T1_HEADERS[i])
  }

  // 4. Row 3: A3 = GROUP(city) DOWN ASC, B3 = DETAIL(order_id) sorted by order_date ASC & order_id ASC, C3..E3 = VALUE.
  await setCellKindInUi(page, 'A3', 'GROUP')
  await setCellFieldInUi(page, city)

  await setCellKindInUi(page, 'B3', 'DETAIL')
  await setCellFieldInUi(page, orderId)
  // Configure DETAIL sorts: sort[0] = order_date ASC, sort[1] = order_id ASC.
  const orderDateLabel = dataset.fields.find((f) => f.columnName === 'order_date')!.displayName
  const orderIdLabel = dataset.fields.find((f) => f.columnName === 'order_id')!.displayName
  const sortItems = page.locator('[data-test="detail-sort-item"]')
  await expect(sortItems).toHaveCount(1)
  await sortItems.nth(0).locator('[data-test="detail-sort-field"]').click()
  await pickVisibleOption(
    page,
    page.locator('.el-select-dropdown__item:visible').filter({ hasText: new RegExp(`^${orderDateLabel}$`) }).first(),
  )
  await page.locator('[data-test="add-detail-sort"]').click()
  await expect(sortItems).toHaveCount(2)
  await sortItems.nth(1).locator('[data-test="detail-sort-field"]').click()
  await pickVisibleOption(
    page,
    page.locator('.el-select-dropdown__item:visible').filter({ hasText: new RegExp(`^${orderIdLabel}$`) }).first(),
  )

  for (const [coord, fid] of [
    ['C3', orderDate],
    ['D3', customer],
    ['E3', amount],
  ] as const) {
    await setCellKindInUi(page, coord, 'VALUE')
    await setCellFieldInUi(page, fid)
  }

  // 5. Row 4 (subtotal): D4 = COUNT_DISTINCT(customer_name) leftParent A3, E4 = SUM(amount) leftParent A3,
  //    B4 = TEXT("小计") keeping leftParent AUTO (automatically follows D4's leftParent A3).
  await setCellKindInUi(page, 'D4', 'AGGREGATE')
  await setCellFieldInUi(page, customer)
  await setCellAggregateInUi(page, 'COUNT_DISTINCT')
  await setLeftParentCellInUi(page, 'A3')

  await setCellKindInUi(page, 'E4', 'AGGREGATE')
  await setCellFieldInUi(page, amount)
  await setCellAggregateInUi(page, 'SUM')
  await setLeftParentCellInUi(page, 'A3')

  await setGridTextCell(page, 'B4', '小计')
  await expect(page.locator('[data-test="inspector-parent"]')).toContainText('自动 → A3')
  await expect(page.locator('[data-test="auto-parent-right-bound-hint"]')).toBeVisible()

  // 6. Row 5 (grand total): A5 = TEXT("总计"), D5 = COUNT_DISTINCT(customer_name), E5 = SUM(amount), all AUTO → 无.
  await setGridTextCell(page, 'A5', '总计')
  await setCellKindInUi(page, 'D5', 'AGGREGATE')
  await setCellFieldInUi(page, customer)
  await setCellAggregateInUi(page, 'COUNT_DISTINCT')
  await expect(page.locator('[data-test="inspector-parent"]')).toContainText('自动 → 无')

  await setCellKindInUi(page, 'E5', 'AGGREGATE')
  await setCellFieldInUi(page, amount)
  await setCellAggregateInUi(page, 'SUM')
  await expect(page.locator('[data-test="inspector-parent"]')).toContainText('自动 → 无')
}
