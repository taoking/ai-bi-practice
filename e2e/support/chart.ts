// Shared dataset / chart API helpers and chart assertions for Sprint 3–4 specs (#149, #190).
import { expect, type Locator, type Page } from '@playwright/test'
import type { Api } from './api'
import { waitForSyncSettled } from './datasource'
import { EXPECTED, sampleDb, uniq, type SampleDb, type SystemDataType } from './env'
import { sampleDatasourceCreated } from './grants'

export interface DatasetFieldDto {
  id: number
  columnName: string
  displayName: string
  dataType: SystemDataType
  role: 'DIMENSION' | 'MEASURE'
  defaultAggregation: string | null
  hidden: boolean
  description: string | null
  [k: string]: unknown
}

export interface DatasetDto {
  id: number
  name: string
  description: string | null
  kind: 'TABLE' | 'SQL'
  datasourceId: number
  datasourceName: string
  datasourceType: 'POSTGRESQL' | 'MYSQL' | 'MARIADB'
  source: { schema: string; table: string } | null
  sql?: string
  ownerId: number
  ownerName: string
  version: number
  updatedAt: string
  fields: DatasetFieldDto[]
  [k: string]: unknown
}

export interface FieldValuesDto {
  values: (string | number | boolean)[]
  truncated: boolean
}

export interface ResourceRefDto {
  type: 'DATASOURCE' | 'DATASET' | 'CHART' | 'DASHBOARD'
  id: number
  name: string
  ownerId: number
  ownerName: string
}

export interface ChartDto {
  id: number
  name: string
  description: string | null
  datasetId: number
  datasetName: string
  chartType: 'TABLE' | 'BAR' | 'LINE' | 'KPI' | 'PIE' | 'PIVOT'
  spec: Record<string, unknown>
  ownerId: number
  ownerName: string
  visibility: 'ALL_USERS' | 'SPECIFIC_USERS'
  version: number
  updatedAt: string
  [k: string]: unknown
}

export interface QueryResultDto {
  columns: {
    key: string
    label: string
    dataType: SystemDataType
    kind?: string
    /** Left out when there is none, never null (#458). */
    aggregation?: string
    timeGrain?: string
  }[]
  rows: (string | number | boolean | null)[][]
  rowCount: number
  truncated: boolean
  limit: number
}

const NUMBER_FORMAT = new Intl.NumberFormat('en-US', {
  maximumFractionDigits: 2,
  useGrouping: false,
})

/** Formats a numeric value the same way frontend `formatNumber` does (PRD US-24). */
export function formatExpectedNumber(n: number): string {
  return NUMBER_FORMAT.format(n)
}

/** Expected `sales_orders.by_region` rows sorted by `SUM(amount)` DESC (BAR default sort). */
export function expectedRegionAmounts(): { region: string; amount: number; formatted: string }[] {
  return [...EXPECTED.sales_orders.by_region]
    .map((r) => {
      const amount = Number(r.amount)
      return { region: r.region, amount, formatted: formatExpectedNumber(amount) }
    })
    .sort((a, b) => b.amount - a.amount)
}

/**
 * Creates a read-only sample datasource and waits until its automatic initial metadata sync succeeds. The editors
 * that the same session makes with `seedUser`, before or after, may use it.
 */
export async function createSyncedSampleDatasource(
  admin: Api,
  db: SampleDb,
  prefix = 'e2e-ds-',
  timezone = 'UTC',
): Promise<{ id: number; name: string; schema: string }> {
  const { expected: _e, ...conn } = sampleDb(db, 'reader')
  const ds = await createSyncedDatasource(admin, conn, uniq(`${prefix}${db}-`), timezone)
  return { ...ds, schema: EXPECTED.schema[db] }
}

/** The same for any database on the sample servers. */
export async function createSyncedDatasource(
  admin: Api,
  conn: { type: string; host: string; port: number; database: string; username: string; password: string },
  name: string,
  timezone = 'UTC',
): Promise<{ id: number; name: string }> {
  const res = await admin.post('/api/datasources', { name, ...conn, timezone })
  expect(res.status(), await res.text()).toBe(201)
  const ds = (await res.json()) as { id: number; name: string }
  const settled = await waitForSyncSettled(admin, ds.id)
  expect(settled.sync.status, `${name}: initial sync failed`).toBe('SUCCEEDED')
  await sampleDatasourceCreated(admin, ds.id)
  return { id: ds.id, name: ds.name }
}

