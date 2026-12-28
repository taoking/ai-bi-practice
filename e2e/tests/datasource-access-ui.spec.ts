// 数据源使用授权在页面上的提示（#493，PRD US-95，CR-007 §3.1、§6.5）：授权面板的收紧确认和“已经公开的内容”、
// 编辑器、数据集详情、筛选器和联动弹窗、两处保存提示。接口的越权用例见 datasource-access.spec.ts。
import { expect, test, type Page } from '@playwright/test'
import { accessFixture, NOT_GRANTED, type AccessFixture } from '../support/access'
import { Api } from '../support/api'
import { createTableDatasetApi, waitForChartReady, type ChartDto, type DatasetDto } from '../support/chart'
import { amountSpec, updateChartSpec } from '../support/crossFilter'
import {
  browserJson, chartDataPath, dashboardCard, DASHBOARDS, getDashboard, waitForResponse, type DashboardDto,
} from '../support/dashboard'
import { ADMIN, uniq } from '../support/env'
import { setAccess } from '../support/grants'
import { SEARCH, uiLogin } from '../support/ui'

const CHART_NOTICE = '保存后，可见范围内的用户都能看到这张图的数据，即使他们没有该数据源的使用授权。'
const DASHBOARD_NOTICE =
  '保存后，可见范围内的用户都能看到筛选器字段的全部取值（前提是仪表盘上有其可查看的相关图表），并能按筛选器和联动字段任意切分可查看图表的数据。这些取值不受图表自身条件限制；可见范围内的用户包括没有该数据源使用授权的人。'
const PANEL_NOTICE = '这里只管谁能用这个数据源做图。已经做好的图表、报表、仪表盘筛选器和联动，各自可见范围内的用户仍能看、能用。'

const tag = (root: Page | ReturnType<Page['locator']>, name: string) => root.locator(`[data-test="${name}"]`)
/** `data-test` is on the wrapper or on the control itself, depending on the Element Plus component. */
const field = (page: Page, name: string) =>
  page.locator(`input[data-test="${name}"], textarea[data-test="${name}"], [data-test="${name}"] input`)
const notGranted = (page: Page) => tag(page, 'not-granted')

