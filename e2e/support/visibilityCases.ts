// The same checks for a chart, a dashboard and a report (#648, PRD US-98): who finds it in the list, by its address and
// through every endpoint that reads it.
import { expect, type APIResponse, type Locator, type Page } from '@playwright/test'
import { expectError, type Api, type Role, type User } from './api'
import type { ChartDto, DatasetDto } from './chart'
import { amountSpec } from './crossFilter'
import { createDashboardApi, regionFilter, type DashboardDto } from './dashboard'
import { createChartApi } from './pivot'
import { createReportApi, type ReportDto } from './report'
import { createSampleDatasets, onDatasets, reportSample } from './reportCases'
import { SEARCH } from './ui'
import { share } from './visibility'

export type Kind = 'charts' | 'dashboards' | 'reports'
export const KIND_LABEL: Record<Kind, string> = { charts: '图表', dashboards: '仪表盘', reports: '报表' }

/** `message` of 403 `RESOURCE_NOT_VISIBLE`: the same whatever the reason is. */
const REFUSAL: Record<Kind, string> = {
  charts: '你没有权限查看这张图表', dashboards: '你没有权限查看这个仪表盘', reports: '你没有权限查看这份报表',
}

export interface Resource {
  kind: Kind
  id: number
  name: string
  /** Every endpoint that anybody who sees the resource may call. */
  reads: Record<string, (api: Api) => Promise<APIResponse>>
}

export function chartResource({ id, name }: { id: number; name: string }): Resource {
  const path = `/api/charts/${id}`
  return {
    kind: 'charts', id, name,
    reads: {
      detail: (api) => api.get(path), data: (api) => api.get(`${path}/data`), export: (api) => api.post(`${path}/export`),
    },
  }
}

/** `chartId`: a chart on it that whoever sees the dashboard sees as well. */
export function dashboardResource({ id, name }: { id: number; name: string }, chartId: number, filterId?: string): Resource {
  const path = `/api/dashboards/${id}`
  return {
    kind: 'dashboards', id, name,
    reads: {
      detail: (api) => api.get(path),
      data: (api) => api.post(`${path}/charts/${chartId}/data`, { filterValues: [] }),
      export: (api) => api.post(`${path}/charts/${chartId}/export`, { filterValues: [] }),
      ...(filterId ? { values: (api: Api) => api.get(`${path}/filters/${filterId}/values`) } : {}),
    },
  }
}

export function reportResource({ id, name }: { id: number; name: string }): Resource {
  const path = `/api/reports/${id}`
  return {
    kind: 'reports', id, name,
    reads: {
      detail: (api) => api.get(path), render: (api) => api.post(`${path}/render`, {}), export: (api) => api.post(`${path}/export`, {}),
      values: (api) => api.get(`${path}/parameters/p-region/values`),
    },
  }
}

export interface OneOfEach {
  orders: DatasetDto
  regions: DatasetDto
  /** Open to every user and on the dashboard, whose filter it needs. */
  open: ChartDto
  chart: ChartDto
  dashboard: DashboardDto
  report: ReportDto
  resources: Resource[]
}

/**
 * A chart, a dashboard with a filter and a report with parameters, all of `ownerApi` and only for the owner: the chart
 * and the dashboard as they were created, the report published to nobody instead of a draft.
 */
export async function oneOfEach(ownerApi: Api, ds: { id: number; schema: string }, prefix: string): Promise<OneOfEach> {
  const datasets = await createSampleDatasets(ownerApi, ds)
  const spec = amountSpec(datasets.orders, 'TABLE', ['region'])
  const open = await createChartApi(ownerApi, `${prefix}open-`, spec)
  await share(ownerApi, 'charts', open.id, 'ALL_USERS', [])
  const chart = await createChartApi(ownerApi, `${prefix}chart-`, spec)
  const filter = regionFilter(datasets.orders)
  const dashboard = await createDashboardApi(ownerApi, [{ chartId: open.id, x: 0, y: 0, w: 6, h: 4 }], [filter])
  const report = await createReportApi(ownerApi, onDatasets(reportSample('valid/t1-with-parameter').template, datasets))
  await share(ownerApi, 'reports', report.id, 'SPECIFIC_USERS', [])
  return {
    ...datasets, open, chart, dashboard, report,
    resources: [chartResource(chart), dashboardResource(dashboard, open.id, filter.id), reportResource(report)],
  }
}

