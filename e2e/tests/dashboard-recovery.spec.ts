import { expect, test } from '@playwright/test'
import { Api, seedUser, type ErrorBody } from '../support/api'
import {
  buildRegionAmountBarSpec, buildRegionAmountPieSpec, createRegionAmountBarChartApi, createSyncedSampleDatasource,
  createTableDatasetApi, expectedRegionAmounts, expectBarChartRenderedRegions, expectPieChartRenderedRegions,
  expectRegionAmountQueryResult, type ChartDto,
} from '../support/chart'
import {
  asSeenByOthers, browserJson, chartDataPath, createPublicDashboardApi, dashboardCard, dashboardWrite, DASHBOARDS, EAST,
  regionFilter, selectRegion, updateDashboard, waitForResponse, type DashboardDto, type DashboardQueryResult,
} from '../support/dashboard'
import { uiLogin } from '../support/ui'
import { openToAll } from '../support/visibility'

for (const change of ['excluded', 'deleted'] as const) {
  test(`#190 US-63 已打开的 VIEWER 页面恢复过期筛选器：${change === 'excluded' ? '移出作用范围 (ignoredFilterIds)' : '已删除 (400 NOT_FOUND)'}`, async ({ page }) => {
    const admin = await Api.admin()
    try {
      const user = await seedUser(admin, 'VIEWER', 'e2e-dash-stale-')
      const ds = await createSyncedSampleDatasource(admin, 'pg', 'e2e-dash-stale-')
      const dataset = await createTableDatasetApi(admin, ds.id, ds.schema, 'sales_orders')
      const chart = await openToAll(admin, 'charts', await createRegionAmountBarChartApi(admin, dataset))
      const filter = regionFilter(dataset)
      const dashboard = await createPublicDashboardApi(admin, [{ chartId: chart.id, x: 0, y: 0, w: 12, h: 4 }], [filter])
      const path = `/dashboards/${dashboard.id}`
      const dataPath = chartDataPath(dashboard.id, chart.id)
      const chartRoot = dashboardCard(page, chart.id)
      const allRegions = expectedRegionAmounts()
      const east = allRegions.filter(({ region }) => region === EAST)

      await uiLogin(page, user.username, user.password)
      await page.goto('/dashboards')
      await expect(page.getByRole('heading', { name: '仪表盘' })).toBeVisible()
      await expect(page.locator('[data-test="dashboard-create"]')).toHaveCount(0)
      const initial = waitForResponse(page, 'POST', dataPath)
      await page.goto(`${path}?mode=edit`)
      await expect(page).toHaveURL(new RegExp(`${path}$`))
      await expect(page.locator('[data-test="enter-edit"], [data-test="delete-dashboard"]')).toHaveCount(0)
      expectRegionAmountQueryResult(await browserJson<DashboardQueryResult>(initial, 200), 'VIEWER 初次打开', allRegions)

      const filtered = waitForResponse(page, 'POST', dataPath)
      await selectRegion(page, filter.id)
      expectRegionAmountQueryResult(await browserJson<DashboardQueryResult>(filtered, 200), 'VIEWER 初次筛选', east)
      await expectBarChartRenderedRegions(page, '服务端修改前显示华东', east, chartRoot)

      const filters = change === 'excluded' ? [{ ...filter, excludedChartIds: [chart.id] }] : []
      const updated = await updateDashboard(admin, dashboard.id, { ...dashboardWrite(dashboard), filters })
      expect(updated.version).toBe(dashboard.version + 1)

      const stale = waitForResponse(page, 'POST', dataPath)
      const reload = waitForResponse(page, 'GET', `${DASHBOARDS}/${dashboard.id}`)
      const recovered = page.waitForResponse((response) => {
        const request = response.request()
        return request.method() === 'POST' && new URL(response.url()).pathname === dataPath
          && request.postDataJSON()?.filterValues?.length === 0
      })
      await page.locator(`[data-test="card-refresh-${chart.id}"]`).click()
      expect((await stale).request().postDataJSON()).toEqual({ filterValues: [{ filterId: filter.id, values: [EAST] }] })
      if (change === 'excluded') {
        const result = await browserJson<DashboardQueryResult>(stale, 200)
        expect(result.ignoredFilterIds).toEqual([filter.id])
        expectRegionAmountQueryResult(result, '旧筛选器被服务端忽略', allRegions)
      } else {
        const error = await browserJson<ErrorBody>(stale, 400)
        expect(error.code).toBe('VALIDATION_FAILED')
        expect(error.fieldErrors).toEqual([
          expect.objectContaining({ field: 'filterValues[0].filterId', code: 'NOT_FOUND' }),
        ])
      }
      await expect(page.getByText('筛选配置已变化，正在刷新仪表盘')).toBeVisible()
      // A filter that applies to no chart they see is not told to a VIEWER (按人可见范围设计 §6.1).
      expect(updated.filters).toHaveLength(change === 'excluded' ? 1 : 0)
      expect(await browserJson<DashboardDto>(reload, 200)).toEqual({ ...asSeenByOthers(updated), filters: [] })
      const fresh = await browserJson<DashboardQueryResult>(recovered, 200)
      expect(fresh.ignoredFilterIds ?? []).toEqual([])
      expectRegionAmountQueryResult(fresh, '配置刷新后重新取数', allRegions)
      await expectBarChartRenderedRegions(page, '页面恢复并渲染所有区域', allRegions, chartRoot)
      await expect(page.locator(`[data-test="filter-item-${filter.id}"]`)).toHaveCount(0)
    } finally {
      await admin.dispose()
    }
  })
}

