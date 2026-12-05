// Shared dataset / chart API helpers and bar-chart assertions for Sprint 3 specs (#149).
import { expect, type Page } from '@playwright/test'
import type { Api } from './api'
import { waitForSyncSettled } from './datasource'
import { EXPECTED, sampleDb, uniq, type SampleDb, type SystemDataType } from './env'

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
  datasourceId: number
  datasourceName: string
  sourceType: 'TABLE' | 'SQL'
  schemaName: string | null
  tableName: string | null
  ownerId: number
  ownerName: string
  version: number
  updatedAt: string
  fields: DatasetFieldDto[]
  [k: string]: unknown
}

export interface ChartDto {
  id: number
  name: string
  description: string | null
  datasetId: number
  datasetName: string
  chartType: 'TABLE' | 'BAR' | 'LINE' | 'KPI' | 'PIE'
  spec: Record<string, unknown>
  ownerId: number
  ownerName: string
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
    aggregation?: string | null
    timeGrain?: string | null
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

/** Creates a read-only sample datasource and waits until its automatic initial metadata sync succeeds. */
export async function createSyncedSampleDatasource(
  admin: Api,
  db: SampleDb,
  prefix = 'e2e-ds-',
): Promise<{ id: number; name: string; schema: string }> {
  const { expected: _e, ...conn } = sampleDb(db, 'reader')
  const name = uniq(`${prefix}${db}-`)
  const res = await admin.post('/api/datasources', { name, ...conn, timezone: 'UTC' })
  expect(res.status(), await res.text()).toBe(201)
  const ds = (await res.json()) as { id: number; name: string }
  const settled = await waitForSyncSettled(admin, ds.id)
  expect(settled.sync.status, `${name}: initial sync failed`).toBe('SUCCEEDED')
  return { id: ds.id, name: ds.name, schema: EXPECTED.schema[db] }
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
export async function waitForChartReady(page: Page): Promise<void> {
  const container = page.locator('[data-testid="chart-container"]')
  await expect(container).toBeVisible()
  await expect(container).toHaveAttribute('data-render-state', 'ready')
}

/** Asserts a QueryResult matches `sales_orders.by_region` (`region` + `SUM(amount)` in default DESC order). */
export function expectRegionAmountQueryResult(result: QueryResultDto, context: string): void {
  const expected = expectedRegionAmounts()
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
export async function expectBarChartRenderedRegions(page: Page, context: string): Promise<void> {
  await waitForChartReady(page)
  const echart = page.locator('[data-testid="chart-container"] [data-testid="echart"]')
  const canvas = echart.locator('canvas').first()
  await expect(canvas).toBeVisible()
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

  const expected = expectedRegionAmounts()
  // Sweeping left-to-right verifies both X-axis bar order (default measure DESC) and exact values.
  expect([...observed.entries()], `${context}: rendered ECharts tooltip values`).toEqual(
    expected.map(({ region, formatted }) => [region, formatted]),
  )
}
