// 查看 SQL（US-94 / QE-08，CR-005 §4，#376）：三种角色 × 两种数据集 × 三个入口（图表编辑器、图表查看页、仪表盘卡片）。
// Fingerprints are compared with the backend's own `query.executed` lines, never with literals.
import { createHash } from 'node:crypto'
import { expect, test, type Locator, type Page } from '@playwright/test'
import { Api, expectError, seedUser, type ErrorBody, type Role } from '../support/api'
import {
  addFieldToZone, buildRegionAmountBarSpec, createSqlDatasetApi, createSyncedSampleDatasource,
  createTableDatasetApi, sampleTableSqlRef, waitForChartReady, type ChartDto, type DatasetDto,
} from '../support/chart'
import {
  browserJson, chartDataPath, createDashboardApi, createPublicDashboardApi, dashboardCard, DASHBOARDS, EAST, regionFilter,
  selectRegion, waitForResponse, type DashboardFilter,
} from '../support/dashboard'
import { ADMIN, uniq } from '../support/env'
import { queryLog } from '../support/querylog'
import { uiLogin } from '../support/ui'
import { openToAll } from '../support/visibility'

type Kind = DatasetDto['kind']
const KIND_LABEL: Record<Kind, string> = { TABLE: '单表数据集', SQL: 'SQL 数据集' }
const DENIED = 'SQL 数据集的查询语句只有管理员能查看'
/** Chart-level filter "region 包含 华" and the value it binds. */
const CONTAINS = '华'
const CONTAINS_PARAM = `%${CONTAINS}%`

interface GeneratedSqlDto {
  sql: string
  params: { index: number; type: string; value: string }[]
  datasourceType: string
  timezone: string
  limit: number
  sqlSha256: string
  ignoredFilterIds?: string[]
}

const tag = (root: Page | Locator, id: string) => root.locator(`[data-test="${id}"]`)
const dialog = (page: Page) => tag(page, 'view-sql-dialog')
const sqlPath = {
  preview: '/api/charts/preview/sql',
  chart: (id: number) => `/api/charts/${id}/sql`,
  card: (dashboardId: number, chartId: number) => `${DASHBOARDS}/${dashboardId}/charts/${chartId}/sql`,
}

function specWithFilter(dataset: DatasetDto): Record<string, unknown> {
  const region = dataset.fields.find((f) => f.columnName === 'region')!
  return {
    ...buildRegionAmountBarSpec(dataset),
    filters: [{ fieldId: region.id, operator: 'CONTAINS', values: [CONTAINS] }],
  }
}

async function createFilteredChart(admin: Api, dataset: DatasetDto): Promise<ChartDto> {
  const res = await admin.post('/api/charts', { name: uniq('查看SQL-'), spec: specWithFilter(dataset) })
  expect(res.status(), await res.text()).toBe(201)
  return (await res.json()) as ChartDto
}

/**
 * ADMIN-owned content, open to every user: one chart per dataset kind, both on one dashboard, and one region filter per
 * dataset, so every card has a filter that applies to it and one that does not.
 */
async function fixture(admin: Api) {
  const ds = await createSyncedSampleDatasource(admin, 'pg', 'e2e-viewsql-')
  // A literal that only exists inside the SQL dataset's own SQL: it must never reach an EDITOR or a log.
  const secret = uniq('sql-secret-')
  const datasets: Record<Kind, DatasetDto> = {
    TABLE: await createTableDatasetApi(admin, ds.id, ds.schema, 'sales_orders'),
    SQL: await createSqlDatasetApi(
      admin, ds.id,
      `SELECT order_id, region, amount FROM ${sampleTableSqlRef('pg', 'sales_orders')} WHERE region <> '${secret}'`,
    ),
  }
  const charts: Record<Kind, ChartDto> = {
    TABLE: await openToAll(admin, 'charts', await createFilteredChart(admin, datasets.TABLE)),
    SQL: await openToAll(admin, 'charts', await createFilteredChart(admin, datasets.SQL)),
  }
  const filters: Record<Kind, DashboardFilter> = {
    TABLE: { ...regionFilter(datasets.TABLE, 'by-table'), name: '单表区域' },
    SQL: { ...regionFilter(datasets.SQL, 'by-sql'), name: 'SQL区域' },
  }
  const dashboard = await createPublicDashboardApi(
    admin,
    [{ chartId: charts.TABLE.id, x: 0, y: 0, w: 6, h: 4 }, { chartId: charts.SQL.id, x: 6, y: 0, w: 6, h: 4 }],
    [filters.TABLE, filters.SQL],
  )
  return { secret, datasets, charts, filters, dashboard }
}
type Fixture = Awaited<ReturnType<typeof fixture>>