test('#190 #210 已打开的仪表盘：卡片刷新与整页刷新都读取最新保存的图表规格', async ({ page }) => {
  const admin = await Api.admin()
  try {
    const user = await seedUser(admin, 'VIEWER', 'e2e-dash-rf-')
    const ds = await createSyncedSampleDatasource(admin, 'pg', 'e2e-dash-rf-')
    const dataset = await createTableDatasetApi(admin, ds.id, ds.schema, 'sales_orders')
    const chart = await openToAll(admin, 'charts', await createRegionAmountBarChartApi(admin, dataset))
    const dashboard = await createPublicDashboardApi(admin, [{ chartId: chart.id, x: 0, y: 0, w: 12, h: 4 }], [])
    const dataPath = chartDataPath(dashboard.id, chart.id)
    const chartRoot = dashboardCard(page, chart.id)
    const allRegions = expectedRegionAmounts()

    async function saveSpec(current: ChartDto, spec: Record<string, unknown>): Promise<ChartDto> {
      const response = await admin.put(`/api/charts/${chart.id}`, {
        name: current.name, description: current.description, spec, version: current.version,
      })
      expect(response.status(), await response.text()).toBe(200)
      const saved = (await response.json()) as ChartDto
      expect(saved.chartType).toBe(spec.chartType)
      return saved
    }

    async function refresh(trigger: string, context: string) {
      const specRead = waitForResponse(page, 'GET', `/api/charts/${chart.id}`)
      const data = waitForResponse(page, 'POST', dataPath)
      await page.locator(`[data-test="${trigger}"]`).click()
      expect((await specRead).status()).toBe(200)
      expectRegionAmountQueryResult(await browserJson<DashboardQueryResult>(data, 200), context, allRegions)
    }

    await uiLogin(page, user.username, user.password)
    const initial = waitForResponse(page, 'POST', dataPath)
    await page.goto(`/dashboards/${dashboard.id}`)
    expectRegionAmountQueryResult(await browserJson<DashboardQueryResult>(initial, 200), '初次打开', allRegions)
    await expectBarChartRenderedRegions(page, '初次打开渲染柱图', allRegions, chartRoot)

    const asPie = await saveSpec(chart, buildRegionAmountPieSpec(dataset))
    await refresh(`card-refresh-${chart.id}`, '卡片刷新取数')
    await expectPieChartRenderedRegions(page, '卡片刷新后按新规格渲染饼图', allRegions, chartRoot)

    await saveSpec(asPie, buildRegionAmountBarSpec(dataset))
    await refresh('refresh-all', '整页刷新取数')
    await expectBarChartRenderedRegions(page, '整页刷新后按新规格渲染柱图', allRegions, chartRoot)
  } finally {
    await admin.dispose()
  }
})
