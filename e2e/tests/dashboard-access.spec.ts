import { expect, test } from '@playwright/test'
import { Api, expectError, seedUser } from '../support/api'
import {
  createRegionAmountBarChartApi, createSyncedSampleDatasource, createTableDatasetApi,
  expectedRegionAmounts, expectRegionAmountQueryResult, type FieldValuesDto, type QueryResultDto,
} from '../support/chart'
import {
  asSeenByOthers, chartDataPath, createDashboardApi, createPublicDashboardApi, dashboardWrite, DASHBOARDS, EAST,
  getDashboard, regionFilter,
} from '../support/dashboard'
import { uniq } from '../support/env'
import { openToAll } from '../support/visibility'

async function fixture(admin: Api) {
  const ds = await createSyncedSampleDatasource(admin, 'pg', 'e2e-dash-acl-')
  const dataset = await createTableDatasetApi(admin, ds.id, ds.schema, 'sales_orders')
  const chart = await openToAll(admin, 'charts', await createRegionAmountBarChartApi(admin, dataset))
  const filter = regionFilter(dataset)
  const dashboard = await createPublicDashboardApi(admin, [{ chartId: chart.id, x: 0, y: 0, w: 6, h: 4 }], [filter])
  const detail = `${DASHBOARDS}/${dashboard.id}`
  const data = chartDataPath(dashboard.id, chart.id)
  const values = `${detail}/filters/${filter.id}/values`
  const create = { name: uniq('越权新增-'), layout: dashboard.layout, filters: dashboard.filters }
  const update = { ...dashboardWrite(dashboard), name: uniq('越权更名-') }
  const filterValues = [{ filterId: filter.id, values: [EAST] }]
  const mutations = [
    ['POST', DASHBOARDS, create],
    ['PUT', detail, update],
    ['DELETE', detail, undefined],
  ] as const
  const reads = [['GET', DASHBOARDS, undefined], ['GET', detail, undefined], ['GET', values, undefined]] as const
  const readWithPost = ['POST', data, { filterValues }] as const
  return { dataset, chart, filter, dashboard, detail, data, values, create, filterValues, mutations, reads, readWithPost }
}

async function expectUnchanged(admin: Api, f: Awaited<ReturnType<typeof fixture>>) {
  expect(await getDashboard(admin, f.dashboard.id)).toEqual(f.dashboard)
  const possibleCreation = await admin.get(`${DASHBOARDS}?q=${encodeURIComponent(f.create.name)}`)
  expect(possibleCreation.status()).toBe(200)
  expect(await possibleCreation.json()).toMatchObject({ total: 0, items: [] })
}

