// Chart cross filtering (US-64, #445): finding a mark on a chart's canvas and clicking it, reading
// what the filtered charts show, and the expected values from expected.json.
import { expect, type Locator, type Page } from '@playwright/test'
import type { Api } from './api'
import { formatExpectedNumber, waitForChartReady, type ChartDto, type DatasetDto } from './chart'
import { browserJson, chartDataPath, dashboardCard, DASHBOARDS, type DashboardQueryResult } from './dashboard'
import { EXPECTED } from './env'
import { fieldId, measure } from './pivot'

export type Key = string | number | boolean | null
export interface Selection { fieldId: number; timeGrain?: string; value: Key }
export interface CrossFilterInput { sourceChartId: number; selections: Selection[] }

// ---------- charts ----------

/** Spec of a chart with SUM(amount) as its only measure, unless `extra` says otherwise. */
export function amountSpec(dataset: DatasetDto, chartType: string, columns: (string | [string, string])[], extra: Record<string, unknown> = {}) {
  return {
    specVersion: 1, datasetId: dataset.id, chartType,
    ...(chartType === 'KPI' ? {} : { dimensions: columns.map((column) => dimension(dataset, column)) }),
    ...(chartType === 'TABLE' ? { mode: 'AGGREGATE' } : {}),
    measures: [measure(dataset, 'amount', 'SUM')], filters: [],
    ...extra,
  }
}

/** `'region'`, or `['order_time', 'QUARTER']`: as in `ChartSpec.dimensions` and `crossFilter.fields`. */
export function dimension(dataset: DatasetDto, column: string | [string, string]): { fieldId: number; timeGrain?: string } {
  return typeof column === 'string'
    ? { fieldId: fieldId(dataset, column) } : { fieldId: fieldId(dataset, column[0]), timeGrain: column[1] }
}

/** Replaces a chart's spec, as another person with the right to edit it would. */
export async function updateChartSpec(api: Api, id: number, spec: Record<string, unknown>): Promise<void> {
  const chart = (await (await api.get(`/api/charts/${id}`)).json()) as ChartDto
  const { name, description, version } = chart
  const res = await api.put(`/api/charts/${id}`, { name, description, version, spec })
  expect(res.status(), await res.text()).toBe(200)
}

export async function updateSql(admin: Api, datasetId: number, sql: string): Promise<DatasetDto> {
  const { version } = (await (await admin.get(`/api/datasets/${datasetId}`)).json()) as DatasetDto
  const res = await admin.put(`/api/datasets/${datasetId}/sql`, { sql, version })
  expect(res.status(), await res.text()).toBe(200)
  return (await res.json()) as DatasetDto
}

// ---------- expected ----------

type PivotName = keyof typeof EXPECTED.sales_orders.pivots

/** SUM(amount) for every key of one level of a pivot in expected.json. */
function levelAmounts(name: PivotName, rowDimensions: number, byColumns: boolean): { keys: Key[]; amount: string }[] {
  const pivot = EXPECTED.sales_orders.pivots[name]
  const level = pivot.levels.find((l) => l.row_dimensions === rowDimensions && l.by_columns === byColumns)!
  const size = rowDimensions + (byColumns ? pivot.column_dimensions.length : 0)
  return level.rows.map((row) => ({ keys: row.slice(0, size), amount: formatExpectedNumber(Number(row[size])) }))
}

/** Lines `[...keys, amount]` of a table, for the keys that match; `undefined` matches anything. */
export function expectedLines(name: PivotName, rowDimensions: number, byColumns: boolean, match: (Key | undefined)[] = []): string[][] {
  return levelAmounts(name, rowDimensions, byColumns)
    .filter(({ keys }) => match.every((value, i) => value === undefined || keys[i] === value))
    .map(({ keys, amount }) => [...keys.map(cellText), amount])
}

/** The one amount that matches. */
export function expectedAmount(name: PivotName, rowDimensions: number, byColumns: boolean, match: Key[]): string {
  const lines = expectedLines(name, rowDimensions, byColumns, match)
  expect(lines, `expected.json ${name}: ${match.join(' / ')}`).toHaveLength(1)
  return lines[0].at(-1)!
}

export const TOTAL_AMOUNT = formatExpectedNumber(Number(EXPECTED.sales_orders.totals.amount))

function cellText(key: Key): string {
  if (key === null) return '—'
  if (typeof key === 'boolean') return key ? '是' : '否'
  return String(key)
}

// ---------- shown ----------