async function accountFor(admin: Api, role: Role): Promise<{ username: string; password: string }> {
  return role === 'ADMIN' ? ADMIN : seedUser(admin, role, 'e2e-viewsql-')
}

/** Opens /charts/new on the dataset and builds "region × SUM(amount)" without saving. */
async function buildUnsavedChart(page: Page, dataset: DatasetDto): Promise<void> {
  await page.goto(`/charts/new?datasetId=${dataset.id}`)
  await expect(tag(page, 'editor-dataset')).toContainText(dataset.name)
  await tag(page, 'type-BAR').click()
  await addFieldToZone(page, 'region', 'dimensions')
  const preview = waitForResponse(page, 'POST', '/api/charts/preview')
  await addFieldToZone(page, 'amount', 'measures')
  await browserJson(preview, 200)
  await waitForChartReady(page)
}

/** Opens the dashboard and gives both filters a value; every card has reloaded when this returns. */
async function openFilteredDashboard(page: Page, f: Fixture): Promise<void> {
  await page.goto(`/dashboards/${f.dashboard.id}`)
  for (const kind of ['TABLE', 'SQL'] as const) await waitForChartReady(dashboardCard(page, f.charts[kind].id))
  for (const kind of ['TABLE', 'SQL'] as const) {
    const data = waitForResponse(page, 'POST', chartDataPath(f.dashboard.id, f.charts[kind].id))
    await selectRegion(page, f.filters[kind].id)
    expect((await data).request().postDataJSON()).toEqual({
      filterValues: [{ filterId: f.filters[kind].id, values: [EAST] }],
    })
    await browserJson(data, 200)
    await waitForChartReady(dashboardCard(page, f.charts[kind].id))
  }
}

/** Clicks "查看 SQL" and checks that the dialog shows exactly what the API returned. */
async function openSqlDialog(
  page: Page, button: Locator, method: string, path: string, params: string[],
): Promise<GeneratedSqlDto> {
  const response = waitForResponse(page, method, path)
  await button.click()
  const body = await browserJson<GeneratedSqlDto>(response, 200)
  const d = dialog(page)
  await expect(tag(d, 'view-sql-text')).toBeVisible()
  expect(await tag(d, 'view-sql-text').textContent()).toBe(body.sql)
  await expect(tag(d, 'view-sql-sha256').locator('code')).toHaveText(body.sqlSha256)
  await expect(tag(d, 'view-sql-datasource-type')).toHaveText('PostgreSQL')
  await expect(tag(d, 'view-sql-timezone')).toHaveText('UTC')
  await expect(tag(d, 'view-sql-limit')).toContainText(String(body.limit))
  expect(body.sql).toContain(`LIMIT ${body.limit + 1}`)
  // Values are bound, not written into the statement.
  expect(body.sql.match(/\?/g) ?? []).toHaveLength(params.length)
  for (const value of params) expect(body.sql).not.toContain(value)
  if (params.length === 0) {
    await expect(tag(d, 'view-sql-no-params')).toBeVisible()
  } else {
    const cells = await tag(d, 'view-sql-param').evaluateAll((rows) =>
      rows.map((row) => [...row.querySelectorAll('td')].map((td) => td.textContent?.trim())),
    )
    expect(cells).toEqual(params.map((value, i) => [String(i + 1), '文本', value]))
  }
  return body
}

async function closeSqlDialog(page: Page): Promise<void> {
  await tag(dialog(page), 'view-sql-close').click()
  await expect(dialog(page)).toBeHidden()
}

/**
 * The fingerprint on screen is the one of the SQL on screen, and the one the backend logged for the
 * query that filled this same chart. Viewing is logged once, without SQL text, and runs nothing.
 */