test.describe('#190 仪表盘权限与 CSRF', () => {
  let admin: Api
  test.beforeEach(async () => { admin = await Api.admin() })
  test.afterEach(async () => { await admin.dispose() })

  test('#190 七个仪表盘端点未登录 → 401，写与取数请求带有效 CSRF', async () => {
    const f = await fixture(admin)
    const anon = await Api.anonymous()
    try {
      for (const [method, path, body] of [...f.reads, ...f.mutations, f.readWithPost]) {
        await test.step(`${method} ${path}`, async () => {
          await expectError(await anon.call(method, path, body), 401, 'UNAUTHENTICATED')
        })
      }
      await expectUnchanged(admin, f)
    } finally {
      await anon.dispose()
    }
  })

  test('#190 四个非 GET 仪表盘端点已登录但缺 CSRF → 403，仪表盘未变', async () => {
    const f = await fixture(admin)
    for (const [method, path, data] of [...f.mutations, f.readWithPost]) {
      await test.step(`${method} ${path}`, async () => {
        const response = await admin.ctx.fetch(path, { method, data })
        await expectError(response, 403, 'CSRF_INVALID')
      })
    }
    await expectUnchanged(admin, f)
  })

  test('#190 VIEWER 写仪表盘和读数据集字段候选值 → 403，仪表盘未变', async () => {
    const f = await fixture(admin)
    const user = await seedUser(admin, 'VIEWER', 'e2e-dash-acl-')
    const viewer = await Api.login(user.username, user.password)
    try {
      for (const [method, path, body] of f.mutations) {
        await test.step(`${method} ${path}`, async () => {
          await expectError(await viewer.call(method, path, body), 403, 'FORBIDDEN')
        })
      }
      await expectError(await viewer.get(`/api/datasets/${f.dataset.id}/fields/${f.filter.fieldId}/values`), 403, 'FORBIDDEN')
      await expectUnchanged(admin, f)
    } finally {
      await viewer.dispose()
    }
  })

  test('#190 非所有者 EDITOR 改删仪表盘 → 403，允许列表与详情查看、使用别人的图表建自己的仪表盘', async () => {
    const f = await fixture(admin)
    const user = await seedUser(admin, 'EDITOR', 'e2e-dash-acl-')
    const editor = await Api.login(user.username, user.password)
    try {
      for (const [method, path, body] of f.mutations.slice(1)) {
        await test.step(`${method} ${path}`, async () => {
          await expectError(await editor.call(method, path, body), 403, 'FORBIDDEN')
        })
      }
      await expectUnchanged(admin, f)
      const listed = await editor.get(`${DASHBOARDS}?q=${encodeURIComponent(f.dashboard.name)}`)
      expect(listed.status(), await listed.text()).toBe(200)
      expect(await listed.json()).toMatchObject({
        total: 1, items: [{ id: f.dashboard.id, ownerId: f.dashboard.ownerId, chartCount: 1 }],
      })
      expect(await getDashboard(editor, f.dashboard.id)).toEqual(asSeenByOthers(f.dashboard))
      const own = await createDashboardApi(editor, f.dashboard.layout, [])
      expect(own.ownerId).toBe(user.id)
      expect(own.charts).toEqual([expect.objectContaining({ id: f.chart.id, ownerId: f.chart.ownerId })])
    } finally {
      await editor.dispose()
    }
  })

  test('#190 US-63 VIEWER 查仪表盘、候选值和获准取数 → 200，传另一仪表盘的筛选器 → 400', async () => {
    const f = await fixture(admin)
    const foreignFilter = regionFilter(f.dataset, 'other-region')
    const other = await createPublicDashboardApi(admin, [], [foreignFilter])
    expect(other.filters[0].id).toBe(foreignFilter.id)
    const user = await seedUser(admin, 'VIEWER', 'e2e-dash-acl-')
    const viewer = await Api.login(user.username, user.password)
    try {
      const listed = await viewer.get(`${DASHBOARDS}?q=${encodeURIComponent(f.dashboard.name)}`)
      expect(listed.status(), await listed.text()).toBe(200)
      expect(await listed.json()).toMatchObject({ total: 1, items: [{ id: f.dashboard.id, chartCount: 1 }] })
      expect(await getDashboard(viewer, f.dashboard.id)).toEqual(asSeenByOthers(f.dashboard))

      const candidates = await viewer.get(f.values)
      expect(candidates.status(), await candidates.text()).toBe(200)
      const { values, truncated } = (await candidates.json()) as FieldValuesDto
      expect(truncated).toBe(false)
      expect([...values].sort()).toEqual(expectedRegionAmounts().map(({ region }) => region).sort())

      const allowed = await viewer.post(f.data, { filterValues: f.filterValues })
      expect(allowed.status(), await allowed.text()).toBe(200)
      expectRegionAmountQueryResult(
        (await allowed.json()) as QueryResultDto, 'VIEWER 使用本仪表盘筛选器',
        expectedRegionAmounts().filter(({ region }) => region === EAST),
      )
      const foreign = await viewer.post(f.data, { filterValues: [{ filterId: foreignFilter.id, values: [EAST] }] })
      const error = await expectError(foreign, 400, 'VALIDATION_FAILED')
      expect(error.fieldErrors).toEqual([
        expect.objectContaining({ field: 'filterValues[0].filterId', code: 'NOT_FOUND' }),
      ])
      const foreignCandidates = await viewer.get(`${f.detail}/filters/${foreignFilter.id}/values`)
      const missing = await expectError(foreignCandidates, 404, 'NOT_FOUND')
      expect(missing.details).toMatchObject({ resourceType: 'DASHBOARD_FILTER' })
      await expectUnchanged(admin, f)
    } finally {
      await viewer.dispose()
    }
  })
})