/** Texts of the cells of a table chart (the page of it that is shown). */
export async function readTable(card: Locator): Promise<string[][]> {
  await waitForChartReady(card)
  return card.getByTestId('data-table').locator('.el-table__body tr').evaluateAll((rows) =>
    rows.map((row) => [...row.querySelectorAll('td')].map((td) => (td.textContent ?? '').trim())))
}

/** Compares a table chart with lines in any order: the databases sort Chinese text differently. */
export async function expectTable(card: Locator, expected: string[][], context: string): Promise<void> {
  const sorted = (lines: string[][]) => lines.map((line) => line.join(' | ')).sort()
  expect(sorted(await readTable(card)), context).toEqual(sorted(expected))
}

export async function expectKpi(card: Locator, expected: string, context: string): Promise<void> {
  await waitForChartReady(card)
  await expect(card.getByTestId('kpi-value'), context).toHaveText(expected)
}

/**
 * A dashboard open in the browser. Records every data request of its charts, so that a test sees
 * which charts were loaded again and with which conditions.
 */
export class LinkedDashboard {
  private readonly requests: { chartId: number; crossFilters: CrossFilterInput[] }[] = []

  constructor(readonly page: Page, readonly id: number) {
    const path = new RegExp(`^${DASHBOARDS}/${id}/charts/(\\d+)/data$`)
    page.on('request', (request) => {
      const chartId = path.exec(new URL(request.url()).pathname)?.[1]
      if (chartId) this.requests.push({ chartId: Number(chartId), crossFilters: request.postDataJSON().crossFilters ?? [] })
    })
  }

  card(chartId: number): Locator {
    return dashboardCard(this.page, chartId)
  }

  tag(sourceChartId: number): Locator {
    return this.page.locator(`[data-test="cross-filter-tag-${sourceChartId}"]`)
  }

  tags(): Locator {
    return this.page.locator('[data-test^="cross-filter-tag-"]')
  }

  /** The clickable text in a table chart; the first one when several lines have it. */
  cell(chartId: number, text: string): Locator {
    return this.card(chartId).getByRole('button', { name: text, exact: true }).first()
  }

  async removeTag(sourceChartId: number): Promise<void> {
    await this.page.locator(`[data-test="cross-filter-remove-${sourceChartId}"]`).click()
  }

  /** Opens the dashboard and waits until each of `chartIds` is drawn. */
  async open(chartIds: number[], query = ''): Promise<void> {
    await this.page.goto(`/dashboards/${this.id}${query}`)
    for (const id of chartIds) await waitForChartReady(this.card(id))
    this.requests.length = 0
  }

  /**
   * Does `act`; exactly the charts `chartIds` load their data again, once each and with
   * `crossFilters`. A request that comes too late to be seen here fails the next call.
   */
  async expectRefetch(
    act: () => Promise<void>, chartIds: number[], crossFilters: CrossFilterInput[], context: string,
  ): Promise<Map<number, DashboardQueryResult>> {
    const responses = chartIds.map((chartId) => this.page.waitForResponse((r) =>
      r.request().method() === 'POST' && new URL(r.url()).pathname === chartDataPath(this.id, chartId), { timeout: 30_000 }))
    await act()
    const results = await Promise.all(responses.map((r) => browserJson<DashboardQueryResult>(r, 200)))
    const seen = this.requests.splice(0)
    const byId = (a: number, b: number) => a - b
    expect(seen.map((r) => r.chartId).sort(byId), `${context}: charts loaded again`).toEqual([...chartIds].sort(byId))
    for (const { chartId, crossFilters: sent } of seen) {
      expect(sent, `${context}: conditions sent for chart ${chartId}`).toEqual(crossFilters)
    }
    return new Map(chartIds.map((chartId, i) => [chartId, results[i]]))
  }

  /** No chart has loaded data since the last call of `open` or `expectRefetch`. */
  expectNoRequests(context: string): void {
    expect(this.requests, `${context}: no data requests`).toEqual([])
  }

  forgetRequests(): void {
    this.requests.length = 0
  }
}

// ---------- marks on a canvas ----------
//
// Marks are looked for the way a user does: by the tooltip and the hand cursor under the mouse. No
// coordinates of ECharts' layout are assumed, only that bars start at the bottom of the plot. The
// search itself sends mousemove events inside the page (a thousand moves of the real mouse take
// half a minute); `clickSpot` then uses the real mouse.