/** Creates a single-table dataset via API and returns its full detail (with field IDs). */
export async function createTableDatasetApi(
  api: Api,
  datasourceId: number,
  schema: string,
  table: string,
  name = uniq(`e2e-dset-${table}-`),
): Promise<DatasetDto> {
  const res = await api.post('/api/datasets', { name, datasourceId, schema, table })
  expect(res.status(), await res.text()).toBe(201)
  return (await res.json()) as DatasetDto
}

/** Builds a valid BAR ChartSpec on `sales_orders`: X = `region`, measure = `SUM(amount)`. */
export function buildRegionAmountBarSpec(dataset: DatasetDto): Record<string, unknown> {
  const region = dataset.fields.find((f) => f.columnName === 'region')
  const amount = dataset.fields.find((f) => f.columnName === 'amount')
  expect(region, 'dataset has region field').toBeTruthy()
  expect(amount, 'dataset has amount field').toBeTruthy()
  return {
    specVersion: 1,
    datasetId: dataset.id,
    chartType: 'BAR',
    dimensions: [{ fieldId: region!.id }],
    measures: [{ fieldId: amount!.id, aggregation: 'SUM' }],
    series: [],
    filters: [],
    sorts: [],
    options: {
      orientation: 'VERTICAL',
      stacking: 'GROUPED',
      showLegend: true,
      showLabels: false,
    },
  }
}

/** Creates a saved BAR chart ("region × SUM(amount)") via API. */
export async function createRegionAmountBarChartApi(
  api: Api,
  dataset: DatasetDto,
  name = uniq('e2e-chart-region-'),
): Promise<ChartDto> {
  const res = await api.post('/api/charts', {
    name,
    spec: buildRegionAmountBarSpec(dataset),
  })
  expect(res.status(), await res.text()).toBe(201)
  return (await res.json()) as ChartDto
}

/**
 * Waits for ChartContainer to finish rendering using ONLY `data-render-state="ready"` (US-47).
 * Never uses fixed sleeps.
 */
export async function waitForChartReady(root: Page | Locator): Promise<void> {
  const container = root.getByTestId('chart-container')
  await expect(container).toBeVisible()
  await expect(container).toHaveAttribute('data-render-state', 'ready')
}

/** Asserts a QueryResult matches `sales_orders.by_region` (`region` + `SUM(amount)` in default DESC order). */
export function expectRegionAmountQueryResult(
  result: QueryResultDto,
  context: string,
  expected = expectedRegionAmounts(),
): void {
  expect(result.truncated, `${context}: truncated`).toBe(false)
  expect(result.rowCount, `${context}: rowCount`).toBe(expected.length)
  expect(result.columns, `${context}: columns`).toHaveLength(2)
  expect(result.columns[0], `${context}: dim column`).toMatchObject({ label: 'region', kind: 'DIMENSION' })
  expect(result.columns[1], `${context}: measure column`).toMatchObject({
    label: 'amount',
    kind: 'MEASURE',
    aggregation: 'SUM',
  })

  expect(result.rows, `${context}: rows`).toHaveLength(expected.length)
  const actual = result.rows.map(([region, amount]) => ({
    region: String(region),
    amount: Number(amount),
  }))
  expect(actual, `${context}: region amounts`).toEqual(
    expected.map(({ region, amount }) => ({ region, amount })),
  )
}

/**
 * Verifies the rendered ECharts bar chart canvas displays every expected region name and formatted
 * amount from `expected.json` by sweeping across the chart's bars and reading ECharts' axis tooltip.
 * Waits only for DOM / `data-render-state`, with zero fixed sleeps.
 */
