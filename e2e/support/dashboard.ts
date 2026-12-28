import { expect, type Page, type Response } from '@playwright/test'
import type { Api } from './api'
import type { DatasetDto, QueryResultDto } from './chart'
import { uniq } from './env'
import { openToAll } from './visibility'

export interface LayoutItem {
  chartId: number
  x: number
  y: number
  w: number
  h: number
  /** US-64: the fields a click on this chart filters the others by. */
  crossFilter?: { fields: { fieldId: number; timeGrain?: string }[]; excludedChartIds: number[] } | null
}

export interface DashboardFilter {
  id: string
  name: string
  type: 'SELECT' | 'DATE_RANGE'
  datasetId: number
  fieldId: number
  multiple: boolean
  excludedChartIds: number[]
  defaultValues: string[]
}

export interface DashboardWrite {
  name: string
  description: string | null
  layout: LayoutItem[]
  filters: DashboardFilter[]
}

export interface DashboardDto extends DashboardWrite {
  id: number
  version: number
  ownerId: number
  visibility: 'ALL_USERS' | 'SPECIFIC_USERS'
  /** `visibility` only for ADMINs and the EDITOR who owns the dashboard. */
  charts: { id: number; datasetId: number; visibility?: string }[]
}

export type FilterValue = { filterId: string; values: string[] }
export type DashboardQueryResult = QueryResultDto & { ignoredFilterIds?: string[] }

export const DASHBOARDS = '/api/dashboards'
export const EAST = '华东'

export function chartDataPath(dashboardId: number, chartId: number): string {
  return `${DASHBOARDS}/${dashboardId}/charts/${chartId}/data`
}

export function dashboardWrite(dashboard: DashboardDto): DashboardWrite & { version: number } {
  const { name, description, layout, filters, version } = dashboard
  return { name, description, layout, filters, version }
}

export function regionFilter(dataset: DatasetDto, id = 'by-region'): DashboardFilter {
  const field = dataset.fields.find((candidate) => candidate.columnName === 'region')
  expect(field, 'dataset has region field').toBeDefined()
  return {
    id,
    name: '区域',
    type: 'SELECT',
    datasetId: dataset.id,
    fieldId: field!.id,
    multiple: false,
    excludedChartIds: [],
    defaultValues: [],
  }
}

export async function createDashboardApi(api: Api, layout: LayoutItem[], filters: DashboardFilter[]) {
  const response = await api.post(DASHBOARDS, { name: uniq('仪表盘-'), description: null, layout, filters })
  expect(response.status(), await response.text()).toBe(201)
  return (await response.json()) as DashboardDto
}

/** A new dashboard that other people than its owner and the ADMINs are to see. Its charts must be open already. */
export async function createPublicDashboardApi(api: Api, layout: LayoutItem[], filters: DashboardFilter[]) {
  return openToAll(api, 'dashboards', await createDashboardApi(api, layout, filters))
}

export async function getDashboard(api: Api, id: number): Promise<DashboardDto> {
  const response = await api.get(`${DASHBOARDS}/${id}`)
  expect(response.status(), await response.text()).toBe(200)
  return (await response.json()) as DashboardDto
}

/** What everybody else gets of a dashboard that an ADMIN or its owner read: all but the visibility of its charts. */
export function asSeenByOthers(dashboard: DashboardDto): DashboardDto {
  const charts = dashboard.charts.map(({ visibility, ...chart }) => {
    expect(visibility).toBe('ALL_USERS')
    return chart
  })
  return { ...dashboard, charts }
}

export async function updateDashboard(api: Api, id: number, update: ReturnType<typeof dashboardWrite>) {
  const response = await api.put(`${DASHBOARDS}/${id}`, update)
  expect(response.status(), await response.text()).toBe(200)
  return (await response.json()) as DashboardDto
}

export function dashboardCard(page: Page, chartId: number) {
  return page.locator(`[data-test="dashboard-chart-card-${chartId}"]`)
}

export function gridItem(page: Page, chartId: number) {
  return page.locator(`[data-testid="dashboard-grid-item"][data-chart-id="${chartId}"]`)
}

export async function readGridItem(page: Page, chartId: number): Promise<LayoutItem> {
  const item = gridItem(page, chartId)
  const [x, y, w, h] = await Promise.all(
    ['x', 'y', 'w', 'h'].map(async (key) => {
      const value = await item.getAttribute(`data-${key}`)
      expect(value, `chart ${chartId}: data-${key}`).toMatch(/^\d+$/)
      return Number(value)
    }),
  )
  return { chartId, x, y, w, h }
}

export function waitForResponse(page: Page, method: string, path: string): Promise<Response> {
  return page.waitForResponse((response) =>
    response.request().method() === method && new URL(response.url()).pathname === path,
  )
}

export async function browserJson<T>(response: Promise<Response>, status: number): Promise<T> {
  const resolved = await response
  const body = await resolved.text()
  expect(resolved.status(), `${resolved.request().method()} ${resolved.url()}: ${body}`).toBe(status)
  return JSON.parse(body) as T
}

export async function selectRegion(page: Page, filterId: string): Promise<void> {
  await page.locator(`[data-test="filter-select-${filterId}"]`).click()
  await page.locator(`[data-test="filter-option-${filterId}"]:visible`)
    .filter({ hasText: new RegExp(`^${EAST}$`) }).click()
}