/** Pixels from the top left corner of the chart, so that scrolling the page does not matter. */
export interface Spot { x: number; y: number }

/** Size of a drawn chart and what is under the mouse at places of it. */
async function plot(card: Locator) {
  await waitForChartReady(card)
  const echart = card.getByTestId('echart')
  const box = await echart.boundingBox()
  expect(box, 'the chart has a size').not.toBeNull()
  // A tooltip stays for a moment after the mouse has left; it would be taken for that of the first places.
  await expect.poll(() => echart.evaluate((root) => {
    const canvas = root.querySelector('canvas')!
    canvas.dispatchEvent(new MouseEvent('mouseout', { bubbles: true, relatedTarget: document.body }))
    return ([...root.children].find((child) => !child.contains(canvas)) as HTMLElement | undefined)?.innerText ?? ''
  }), 'no tooltip before the search').toBe('')
  const under = (spots: Spot[]) => echart.evaluate((root, places) => {
    const canvas = root.querySelector('canvas')!
    const { left, top } = canvas.getBoundingClientRect()
    // Without this a tooltip that was hidden counts as hidden until its fade-in has started.
    const style = document.head.appendChild(document.createElement('style'))
    style.textContent = '[data-testid="echart"] > div { transition: none !important }'
    const found = places.map(({ x, y }) => {
      canvas.dispatchEvent(new MouseEvent('mousemove', { bubbles: true, clientX: left + x, clientY: top + y }))
      const tooltip = [...root.children].find((child) => !child.contains(canvas)) as HTMLElement | undefined
      return { tooltip: tooltip?.innerText ?? '', hand: getComputedStyle(canvas).cursor === 'pointer' }
    })
    canvas.dispatchEvent(new MouseEvent('mouseout', { bubbles: true, relatedTarget: document.body }))
    style.remove()
    return found
  }, spots)
  return { width: Math.floor(box!.width), height: Math.floor(box!.height), under }
}

/** `from`, `from + step`, ... up to `to`. */
const range = (from: number, to: number, step: number) =>
  Array.from({ length: Math.max(0, Math.floor((to - from) / step) + 1) }, (_, i) => from + i * step)

/** The stretch of the X axis whose tooltip is about `category`. */
async function categoryBand(card: Locator, category: string) {
  const at = await plot(card)
  const xs = range(2, at.width - 2, 2)
  const names = (await at.under(xs.map((x) => ({ x, y: at.height * 0.55 })))).map((u) => u.tooltip.split('\n')[0].trim())
  const band = xs.filter((_, i) => names[i] === category)
  expect(band.length, `X axis has the category ${category}`).toBeGreaterThan(1)
  return { ...at, from: band[0], to: band.at(-1)! }
}

/** The middle of a category on the X axis, at the height `y`, whether something can be clicked there or not. */
export async function findCategory(card: Locator, category: string, y: number): Promise<Spot> {
  const { from, to } = await categoryBand(card, category)
  return { x: Math.round((from + to) / 2), y }
}

/** The bars of one category, from left to right: one for each series that has a value there. */
export async function findBars(card: Locator, category: string): Promise<Spot[]> {
  const { height, under, from, to } = await categoryBand(card, category)
  // Up from the labels of the axis to the foot of the bars; a little higher, as the axis line is
  // drawn over the foot.
  const column = range(from, to, 4).flatMap((x) => range(height / 2, height, 2).map((y) => ({ x, y })))
  const hands = await under(column)
  const y = Math.max(...column.filter((_, i) => hands[i].hand).map((spot) => spot.y)) - 5
  if (!Number.isFinite(y)) return []
  const xs = range(from, to, 1)
  const row = await under(xs.map((x) => ({ x, y })))
  const bars: number[][] = []
  xs.forEach((x, i) => {
    if (!row[i].hand) return
    if (!row[i - 1]?.hand) bars.push([])
    bars.at(-1)!.push(x)
  })
  return bars.map((bar) => ({ x: bar[Math.floor(bar.length / 2)], y }))
}

/**
 * Places all over the marks of one category, top to bottom, whichever way the chart is turned: on
 * horizontal bars the category is found along the Y axis.
 */