export async function expectBarChartRenderedRegions(
  page: Page,
  context: string,
  expected = expectedRegionAmounts(),
  root: Page | Locator = page,
): Promise<void> {
  await waitForChartReady(root)
  const echart = root.getByTestId('chart-container').getByTestId('echart')
  const canvas = echart.locator('canvas').first()
  await expect(canvas).toBeVisible()
  await canvas.scrollIntoViewIfNeeded()
  const box = await canvas.boundingBox()
  expect(box, `${context}: canvas bounding box`).not.toBeNull()
  expect(box!.width, `${context}: canvas width`).toBeGreaterThan(100)
  expect(box!.height, `${context}: canvas height`).toBeGreaterThan(100)

  // ECharts axis tooltip renders as a direct child <div> inside [data-testid="echart"] when hovered.
  const tooltip = echart.locator(':scope > div').last()
  const observed = new Map<string, string>()
  const steps = 30
  const startX = box!.x + box!.width * 0.05
  const endX = box!.x + box!.width * 0.98
  const hoverY = box!.y + box!.height * 0.55

  for (let i = 0; i <= steps; i++) {
    const x = startX + ((endX - startX) * i) / steps
    await page.mouse.move(x, hoverY)
    const text = (await tooltip.textContent().catch(() => ''))?.trim() ?? ''
    if (!text) continue
    // axisTooltip format: `<region><br/><marker>amount（求和）：<number>`
    const match = /^(.+?)amount（求和）：([0-9.]+)$/.exec(text.replace(/\s+/g, ''))
    if (match) {
      observed.set(match[1], match[2])
    }
  }

  // Sweeping left-to-right verifies both X-axis bar order (default measure DESC) and exact values.
  expect([...observed.entries()], `${context}: rendered ECharts tooltip values`).toEqual(
    expected.map(({ region, formatted }) => [region, formatted]),
  )
}

/**
 * Dialect-safe table reference for SQL datasets (JSqlParser 5.4 treats unquoted `sample` as a
 * keyword, and ADR-006 requires schema-qualified table names on PG).
 */
export function sampleTableSqlRef(db: SampleDb, table: string): string {
  return db === 'pg' ? `"${EXPECTED.schema.pg}"."${table}"` : `\`${table}\``
}

/** Replaces the CodeMirror document verbatim, avoiding closeBrackets auto-pairing. */
export async function setSqlEditorValue(page: Page, sql: string): Promise<void> {
  const content = page.locator('[data-testid="sql-editor"] .cm-content')
  await expect(content).toBeVisible()
  await content.click()
  await page.keyboard.press('ControlOrMeta+a')
  await page.keyboard.press('Backspace')
  await expect(page.getByTestId('sql-char-count')).toHaveText('0 / 20000')
  if (sql.length > 0) {
    await page.keyboard.insertText(sql)
  }
  await expect(page.getByTestId('sql-char-count')).toHaveText(`${sql.length} / 20000`)
}

/** Creates a SQL dataset via API (`POST /api/datasets/sql`, ADMIN only) and returns its full detail. */
export async function createSqlDatasetApi(
  api: Api,
  datasourceId: number,
  sql: string,
  name = uniq('e2e-sql-dset-'),
): Promise<DatasetDto> {
  const res = await api.post('/api/datasets/sql', { name, datasourceId, sql })
  expect(res.status(), await res.text()).toBe(201)
  return (await res.json()) as DatasetDto
}

/** Builds a valid PIE ChartSpec on `sales_orders`: dimension = `region`, measure = `SUM(amount)`. */
export function buildRegionAmountPieSpec(
  dataset: DatasetDto,
  options: { donut?: boolean; showPercent?: boolean } = {},
): Record<string, unknown> {
  const region = dataset.fields.find((f) => f.columnName === 'region')
  const amount = dataset.fields.find((f) => f.columnName === 'amount')
  expect(region, 'dataset has region field').toBeTruthy()
  expect(amount, 'dataset has amount field').toBeTruthy()
  return {
    specVersion: 1,
    datasetId: dataset.id,
    chartType: 'PIE',
    dimensions: [{ fieldId: region!.id }],
    measures: [{ fieldId: amount!.id, aggregation: 'SUM' }],
    filters: [],
    options: {
      donut: options.donut ?? false,
      showPercent: options.showPercent ?? true,
    },
  }
}

/** Waits for ChartContainer to enter `data-render-state="error"` (US-47). Never uses fixed sleeps. */
export async function waitForChartError(page: Page): Promise<void> {
  const container = page.locator('[data-testid="chart-container"]')
  await expect(container).toBeVisible()
  await expect(container).toHaveAttribute('data-render-state', 'error')
}

/** Picks an option from a filterable remote Element Plus el-select by exact name. */
export async function pickRemoteSelect(page: Page, selectTestId: string, name: string): Promise<void> {
  const select = page.locator(`[data-test="${selectTestId}"]`)
  await expect(select).toBeVisible()
  await select.click()
  const input = select.locator('input')
  await input.fill(name)
  const option = page.locator('.el-select-dropdown__item:visible').filter({ hasText: name }).first()
  await expect(option).toBeVisible()
  await option.click()
}