async function expectMatchesQueryLog(
  shown: GeneratedSqlDto, ids: Record<string, string | number>, executedBefore: number, secrets: string[],
): Promise<void> {
  expect(shown.sqlSha256).toBe(createHash('sha256').update(shown.sql, 'utf8').digest('hex').slice(0, 16))
  await expect.poll(() => queryLog('query.sql_viewed', ids).length).toBe(1)
  const executed = queryLog('query.executed', ids)
  expect(executed, 'viewing the SQL must not run a query').toHaveLength(executedBefore)
  const statement = {
    sqlSha256: shown.sqlSha256, sqlLength: String(shown.sql.length), paramCount: String(shown.params.length),
  }
  expect(executed.at(-1)).toMatchObject(statement)
  const [viewed] = queryLog('query.sql_viewed', ids)
  expect(viewed).toMatchObject(statement)
  for (const text of ['SELECT', ...secrets]) expect(viewed.raw).not.toContain(text)
}

/** Number of `query.executed` lines once the data request the browser just finished is in the log. */
async function executedCount(ids: Record<string, string | number>, atLeast = 1): Promise<number> {
  await expect.poll(() => queryLog('query.executed', ids).length).toBeGreaterThanOrEqual(atLeast)
  return queryLog('query.executed', ids).length
}

/** All three endpoints refuse with 403 and give away nothing about the statement. */
async function expectEndpointsDenied(api: Api, f: Fixture, kind: Kind, message?: string): Promise<void> {
  const calls = [
    ['POST', sqlPath.preview, { spec: specWithFilter(f.datasets[kind]) }],
    ['GET', sqlPath.chart(f.charts[kind].id), undefined],
    ['POST', sqlPath.card(f.dashboard.id, f.charts[kind].id), {
      filterValues: [{ filterId: f.filters[kind].id, values: [EAST] }],
    }],
  ] as const
  for (const [method, path, body] of calls) {
    await test.step(`${method} ${path} → 403`, async () => {
      const res = await api.call(method, path, body)
      const error = await expectError(res, 403, 'FORBIDDEN')
      if (message) expect(error.message).toBe(message)
      expectNothingLeaked(await res.text(), error, f)
    })
  }
}

function expectNothingLeaked(text: string, error: ErrorBody, f: Fixture): void {
  expect(error.details ?? null).toBeNull()
  for (const leak of [f.secret, 'SELECT', 'sqlSha256', 'sqlLength', 'sales_orders']) expect(text).not.toContain(leak)
}

/** Nothing was generated for this user; the charts themselves did load, so the log is being read. */
async function expectNoSqlViewed(f: Fixture, kind: Kind): Promise<void> {
  await executedCount({ chartId: f.charts[kind].id })
  expect(queryLog('query.sql_viewed', { datasetId: f.datasets[kind].id })).toEqual([])
}