export async function findMarks(card: Locator, category: string): Promise<Spot[]> {
  const { width, height, under } = await plot(card)
  const grid = range(4, height, 4).flatMap((y) => range(4, width, 8).map((x) => ({ x, y })))
  const found = await under(grid)
  const marks = grid.filter((_, i) => found[i].hand && found[i].tooltip.split('\n')[0].trim() === category)
  // Only inside the marks: at their edges colours blend and the axis line is drawn over them.
  const key = (x: number, y: number) => `${x},${y}`
  const all = new Set(marks.map(({ x, y }) => key(x, y)))
  return marks.filter(({ x, y }) => [key(x - 8, y), key(x + 8, y), key(x, y - 4), key(x, y + 4)].every((k) => all.has(k)))
}

/** A place on the line itself, beside the category's data point but still nearest to it. */
export async function findOnLine(card: Locator, category: string): Promise<Spot> {
  const { height, under, from, to } = await categoryBand(card, category)
  const spots = range(2, height, 1).map((y) => ({ x: Math.round(from + (to - from) * 0.8), y }))
  const hands = await under(spots)
  const line = spots.filter((_, i) => hands[i].hand)
  expect(line.length, `the line can be clicked at ${category}`).toBeGreaterThan(0)
  return line[Math.floor(line.length / 2)]
}

/** The middle of a slice; `radius` as a share of the half of the chart's shorter side. */
export async function findSlice(card: Locator, name: string, radius = 0.45): Promise<Spot> {
  const { width, height, under } = await plot(card)
  const r = (Math.min(width, height) / 2) * radius
  // Clockwise from 12 o'clock, where the first slice starts.
  const ring = range(-88, 268, 2).map((deg) => (deg * Math.PI) / 180)
    .map((rad) => ({ x: width * 0.5 + Math.cos(rad) * r, y: height * 0.55 + Math.sin(rad) * r }))
  const found = await under(ring)
  const slice = ring.filter((_, i) => found[i].hand && found[i].tooltip.includes(`${name}：`))
  expect(slice.length, `pie has the slice ${name}`).toBeGreaterThan(0)
  return slice[Math.floor(slice.length / 2)]
}

/** Clicks with the real mouse, where it shows a hand. */
export async function clickSpot(card: Locator, spot: Spot): Promise<void> {
  const echart = card.getByTestId('echart')
  await echart.hover({ position: spot })
  await expect(echart.locator('canvas').first()).toHaveCSS('cursor', 'pointer')
  await echart.click({ position: spot })
}

/** Colour of the chart's canvas at a place, without the mouse on the chart. */
export async function colorAt(page: Page, card: Locator, spot: Spot): Promise<number[]> {
  await page.mouse.move(0, 0)
  return card.getByTestId('echart').locator('canvas').first().evaluate((canvas: HTMLCanvasElement, { x, y }) => {
    const scale = canvas.width / canvas.clientWidth
    const pixel = canvas.getContext('2d')!.getImageData(Math.round(x * scale), Math.round(y * scale), 1, 1)
    return [...pixel.data]
  }, spot)
}

/**
 * The series drawn at a place of a bar chart where nothing is selected, and its value there: the line
 * of the tooltip whose dot has the colour of the canvas. Knows nothing of what a click would send.
 */
export async function seriesAt(page: Page, card: Locator, spot: Spot): Promise<{ name: string; value: string }> {
  const lines = await card.getByTestId('echart').evaluate((root, { x, y }) => {
    const canvas = root.querySelector('canvas')!
    const { left, top } = canvas.getBoundingClientRect()
    canvas.dispatchEvent(new MouseEvent('mousemove', { bubbles: true, clientX: left + x, clientY: top + y }))
    const tooltip = [...root.children].find((child) => !child.contains(canvas))
    const found = [...(tooltip?.querySelectorAll('span') ?? [])].map((dot) => {
      const text = dot.nextSibling?.textContent ?? ''
      const at = text.lastIndexOf('：')
      return { color: getComputedStyle(dot).backgroundColor, name: text.slice(0, at), value: text.slice(at + 1) }
    })
    canvas.dispatchEvent(new MouseEvent('mouseout', { bubbles: true, relatedTarget: document.body }))
    return found
  }, spot)
  expect(new Set(lines.map((line) => line.color)).size, 'every series has a colour of its own').toBe(lines.length)
  let drawn: (typeof lines)[number] | undefined
  // Polled: a bar keeps the colour of the mouse over it for a moment.
  await expect.poll(async () => {
    const color = `rgb(${(await colorAt(page, card, spot)).slice(0, 3).join(', ')})`
    drawn = lines.find((line) => line.color === color)
    return drawn !== undefined
  }, `a series has the colour at ${spot.x}, ${spot.y}`).toBe(true)
  return { name: drawn!.name, value: drawn!.value }
}