/** Adds a dataset field to a chart editor channel/filter via its field-panel dropdown menu (US-48). */
export async function addFieldToZone(
  page: Page,
  fieldName: string,
  zoneKey: 'dimensions' | 'series' | 'measures' | 'filters',
): Promise<void> {
  const fieldItem = page
    .locator('[data-test="field-item"]')
    .filter({ has: page.locator('[data-test="field-name"]', { hasText: new RegExp(`^${fieldName}$`) }) })
  await expect(fieldItem).toHaveCount(1)
  const fieldId = await fieldItem.getAttribute('data-field-id')
  expect(fieldId, `field ${fieldName} has data-field-id`).toBeTruthy()
  await fieldItem.locator('[data-test="field-menu"]').click()
  const menuItem = page.locator(`[data-test="add-to-${zoneKey}"][data-field-id="${fieldId}"]:visible`)
  await expect(menuItem).toBeVisible()
  await menuItem.click()
}

/**
 * Verifies the rendered ECharts pie / donut canvas displays every expected region name, formatted
 * amount, and percentage from `expected.json` by sweeping clockwise around the slice ring
 * (`center: ['50%', '55%']`, sampling radius `45%` inside both pie `0..55%` and donut `35..55%`;
 * keep in sync with `PIE_RADIUS` / `DONUT_RADIUS` in `frontend/src/charts/pie/render.ts`).
 * Waits only for `data-render-state="ready"`, with zero fixed sleeps.
 */
export async function expectPieChartRenderedRegions(
  page: Page,
  context: string,
  expectedRows: readonly { region: string; amount: number; formatted: string }[] = expectedRegionAmounts(),
  root: Page | Locator = page,
): Promise<void> {
  await waitForChartReady(root)
  const echart = root.getByTestId('chart-container').getByTestId('echart')
  const canvas = echart.locator('canvas').first()
  await expect(canvas).toBeVisible()
  await canvas.scrollIntoViewIfNeeded()
  const box = await canvas.boundingBox()
  expect(box, `${context}: canvas bounding box`).not.toBeNull()
  expect(box!.width, `${context}: canvas width`).toBeGreaterThan(100)
  expect(box!.height, `${context}: canvas height`).toBeGreaterThan(100)

  const tooltip = echart.locator(':scope > div').last()
  const observed = new Map<string, { formatted: string; percent: number }>()
  const cx = box!.x + box!.width * 0.5
  const cy = box!.y + box!.height * 0.55
  // Mid-ring of the donut (PIE_RADIUS '55%', DONUT_RADIUS ['35%', '55%'] in frontend render.ts).
  const ringRadius = (Math.min(box!.width, box!.height) / 2) * 0.45

  // Sweep clockwise starting just past 12 o'clock (-85 deg) to match ECharts' slice order.
  for (let deg = -85; deg <= 265; deg += 10) {
    const rad = (deg * Math.PI) / 180
    const x = cx + Math.cos(rad) * ringRadius
    const y = cy + Math.sin(rad) * ringRadius
    await page.mouse.move(x, y)
    const text = (await tooltip.textContent().catch(() => ''))?.trim() ?? ''
    if (!text) continue
    // pieTooltip format: `amount（求和）<br/><marker><region>：<number> (<percent>%)`
    const match = /^amount（求和）(.+?)：([0-9.]+)\(([0-9.]+)%\)$/.exec(text.replace(/\s+/g, ''))
    if (match) {
      observed.set(match[1], { formatted: match[2], percent: Number(match[3]) })
    }
  }

  expect(
    [...observed.entries()].map(([region, v]) => [region, v.formatted]),
    `${context}: rendered pie/donut ECharts tooltip values`,
  ).toEqual(expectedRows.map(({ region, formatted }) => [region, formatted]))

  const totalAmount = expectedRows.reduce((sum, r) => sum + r.amount, 0)
  for (const row of expectedRows) {
    const got = observed.get(row.region)
    expect(got, `${context}: missing slice ${row.region}`).toBeTruthy()
    const expectedPct = (row.amount / totalAmount) * 100
    expect(Math.abs(got!.percent - expectedPct), `${context}: ${row.region} percent`).toBeLessThanOrEqual(0.05)
  }
}