test.describe('查看 SQL (#376, US-94)', () => {
  let admin: Api
  test.beforeEach(async () => { admin = await Api.admin() })
  test.afterEach(async () => { await admin.dispose() })

  for (const [role, kind] of [['ADMIN', 'TABLE'], ['ADMIN', 'SQL'], ['EDITOR', 'TABLE']] as const) {
    test(`#376 US-94 ${role} × ${KIND_LABEL[kind]}：三个入口都能查看，指纹与取数日志一致，不执行查询`, async ({
      page, context,
    }) => {
      const f = await fixture(admin)
      const dataset = f.datasets[kind]
      const chart = f.charts[kind]
      const secrets = [f.secret, CONTAINS, EAST]
      const expectInnerSql = (sql: string) => {
        if (kind === 'SQL') expect(sql).toContain(f.secret)
        else expect(sql).not.toContain(f.secret)
      }
      const user = await accountFor(admin, role)
      await uiLogin(page, user.username, user.password)

      await test.step('图表编辑器：未保存的规格', async () => {
        await page.goto(`/charts/new?datasetId=${dataset.id}`)
        await expect(tag(page, 'view-sql')).toBeDisabled()
        await expect(tag(page, 'view-sql-reason')).toHaveText('完成图表配置后可查看 SQL')
        await buildUnsavedChart(page, dataset)
        const ids = { entry: 'CHART_PREVIEW', datasetId: dataset.id, chartId: '-', dashboardId: '-' }
        const before = await executedCount(ids)
        const shown = await openSqlDialog(page, tag(page, 'view-sql'), 'POST', sqlPath.preview, [])
        expectInnerSql(shown.sql)
        await expectMatchesQueryLog(shown, ids, before, secrets)
      })

      await test.step('图表查看页：已保存的图表，可复制 SQL', async () => {
        await page.goto(`/charts/${chart.id}`)
        await waitForChartReady(page)
        const ids = { entry: 'CHART_DATA', datasetId: dataset.id, chartId: chart.id, dashboardId: '-' }
        const before = await executedCount(ids)
        const shown = await openSqlDialog(page, tag(page, 'view-sql'), 'GET', sqlPath.chart(chart.id), [CONTAINS_PARAM])
        await expect(dialog(page)).toContainText(chart.name)
        await expect(tag(page, 'view-sql-ignored-filters')).toHaveCount(0)
        expectInnerSql(shown.sql)
        await expectMatchesQueryLog(shown, ids, before, secrets)

        await context.grantPermissions(['clipboard-read', 'clipboard-write'])
        await tag(dialog(page), 'view-sql-copy').click()
        await expect(tag(dialog(page), 'view-sql-copy')).toHaveText('已复制')
        expect(await page.evaluate(() => navigator.clipboard.readText())).toBe(shown.sql)
      })

      await test.step('仪表盘卡片：带当前筛选值，说明不作用于本图表的筛选器，不重新加载仪表盘', async () => {
        const other = f.filters[kind === 'TABLE' ? 'SQL' : 'TABLE']
        await openFilteredDashboard(page, f)
        const ids = {
          entry: 'DASHBOARD_CHART_DATA', datasetId: dataset.id, chartId: chart.id, dashboardId: f.dashboard.id,
        }
        // First load without filter values, then with one: two different statements.
        const before = await executedCount(ids, 2)
        const executed = queryLog('query.executed', ids)
        expect(executed.at(-1)!.sqlSha256).not.toBe(executed[0].sqlSha256)

        const reloads: string[] = []
        page.on('request', (request) => {
          const path = new URL(request.url()).pathname
          if (path === `${DASHBOARDS}/${f.dashboard.id}` || path.endsWith('/data')) reloads.push(path)
        })
        const path = sqlPath.card(f.dashboard.id, chart.id)
        const sent = page.waitForRequest((request) => new URL(request.url()).pathname === path)
        const shown = await openSqlDialog(
          page, tag(page, `card-view-sql-${chart.id}`), 'POST', path, [CONTAINS_PARAM, EAST],
        )
        // Every filter with a value is sent, unlike the data request (架构 §3.4).
        expect((await sent).postDataJSON()).toEqual({
          filterValues: [f.filters.TABLE, f.filters.SQL].map(({ id }) => ({ filterId: id, values: [EAST] })),
        })
        expect(shown.ignoredFilterIds).toEqual([other.id])
        await expect(tag(page, 'view-sql-ignored-filters')).toHaveText(`这些筛选器不作用于本图表：${other.name}`)
        expectInnerSql(shown.sql)
        await expectMatchesQueryLog(shown, ids, before, secrets)
        await closeSqlDialog(page)
        await expect(page.getByText('筛选配置已变化，正在刷新仪表盘')).toHaveCount(0)
        expect(reloads).toEqual([])
      })
    })
  }

  test(`#376 US-94 EDITOR × ${KIND_LABEL.SQL}：编辑器按钮禁用，查看页和仪表盘在弹窗里说明，三个接口 403 且不泄露 SQL`, async ({
    page,
  }) => {
    const f = await fixture(admin)
    const chart = f.charts.SQL
    const user = await accountFor(admin, 'EDITOR')
    await uiLogin(page, user.username, user.password)

    const expectDeniedDialog = async (button: Locator, method: string, path: string) => {
      const response = waitForResponse(page, method, path)
      await button.click()
      const res = await response
      const error = await browserJson<ErrorBody>(response, 403)
      expect(error).toMatchObject({ code: 'FORBIDDEN', message: DENIED })
      expectNothingLeaked(await res.text(), error, f)
      await expect(tag(dialog(page), 'view-sql-error')).toContainText(DENIED)
      await expect(tag(dialog(page), 'view-sql-content')).toHaveCount(0)
      await expect(page.locator('body')).not.toContainText(f.secret)
      await closeSqlDialog(page)
    }

    await test.step('图表编辑器：规格完整也禁用，并说明原因', async () => {
      await buildUnsavedChart(page, f.datasets.SQL)
      await expect(tag(page, 'view-sql')).toBeDisabled()
      await expect(tag(page, 'view-sql-reason')).toHaveText(DENIED)
    })
    await test.step('图表查看页', async () => {
      await page.goto(`/charts/${chart.id}`)
      await waitForChartReady(page)
      await expectDeniedDialog(tag(page, 'view-sql'), 'GET', sqlPath.chart(chart.id))
    })
    await test.step('仪表盘卡片', async () => {
      await openFilteredDashboard(page, f)
      await expectDeniedDialog(
        tag(page, `card-view-sql-${chart.id}`), 'POST', sqlPath.card(f.dashboard.id, chart.id),
      )
    })

    const editor = await Api.login(user.username, user.password)
    try {
      await expectEndpointsDenied(editor, f, 'SQL', DENIED)
    } finally {
      await editor.dispose()
    }
    await expectNoSqlViewed(f, 'SQL')
  })

  for (const kind of ['TABLE', 'SQL'] as const) {
    test(`#376 US-94 VIEWER × ${KIND_LABEL[kind]}：三个入口都没有按钮，三个接口 403 且不泄露 SQL`, async ({ page }) => {
      const f = await fixture(admin)
      const chart = f.charts[kind]
      const user = await accountFor(admin, 'VIEWER')
      await uiLogin(page, user.username, user.password)

      for (const path of [`/charts/new?datasetId=${f.datasets[kind].id}`, `/charts/${chart.id}/edit`]) {
        await test.step(`图表编辑器 ${path} → 403 页`, async () => {
          await page.goto(path)
          await expect(page.locator('.el-result__title')).toHaveText('403')
          await expect(tag(page, 'view-sql')).toHaveCount(0)
        })
      }
      await test.step('图表查看页', async () => {
        await page.goto(`/charts/${chart.id}`)
        await waitForChartReady(page)
        await expect(page.getByText('查看 SQL')).toHaveCount(0)
      })
      await test.step('仪表盘卡片', async () => {
        await openFilteredDashboard(page, f)
        await expect(tag(page, `card-refresh-${chart.id}`)).toBeVisible()
        await expect(page.getByText('查看 SQL')).toHaveCount(0)
      })

      const viewer = await Api.login(user.username, user.password)
      try {
        await expectEndpointsDenied(viewer, f, kind)
      } finally {
        await viewer.dispose()
      }
      await expectNoSqlViewed(f, kind)
    })
  }

  test('#376 US-94 编辑态里还没保存到仪表盘的卡片走图表自己的接口，不带仪表盘筛选值', async ({ page }) => {
    const ds = await createSyncedSampleDatasource(admin, 'pg', 'e2e-viewsql-')
    const dataset = await createTableDatasetApi(admin, ds.id, ds.schema, 'sales_orders')
    const saved = await createFilteredChart(admin, dataset)
    const added = await createFilteredChart(admin, dataset)
    const dashboard = await createDashboardApi(
      admin, [{ chartId: saved.id, x: 0, y: 0, w: 6, h: 4 }], [{ ...regionFilter(dataset), defaultValues: [EAST] }],
    )
    await uiLogin(page, ADMIN.username, ADMIN.password)
    await page.goto(`/dashboards/${dashboard.id}?mode=edit`)
    await waitForChartReady(dashboardCard(page, saved.id))
    await tag(page, 'add-chart').click()
    await page.locator('input[data-test="add-chart-search"], [data-test="add-chart-search"] input').fill(added.name)
    await tag(page, `add-chart-btn-${added.id}`).click()
    await tag(page, 'add-chart-close').click()
    await expect(tag(page, `card-unsaved-${added.id}`)).toBeVisible()
    await waitForChartReady(dashboardCard(page, added.id))

    const ids = { entry: 'CHART_DATA', datasetId: dataset.id, chartId: added.id, dashboardId: '-' }
    const before = await executedCount(ids)
    const unsaved = await openSqlDialog(
      page, tag(page, `card-view-sql-${added.id}`), 'GET', sqlPath.chart(added.id), [CONTAINS_PARAM],
    )
    await expectMatchesQueryLog(unsaved, ids, before, [CONTAINS, EAST])
    await closeSqlDialog(page)

    // The saved card next to it goes through the dashboard and carries the filter's default value.
    await openSqlDialog(
      page, tag(page, `card-view-sql-${saved.id}`), 'POST', sqlPath.card(dashboard.id, saved.id), [CONTAINS_PARAM, EAST],
    )
  })
})