async function listTotal(api: Api, { kind, name }: Resource): Promise<number> {
  const res = await api.get(`/api/${kind}?q=${encodeURIComponent(name)}`)
  expect(res.status(), await res.text()).toBe(200)
  const page = (await res.json()) as { items: unknown[]; total: number }
  expect(page.items).toHaveLength(page.total)
  return page.total
}

export async function expectCanRead(who: string, api: Api, resource: Resource): Promise<void> {
  const label = `${who}，${KIND_LABEL[resource.kind]}`
  expect(await listTotal(api, resource), `${label}：列表`).toBe(1)
  for (const [name, read] of Object.entries(resource.reads)) {
    const res = await read(api)
    expect(res.status(), `${label}：${name} ${res.ok() ? '' : await res.text()}`).toBe(200)
  }
}

/** Not in the list, and every endpoint gives the same refusal, which tells nothing about the resource. */
export async function expectCannotRead(who: string, api: Api, resource: Resource): Promise<void> {
  const label = `${who}，${KIND_LABEL[resource.kind]}`
  expect(await listTotal(api, resource), `${label}：列表`).toBe(0)
  for (const [name, read] of Object.entries(resource.reads)) {
    await expectNotVisible(await read(api), REFUSAL[resource.kind], `${label}：${name}`)
  }
}

export async function expectNotVisible(res: APIResponse, message: string, context: string): Promise<void> {
  expect(res.status(), `${context} ${res.ok() ? '' : await res.text()}`).toBe(403)
  const { requestId: _, ...error } = await expectError(res, 403, 'RESOURCE_NOT_VISIBLE')
  expect(error, context).toEqual({ code: 'RESOURCE_NOT_VISIBLE', message })
}

/** Searches the list page for the name and returns the rows, once the answer has come. */
export async function searchList(page: Page, { kind, name }: Pick<Resource, 'kind' | 'name'>): Promise<Locator> {
  await page.goto(`/${kind}`)
  const answered = page.waitForResponse((r) => {
    const url = new URL(r.url())
    return url.pathname === `/api/${kind}` && url.searchParams.get('q') === name
  })
  await page.locator(SEARCH).fill(name)
  expect((await answered).status()).toBe(200)
  return page.locator('[data-test="list-table"] .el-table__body tr')
}

export function notVisiblePage(page: Page, kind: Kind): Locator {
  return page.locator(kind === 'reports' ? '[data-test="meta-error"][data-error-kind="not-visible"]' : '[data-test="not-visible"]')
}

/** The list does not have it, and its address shows only that the user may not see it. */
export async function expectHiddenInUi(page: Page, resource: Resource): Promise<void> {
  const { kind, id, name } = resource
  const rows = await searchList(page, resource)
  await expect(page.locator('[data-test="list-empty"]')).toBeVisible()
  await expect(rows).toHaveCount(0)
  await page.goto(`/${kind}/${id}`)
  await expect(notVisiblePage(page, kind)).toContainText(`无权查看此${KIND_LABEL[kind]}`)
  await expect(page.locator('[data-test="title"]')).toHaveCount(0)
  await expect(page.locator('body')).not.toContainText(name)
  await expect(page.locator('.el-message')).toHaveCount(0)
}

export async function changeRole(admin: Api, user: User, role: Role): Promise<void> {
  const { displayName, version } = await admin.getUser(user.id)
  const res = await admin.put(`/api/users/${user.id}`, { displayName, role, version })
  expect(res.status(), await res.text()).toBe(200)
}