test.describe('数据源使用授权的页面提示 (#493, US-95)', () => {
  let admin: Api
  let f: AccessFixture
  test.beforeEach(async () => {
    admin = await Api.admin()
    f = await accessFixture(admin)
  })
  test.afterEach(async () => {
    await f?.dispose()
    await admin.dispose()
  })

  test('#493 US-95 授权面板：放开时一直警告；收紧时列出受影响的编辑者，漏掉的人要确认；保存后立即生效', async ({ page }) => {
    const { ds, owner, stranger, strangerApi } = f
    const access = `/api/datasources/${ds.id}/access`
    await uiLogin(page, ADMIN.username, ADMIN.password)
    await page.goto(`/datasources/${ds.id}`)
    await expect(tag(page, 'access-mode-tag')).toHaveText('只限指定的编辑者')
    await page.getByRole('tab', { name: '使用授权' }).click()
    await expect(tag(page, 'access-notice')).toContainText(PANEL_NOTICE)
    await expect(tag(page, `grant-${owner.id}`)).toContainText(owner.username)

    await test.step('放开', async () => {
      await tag(page, 'mode-all').click()
      await expect(tag(page, 'all-editors-warning')).toBeVisible()
      const saved = waitForResponse(page, 'PUT', access)
      await tag(page, 'access-save').click()
      await browserJson(saved, 200)
      await expect(tag(page, 'access-mode-tag')).toHaveText('所有编辑者可用')
      expect((await strangerApi.get(`/api/datasources/${ds.id}`)).status()).toBe(200)
      await page.goto('/datasources')
      await expect(tag(page, 'open-notice')).toContainText(/有 \d+ 个数据源对所有编辑者开放/)
      await expect(tag(page, 'open-notice').locator('.el-alert__close-btn')).toHaveCount(0)
      await page.locator(SEARCH).fill(ds.name)
      await expect(tag(page, 'name')).toHaveText([ds.name])
      await expect(tag(page, 'access-mode')).toHaveText('所有编辑者可用')
    })
    // While it is open, somebody without a grant makes a dataset: the one who would lose it.
    await createTableDatasetApi(strangerApi, ds.id, ds.schema, 'sales_orders')

    await test.step('收紧', async () => {
      await page.goto(`/datasources/${ds.id}`)
      await page.getByRole('tab', { name: '使用授权' }).click()
      await tag(page, 'mode-granted').click()
      await expect(tag(page, `affected-${stranger.id}`)).toContainText(`${stranger.username}）：1 个数据集`)
      await expect(tag(page, `affected-${stranger.id}`).locator('input')).not.toBeChecked()
      await expect(tag(page, `affected-${owner.id}`).locator('input')).toBeChecked()
      await expect(tag(page, 'affected-caveat')).toContainText('只用别人的数据集做图的编辑者不在这里列出')

      let writes = 0
      page.on('request', (r) => { if (r.method() === 'PUT' && new URL(r.url()).pathname === access) writes++ })
      await tag(page, 'access-save').click()
      const confirm = page.getByRole('dialog', { name: '收紧使用范围' })
      await expect(confirm).toContainText('这 1 名编辑者名下有这个数据源的数据集，但不在授权名单里，保存后不能再使用')
      await expect(confirm).toContainText(stranger.username)
      await confirm.getByRole('button', { name: '返回检查' }).click()
      await expect(confirm).toBeHidden()
      expect(writes).toBe(0)
      expect((await strangerApi.get(`/api/datasources/${ds.id}`)).status()).toBe(200)

      const saved = waitForResponse(page, 'PUT', access)
      await tag(page, 'access-save').click()
      await confirm.getByRole('button', { name: '仍然保存' }).click()
      const settings = await browserJson<{ accessMode: string; grants: { userId: number }[] }>(saved, 200)
      expect(settings.accessMode).toBe('GRANTED')
      expect(settings.grants.map(({ userId }) => userId)).toEqual([owner.id])
      await expect(tag(page, 'access-mode-tag')).toHaveText('只限指定的编辑者')
      expect((await strangerApi.get(`/api/datasources/${ds.id}`)).status()).toBe(403)
      expect((await f.ownerApi.get(`/api/datasources/${ds.id}`)).status()).toBe(200)
    })
  })

  test('#493 US-95 授权面板“已经公开的内容”：列出图表、筛选器和联动，标出已停用的，能点进去；收紧后仍在', async ({ page }) => {
    const { ds, charts, dashboard, dataset } = f
    await updateChartSpec(admin, charts.source.id, amountSpec(dataset, 'TABLE', ['city']))
    await setAccess(admin, ds.id, 'GRANTED', [])
    await uiLogin(page, ADMIN.username, ADMIN.password)
    await page.goto(`/datasources/${ds.id}`)
    await page.getByRole('tab', { name: '使用授权' }).click()
    await expect(tag(page, 'published-charts').locator('[data-test^="published-chart-"]')).toHaveCount(4)
    for (const chart of Object.values(charts)) await expect(tag(page, `published-chart-${chart.id}`)).toHaveText(chart.name)
    await expect(tag(page, 'published-dashboards').locator('[data-test^="published-dashboard-"]')).toHaveCount(1)
    await expect(tag(page, `usage-${dashboard.id}`)).toHaveText(/2 个筛选器，1 项联动\s*其中 1 项联动已停用/)

    // Removed by its owner, who has no grant any more: gone after a refresh.
    expect((await f.ownerApi.delete(`/api/charts/${charts.spare.id}`)).status()).toBe(204)
    await tag(page, 'published-refresh').click()
    await expect(tag(page, 'published-charts').locator('[data-test^="published-chart-"]')).toHaveCount(3)
    await tag(page, `published-dashboard-${dashboard.id}`).click()
    await expect(page).toHaveURL(new RegExp(`/dashboards/${dashboard.id}$`))
    await waitForChartReady(dashboardCard(page, charts.total.id))
  })

  test('#493 US-95 没有授权的编辑者：列表里没有它的数据集，图表和仪表盘照常显示，查看 SQL 在弹窗里说明', async ({ page }) => {
    const { stranger, dataset, charts, dashboard } = f
    await uiLogin(page, stranger.username, stranger.password)
    await page.goto('/datasets')
    // Other datasources may be open to all editors: wait for the answer to this search. The page repeats the search
    // text when it finds nothing, so look at the rows.
    const found = page.waitForResponse((r) => {
      const { pathname, searchParams } = new URL(r.url())
      return pathname === '/api/datasets' && searchParams.get('q') === dataset.name
    })
    await page.locator(SEARCH).fill(dataset.name)
    expect(await browserJson(found, 200)).toMatchObject({ items: [], total: 0 })
    await expect(page.locator('.el-empty__description')).toBeVisible()
    await expect(tag(page, 'name')).toHaveCount(0)

    const expectSqlRefused = async (button: string, method: string, path: string) => {
      const response = waitForResponse(page, method, path)
      await tag(page, button).click()
      expect(await browserJson<{ code: string }>(response, 403)).toMatchObject({ code: 'DATASOURCE_NOT_GRANTED' })
      await expect(tag(page, 'view-sql-error')).toContainText(NOT_GRANTED)
      await expect(tag(page, 'view-sql-content')).toHaveCount(0)
      await tag(page, 'view-sql-close').click()
      await expect(tag(page, 'view-sql-error')).toBeHidden()
    }
    await page.goto(`/charts/${charts.source.id}`)
    await waitForChartReady(page)
    await expectSqlRefused('view-sql', 'GET', `/api/charts/${charts.source.id}/sql`)
    await page.goto(`/dashboards/${dashboard.id}`)
    for (const id of [charts.source.id, charts.total.id, charts.city.id]) await waitForChartReady(dashboardCard(page, id))
    await expectSqlRefused(
      `card-view-sql-${charts.source.id}`, 'POST', chartDataPath(dashboard.id, charts.source.id).replace(/data$/, 'sql'),
    )
  })

  test('#493 US-95 图表编辑器：保存前提示公开；打开后被撤销，保存时在原位说明、草稿还在；再打开时说明并能去查看页', async ({ page }) => {
    const { owner, charts: { source } } = f
    await uiLogin(page, owner.username, owner.password)
    await page.goto(`/charts/${source.id}/edit`)
    await expect(tag(page, 'publish-notice')).toContainText(CHART_NOTICE)
    await waitForChartReady(page)
    await setAccess(admin, f.ds.id, 'GRANTED', [])

    const name = uniq('e2e-access-draft-')
    await field(page, 'chart-name-input').fill(name)
    const refused = waitForResponse(page, 'PUT', `/api/charts/${source.id}`)
    await tag(page, 'save').click()
    await browserJson(refused, 403)
    await expect(notGranted(page)).toContainText(`${NOT_GRANTED}。`)
    await expect(notGranted(page)).toContainText('图表没有保存，页面上的修改还在。')
    await expect(field(page, 'chart-name-input')).toHaveValue(name)
    expect(((await (await admin.get(`/api/charts/${source.id}`)).json()) as ChartDto).name).toBe(source.name)

    // The draft is still good: with the grant back, the same page saves it.
    await setAccess(admin, f.ds.id, 'GRANTED', [owner.id])
    const accepted = waitForResponse(page, 'PUT', `/api/charts/${source.id}`)
    await tag(page, 'save').click()
    expect((await browserJson<ChartDto>(accepted, 200)).name).toBe(name)

    await setAccess(admin, f.ds.id, 'GRANTED', [])
    await page.goto(`/charts/${source.id}/edit`)
    await expect(notGranted(page)).toContainText('没有授权不能编辑这张图表，图表的数据仍可以查看。')
    await expect(tag(page, 'config-panel')).toHaveCount(0)
    await tag(page, 'not-granted-open-view').click()
    await expect(page).toHaveURL(new RegExp(`/charts/${source.id}$`))
    await waitForChartReady(page)
  })

  test('#493 US-95 数据集详情：打开后被撤销，保存时在原位说明、修改还在；再打开时说明原因，不退回列表', async ({ page }) => {
    const { owner, dataset } = f
    await uiLogin(page, owner.username, owner.password)
    await page.goto(`/datasets/${dataset.id}`)
    const name = uniq('e2e-access-draft-')
    await field(page, 'name-input').fill(name)
    await setAccess(admin, f.ds.id, 'GRANTED', [])
    const refused = waitForResponse(page, 'PUT', `/api/datasets/${dataset.id}`)
    await tag(page, 'save').click()
    await browserJson(refused, 403)
    await expect(notGranted(page)).toContainText(`${NOT_GRANTED}。`)
    await expect(notGranted(page)).toContainText('数据集没有保存，页面上的修改还在。')
    await expect(field(page, 'name-input')).toHaveValue(name)
    expect(((await (await admin.get(`/api/datasets/${dataset.id}`)).json()) as DatasetDto).name).toBe(dataset.name)

    page.on('dialog', (d) => void d.accept())
    await page.goto(`/datasets/${dataset.id}`)
    await expect(notGranted(page)).toContainText('用这个数据集做好的图表和仪表盘仍可以查看。')
    await expect(page).toHaveURL(new RegExp(`/datasets/${dataset.id}$`))
    await expect(tag(page, 'fields')).toHaveCount(0)
    await expect(page.getByText(dataset.name)).toHaveCount(0)
  })

  test('#493 US-95 仪表盘：保存提示；撤销后两个弹窗锁住绑定并说明；加图被拒时逐条指出，按提示排除后能保存', async ({ page }) => {
    test.setTimeout(120_000)
    const { owner, charts, dashboard } = f
    const path = `${DASHBOARDS}/${dashboard.id}`
    await setAccess(admin, f.ds.id, 'GRANTED', [])
    await uiLogin(page, owner.username, owner.password)
    await page.goto(`/dashboards/${dashboard.id}`)
    await waitForChartReady(dashboardCard(page, charts.total.id))
    await expect(tag(page, 'publish-notice')).toHaveCount(0)
    await tag(page, 'enter-edit').click()
    await expect(tag(page, 'publish-notice')).toContainText(DASHBOARD_NOTICE)

    await tag(page, 'add-chart').click()
    await field(page, 'add-chart-search').fill(charts.spare.name)
    await tag(page, `add-chart-btn-${charts.spare.id}`).click()
    await expect(tag(page, `add-chart-btn-${charts.spare.id}`)).toHaveText('已添加')
    await tag(page, 'add-chart-close').click()
    const refused = waitForResponse(page, 'PUT', path)
    await tag(page, 'save-dashboard').click()
    await browserJson(refused, 400)
    await expect(tag(page, 'refused-item')).toHaveCount(3)
    // The contract does not say in which order the errors come.
    const filterText = '你没有这个数据源的使用授权，不能让筛选器作用到更多图表，请排除新加的图表'
    expect((await tag(page, 'refused-item').allInnerTexts()).map((text) => text.trim()).sort()).toEqual([
      `第 1 个筛选器「区域」：${filterText}`,
      `第 2 个筛选器「下单日期」：${filterText}`,
      `第 1 张图表「${charts.source.name}」的联动：你没有这个数据源的使用授权，不能让联动作用到更多图表，请排除新加的图表`,
    ].sort())
    expect(await getDashboard(admin, dashboard.id)).toEqual(dashboard)

    await test.step('筛选器弹窗：绑定锁住，仍能排除图表', async () => {
      await tag(page, 'config-filters').click()
      for (const { id } of dashboard.filters) {
        await tag(page, `filter-list-item-${id}`).click()
        await expect(notGranted(page)).toContainText('不能改这个筛选器绑定的数据集、字段和类型，也不能取候选值')
        await expect(tag(page, 'filter-field-select').getByRole('combobox')).toBeDisabled()
        for (const type of await tag(page, 'filter-type-group').locator('input').all()) await expect(type).toBeDisabled()
        await tag(page, `filter-scope-chart-${charts.spare.id}`).click()
        await expect(tag(page, `filter-scope-chart-${charts.spare.id}`).locator('input')).not.toBeChecked()
      }
      await tag(page, 'filter-config-confirm').click()
      await expect(tag(page, 'filter-config-dialog')).toBeHidden()
    })
    await test.step('联动弹窗：不能开新的，已有的能排除图表', async () => {
      await tag(page, `card-cross-filter-${charts.city.id}`).click()
      await expect(notGranted(page)).toContainText('不能开启新的联动，也不能改联动字段')
      await expect(tag(page, 'cross-filter-switch').locator('input')).toBeDisabled()
      await tag(page, 'cross-filter-close').click()
      await expect(tag(page, 'cross-filter-dialog')).toBeHidden()
      await tag(page, `card-cross-filter-${charts.source.id}`).click()
      await expect(notGranted(page)).toBeVisible()
      await tag(page, `cross-filter-target-${charts.spare.id}`).click()
      await tag(page, 'cross-filter-close').click()
      await expect(tag(page, 'cross-filter-dialog')).toBeHidden()
    })
    const accepted = waitForResponse(page, 'PUT', path)
    await tag(page, 'save-dashboard').click()
    const saved = await browserJson<DashboardDto>(accepted, 200)
    const sorted = (ids: number[]) => [...ids].sort((a, b) => a - b)
    const excluded = sorted([charts.city.id, charts.spare.id])
    expect(sorted(saved.layout[0].crossFilter!.excludedChartIds)).toEqual(excluded)
    expect(saved.filters.map(({ excludedChartIds }) => sorted(excludedChartIds))).toEqual([excluded, [charts.spare.id]])
    expect(saved.layout.map(({ chartId }) => chartId)).toContain(charts.spare.id)
  })

  test('#493 US-95 仪表盘没有筛选器和联动时不提示公开，加上联动后提示', async ({ page }) => {
    const { owner, charts, dashboard } = f
    const res = await f.ownerApi.put(`${DASHBOARDS}/${dashboard.id}`, {
      name: dashboard.name, description: null, version: dashboard.version, filters: [],
      layout: dashboard.layout.map((item) => ({ ...item, crossFilter: null })),
    })
    expect(res.status(), await res.text()).toBe(200)
    await uiLogin(page, owner.username, owner.password)
    await page.goto(`/dashboards/${dashboard.id}?mode=edit`)
    await expect(tag(page, 'edit-badge')).toBeVisible()
    await expect(tag(page, 'publish-notice')).toHaveCount(0)
    await tag(page, `card-cross-filter-${charts.source.id}`).click()
    await tag(page, 'cross-filter-switch').click()
    await tag(page, 'cross-filter-close').click()
    await expect(tag(page, 'publish-notice')).toContainText(DASHBOARD_NOTICE)
  })
})
