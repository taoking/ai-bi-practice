import { expect, test } from '@playwright/test'
import { Api, seedUser, type User } from '../support/api'
import {
  createRegionAmountBarChartApi,
  createSyncedSampleDatasource,
  createTableDatasetApi,
  expectRegionAmountQueryResult,
  type QueryResultDto,
} from '../support/chart'
import { ADMIN, BASE_URL } from '../support/env'
import { uiLogin } from '../support/ui'

// Manual release check (OP-10 / #193): runs only against the v1.0.0 release stack, started as
// described in docker-compose.release.yml. The regular E2E run skips it.
test.skip(!process.env.AIBI_RELEASE_BOOT_STARTED_MS, 'release smoke: set AIBI_RELEASE_BOOT_STARTED_MS')

test('v1.0.0 fresh-volume login and ten concurrent dashboard viewers', async ({ browser, page, request }) => {
  test.setTimeout(120_000)
  const health = await request.get('/api/health')
  expect(health.status()).toBe(200)
  expect(await health.json()).toEqual({ status: 'UP' })
  expect((await request.get('/healthz')).status()).toBe(200)
  await uiLogin(page, ADMIN.username, ADMIN.password)
  const start = Number(process.env.AIBI_RELEASE_BOOT_STARTED_MS)
  expect(start).toBeGreaterThan(0)
  const bootSeconds = (Date.now() - start) / 1000
  console.log(`Fresh volume to browser login: ${bootSeconds.toFixed(1)} seconds`)
  expect(bootSeconds).toBeLessThanOrEqual(300)

  const admin = await Api.admin()
  try {
    // The boot time is only meaningful on a fresh volume: only the initial admin, no datasource.
    const users = await admin.get('/api/users?page=1&size=100')
    expect(users.status()).toBe(200)
    const userPage = await users.json() as { total: number, items: { username: string }[] }
    expect(userPage.total, 'release smoke needs a fresh metadb volume').toBe(1)
    expect(userPage.items[0].username).toBe(ADMIN.username)
    const sources = await admin.get('/api/datasources?page=1&size=100')
    expect(sources.status()).toBe(200)
    expect((await sources.json() as { total: number }).total, 'release smoke needs a fresh metadb volume').toBe(0)

    const source = await createSyncedSampleDatasource(admin, 'pg', 'release-smoke-')
    const dataset = await createTableDatasetApi(admin, source.id, source.schema, 'sales_orders')
    const chart = await createRegionAmountBarChartApi(admin, dataset, '按地区汇总销售额')
    const created = await admin.post('/api/dashboards', {
      name: 'v1.0 发布验证仪表盘',
      layout: [{ chartId: chart.id, x: 0, y: 0, w: 8, h: 5 }],
      filters: [],
    })
    expect(created.status(), await created.text()).toBe(201)
    const dashboard = await created.json() as { id: number, name: string }

    const viewers: (User & { password: string })[] = []
    for (let index = 0; index < 10; index++) {
      viewers.push(await seedUser(admin, 'VIEWER', 'release-'))
    }

    const contexts = await Promise.all(viewers.map(() => browser.newContext({ baseURL: BASE_URL })))
    try {
      const pages = await Promise.all(contexts.map(context => context.newPage()))
      await Promise.all(viewers.map((viewer, index) => uiLogin(pages[index], viewer.username, viewer.password)))
      await Promise.all(pages.map(async (viewerPage, index) => {
        const dataResponse = viewerPage.waitForResponse(response =>
          response.request().method() === 'POST' &&
          response.url().endsWith(`/api/dashboards/${dashboard.id}/charts/${chart.id}/data`)
        )
        await viewerPage.goto(`/dashboards/${dashboard.id}`)
        await expect(viewerPage.locator('[data-test="title"]')).toHaveText(dashboard.name)
        const data = await dataResponse
        expect(data.status()).toBe(200)
        expectRegionAmountQueryResult(await data.json() as QueryResultDto, viewers[index].username)
        await expect(viewerPage.locator('[data-testid="chart-container"]'))
          .toHaveAttribute('data-render-state', 'ready')
      }))
    } finally {
      await Promise.all(contexts.map(context => context.close()))
    }
    console.log('Independent concurrent viewer sessions with exact query results: 10/10')
  } finally {
    await admin.dispose()
  }
})
