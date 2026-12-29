// 仪表盘的可见范围和无权图表（#644，V-08，PRD US-98，按人可见范围设计 §6.1、§8.2、§8.3）：查看中图表被收回只换那张卡片，仪表盘被
// 收回则整页提示；所有者带着无权图表编辑；管理员在数据源面板上看到各项内容的范围。接口的权限矩阵在后端 ResourceVisibilityCoverageIT。
import { expect, test, type Page } from '@playwright/test'
import { Api, seedUser, type User } from '../support/api'
import { addFieldToZone, createSyncedSampleDatasource, createTableDatasetApi, pickRemoteSelect, waitForChartReady, type ChartDto, type DatasetDto } from '../support/chart'
import { amountSpec, dimension, LinkedDashboard } from '../support/crossFilter'
import {
  browserJson, createDashboardApi, dashboardCard, DASHBOARDS, getDashboard, gridItem, readGridItem, regionFilter,
  waitForResponse, type DashboardDto,
} from '../support/dashboard'
import { ADMIN } from '../support/env'
import { setAccess } from '../support/grants'
import { createChartApi } from '../support/pivot'
import { uiLogin } from '../support/ui'
import { draftVisibility, setVisibilityInUi, share } from '../support/visibility'

const tag = (page: Page, name: string) => page.locator(`[data-test="${name}"]`)
const restricted = (page: Page, chartId: number) => tag(page, `restricted-chart-${chartId}`)
const toasts = (page: Page) => page.locator('.el-message')
type Person = User & { password: string }

interface Fixture {
  admin: Api
  ds: { id: number }
  dataset: DatasetDto
  /** Owns the dashboard and `open`. */
  owner: Person
  ownerApi: Api
  /** Owns `secret`, which is on the dashboard and filters `open`. */
  makerApi: Api
  viewer: Person
  open: ChartDto
  secret: ChartDto
  dashboard: DashboardDto
}

/** Everything for all users. Filter `for-secret` leaves out `open`, filter `for-open` leaves out `secret`. */
async function withFixture(run: (f: Fixture) => Promise<void>): Promise<void> {
  const admin = await Api.admin()
  const apis = [admin]
  try {
    const ds = await createSyncedSampleDatasource(admin, 'pg', 'e2e-visd-')
    const [owner, maker] = [await seedUser(admin, 'EDITOR', 'e2e-visd-'), await seedUser(admin, 'EDITOR', 'e2e-visd-')]
    const viewer = await seedUser(admin, 'VIEWER', 'e2e-visd-')
    const ownerApi = await Api.login(owner.username, owner.password)
    apis.push(ownerApi)
    const makerApi = await Api.login(maker.username, maker.password)
    apis.push(makerApi)
    const dataset = await createTableDatasetApi(ownerApi, ds.id, ds.schema, 'sales_orders')
    const open = await createChartApi(ownerApi, 'e2e-visd-open-', amountSpec(dataset, 'TABLE', ['region']))
    const secret = await createChartApi(makerApi, 'e2e-visd-secret-', amountSpec(dataset, 'TABLE', ['region']))
    await share(ownerApi, 'charts', open.id, 'ALL_USERS', [])
    await share(makerApi, 'charts', secret.id, 'ALL_USERS', [])
    const { id } = await createDashboardApi(ownerApi, [
      { chartId: open.id, x: 0, y: 0, w: 6, h: 5 },
      { chartId: secret.id, x: 6, y: 0, w: 6, h: 5, crossFilter: { fields: [dimension(dataset, 'region')], excludedChartIds: [] } },
    ], [
      { ...regionFilter(dataset, 'for-secret'), name: '只管机密图', excludedChartIds: [open.id] },
      { ...regionFilter(dataset, 'for-open'), excludedChartIds: [secret.id] },
    ])
    await share(ownerApi, 'dashboards', id, 'ALL_USERS', [])
    const dashboard = await getDashboard(ownerApi, id)
    await run({ admin, ds, dataset, owner, ownerApi, makerApi, viewer, open, secret, dashboard })
  } finally {
    await Promise.all(apis.map((api) => api.dispose()))
  }
}

test('#644 US-98 查看仪表盘时图表被收回：只有那张卡片原位换成锁和所有者，不弹提示、不影响其他卡片，只作用于它的筛选器消失；重新打开不再取数；仪表盘被收回后整页提示', async ({
  page,
}) => {
  await withFixture(async ({ ownerApi, makerApi, viewer, open, secret, dashboard }) => {
    await uiLogin(page, viewer.username, viewer.password)
    const shown = new LinkedDashboard(page, dashboard.id)
    await shown.open([open.id, secret.id])
    await expect(tag(page, 'filter-item-for-secret')).toBeVisible()
    // A selection on the chart that is about to go.
    await shown.expectRefetch(() => shown.cell(secret.id, '华东').click(), [open.id],
      [{ sourceChartId: secret.id, selections: [{ fieldId: dashboard.layout[1].crossFilter!.fields[0].fieldId, value: '华东' }] }], '联动')

    await share(makerApi, 'charts', secret.id, 'SPECIFIC_USERS', [])
    await tag(page, `card-refresh-${secret.id}`).click()
    await expect(restricted(page, secret.id)).toContainText('无权查看此图表')
    await expect(restricted(page, secret.id)).toContainText(`如需查看，请联系图表所有者：${secret.ownerName}`)
    await expect(restricted(page, secret.id).locator('svg')).toBeVisible()
    await expect(toasts(page)).toHaveCount(0)
    await expect(page.getByText(secret.name)).toHaveCount(0)
    await expect(shown.tags()).toHaveCount(0)
    await expect(tag(page, 'filter-item-for-open')).toBeVisible()
    await expect(tag(page, 'filter-item-for-secret')).toHaveCount(0)
    await waitForChartReady(dashboardCard(page, open.id))
    for (const action of ['export', 'view-sql', 'open', 'refresh']) {
      await expect(tag(page, `card-${action}-${secret.id}`), action).toHaveCount(0)
    }

    await test.step('重新打开：位置不变，不请求那张图表', async () => {
      const asked: string[] = []
      page.on('request', (r) => { if (new RegExp(`/charts/${secret.id}(/|$)`).test(new URL(r.url()).pathname)) asked.push(r.url()) })
      await page.reload()
      await waitForChartReady(dashboardCard(page, open.id))
      await expect(restricted(page, secret.id)).toBeVisible()
      expect(await readGridItem(page, secret.id)).toEqual({ chartId: secret.id, x: 6, y: 0, w: 6, h: 5 })
      expect(asked).toEqual([])
    })

    await test.step('仪表盘被收回：卡片取数同样是 403，但整页换成无权提示', async () => {
      await share(ownerApi, 'dashboards', dashboard.id, 'SPECIFIC_USERS', [])
      await tag(page, `card-refresh-${open.id}`).click()
      await expect(tag(page, 'not-visible')).toContainText('无权查看此仪表盘')
      await expect(page.getByText(dashboard.name)).toHaveCount(0)
      await expect(gridItem(page, open.id)).toHaveCount(0)
      await expect(toasts(page)).toHaveCount(0)
      await tag(page, 'not-visible-back').click()
      await expect(page).toHaveURL(/\/dashboards$/)
      await page.goto(`/dashboards/${dashboard.id}`)
      await expect(tag(page, 'not-visible')).toContainText('无权查看此仪表盘')
    })
  })
})

test('#644 US-98 所有者带着无权图表编辑：弹窗提示风险和受限图表但不说名称，改到一半设范围不丢修改、不冲突；改筛选器范围后仍排除它（有无数据源授权都一样），保存清除它的联动', async ({
  page,
}) => {
  test.setTimeout(120_000)
  await withFixture(async ({ admin, ds, owner, ownerApi, makerApi, viewer, open, secret, dashboard }) => {
    await share(ownerApi, 'charts', open.id, 'SPECIFIC_USERS', [viewer.id])
    await share(makerApi, 'charts', secret.id, 'SPECIFIC_USERS', [])
    const path = `${DASHBOARDS}/${dashboard.id}`
    await uiLogin(page, owner.username, owner.password)
    await page.goto(`/dashboards/${dashboard.id}`)
    await waitForChartReady(dashboardCard(page, open.id))
    await expect(tag(page, 'visibility')).toHaveText('所有人')
    await expect(tag(page, 'hidden-charts-notice')).toHaveCount(0)
    await tag(page, 'enter-edit').click()
    await expect(tag(page, 'hidden-charts-notice')).toContainText('保存仪表盘将一并清除不可见图表的联动配置（如有）')
    await expect(restricted(page, secret.id)).toContainText('可调整位置或移除')
    await expect(tag(page, `card-cross-filter-${secret.id}`)).toHaveCount(0)

    const name = page.locator('input[data-test="edit-name-input"], [data-test="edit-name-input"] input')
    await name.fill(`${dashboard.name}-改`)
    await test.step('可见范围：风险和受限的图表', async () => {
      const dialog = await draftVisibility(page, page, { mode: 'SPECIFIC_USERS', add: [viewer.username] })
      await expect(dialog.locator('[data-test="visibility-conditions-notice"]')).toContainText('可见范围内的用户都能看到筛选器字段的全部取值')
      await expect(dialog.locator('[data-test="visibility-hidden-conditions-notice"]')).toContainText('可能还有你看不到的联动')
      await expect(dialog.locator('[data-test="visibility-limited-chart"]')).toHaveText([open.name])
      await expect(dialog.locator('[data-test="visibility-hidden-charts"]')).toHaveText('另有 1 张你无权查看的图表')
      await expect(dialog).not.toContainText(secret.name)
      await dialog.locator('[data-test="visibility-save"]').click()
      await expect(dialog).toHaveCount(0)
      await expect(tag(page, 'visibility')).toHaveText('指定 1 人')
      await expect(name).toHaveValue(`${dashboard.name}-改`)
    })

    /** Whether the second filter, which leaves out `secret`, acts on `open`. */
    const changeScope = async (included: boolean) => {
      await tag(page, 'config-filters').click()
      await tag(page, 'filter-list-item-for-open').click()
      const box = tag(page, `filter-scope-chart-${open.id}`)
      await box.click()
      await expect(box.locator('input')).toBeChecked({ checked: included })
      await expect(tag(page, 'filter-scope-hidden')).toBeVisible()
      await tag(page, 'filter-config-confirm').click()
      await expect(tag(page, 'filter-config-dialog')).toBeHidden()
    }
    const save = async (): Promise<DashboardDto> => {
      const saved = waitForResponse(page, 'PUT', path)
      await tag(page, 'save-dashboard').click()
      await browserJson(saved, 200)
      await expect(tag(page, 'enter-edit')).toBeVisible()
      return getDashboard(admin, dashboard.id)
    }
    const excluded = (d: DashboardDto) => [...d.filters.find((x) => x.id === 'for-open')!.excludedChartIds].sort((a, b) => a - b)

    await test.step('有授权：保存不冲突，仍排除无权图表，它的联动被清除', async () => {
      await changeScope(false)
      const saved = await save()
      expect(saved.name).toBe(`${dashboard.name}-改`)
      expect(excluded(saved)).toEqual([open.id, secret.id].sort((a, b) => a - b))
      expect(saved.layout.map((i) => [i.chartId, i.crossFilter ?? null])).toEqual([[open.id, null], [secret.id, null]])
      // The owner cannot use a filter in view mode that acts on nothing the owner sees.
      await expect(tag(page, 'filter-bar')).toHaveCount(0)
    })
    await test.step('没有授权：改作用范围和移除无权图表都能保存，不因为它被拒', async () => {
      await setAccess(admin, ds.id, 'GRANTED', [])
      await share(ownerApi, 'dashboards', dashboard.id, 'SPECIFIC_USERS', [])
      await page.reload()
      // #664: the filters are a reason, and the chart that cannot be seen may be another.
      const dialog = await draftVisibility(page, page, { mode: 'ALL_USERS' })
      await dialog.locator('[data-test="visibility-save"]').click()
      await expect(dialog.locator('[data-test="visibility-not-granted"]')).toContainText('原因可能来自仪表盘里你无权查看的图表')
      await expect(dialog).not.toContainText(secret.name)
      await dialog.locator('[data-test="visibility-cancel"]').click()
      await tag(page, 'enter-edit').click()
      // Changed twice, `open` is out again, which needs no grant. `secret` must be out as well.
      await changeScope(true)
      await changeScope(false)
      expect(excluded(await save())).toEqual([open.id, secret.id].sort((a, b) => a - b))
      await tag(page, 'enter-edit').click()
      await tag(page, `card-remove-${secret.id}`).click()
      await expect(tag(page, 'hidden-charts-notice')).toHaveCount(0)
      const saved = await save()
      expect(saved.layout.map((i) => i.chartId)).toEqual([open.id])
      expect(excluded(saved)).toEqual([open.id])
    })
  })
})

test('#644 US-98 编辑仪表盘时加的图表在保存前被收回：指出是哪张、不说名称，移除后能保存；列表和数据源面板显示各自的范围，全员公开的标出来', async ({
  page, browser,
}) => {
  await withFixture(async ({ ds, dataset, owner, ownerApi, makerApi, open, secret, dashboard }) => {
    const late = await createChartApi(makerApi, 'e2e-visd-late-', amountSpec(dataset, 'KPI', []))
    await share(makerApi, 'charts', late.id, 'ALL_USERS', [])
    await uiLogin(page, owner.username, owner.password)
    await page.goto(`/dashboards/${dashboard.id}?mode=edit`)
    await tag(page, 'add-chart').click()
    await page.locator('input[data-test="add-chart-search"], [data-test="add-chart-search"] input').fill(late.name)
    await tag(page, `add-chart-btn-${late.id}`).click()
    await tag(page, 'add-chart-close').click()
    await waitForChartReady(dashboardCard(page, late.id))
    await share(makerApi, 'charts', late.id, 'SPECIFIC_USERS', [])
    const refused = waitForResponse(page, 'PUT', `${DASHBOARDS}/${dashboard.id}`)
    await tag(page, 'save-dashboard').click()
    await browserJson(refused, 400)
    await expect(tag(page, 'refused-item')).toHaveText(['第 3 张图表「无权查看的图表」：你无权查看这张图表，不能添加到仪表盘'])
    await expect(restricted(page, late.id)).toContainText('请移除后再保存仪表盘')
    await expect(tag(page, `card-title-${late.id}`)).toHaveText('无权查看的图表')
    // Not offered any more either.
    await tag(page, 'add-chart').click()
    await page.locator('input[data-test="add-chart-search"], [data-test="add-chart-search"] input').fill(late.name)
    await expect(tag(page, 'add-chart-dialog')).toContainText('没有可添加的图表')
    await tag(page, 'add-chart-close').click()
    await tag(page, `card-remove-${late.id}`).click()
    const accepted = waitForResponse(page, 'PUT', `${DASHBOARDS}/${dashboard.id}`)
    await tag(page, 'save-dashboard').click()
    await browserJson(accepted, 200)

    await test.step('列表', async () => {
      await page.goto('/dashboards')
      await page.locator('input[data-test="list-search"], [data-test="list-search"] input').fill(dashboard.name)
      const row = page.locator('[data-test="list-table"] .el-table__body tr')
      await expect(row).toHaveCount(1)
      await expect(row.locator('[data-test="visibility"]')).toHaveText('所有人')
      await setVisibilityInUi(page, row, { mode: 'SPECIFIC_USERS' })
      await expect(row.locator('[data-test="visibility"]')).toHaveText('仅自己')
    })

    await share(ownerApi, 'charts', open.id, 'SPECIFIC_USERS', [owner.id])
    const adminPage = await browser.newPage()
    try {
      await uiLogin(adminPage, ADMIN.username, ADMIN.password)
      await adminPage.goto(`/datasources/${ds.id}`)
      await adminPage.getByRole('tab', { name: '使用授权' }).click()
      await expect(tag(adminPage, `chart-visibility-${open.id}`)).toHaveText('指定 1 人')
      await expect(tag(adminPage, `chart-visibility-${late.id}`)).toHaveText('仅自己')
      await expect(tag(adminPage, `chart-visibility-${secret.id}`)).toHaveText('所有人')
      await expect(tag(adminPage, `chart-visibility-${secret.id}`)).toHaveClass(/el-tag--danger/)
      await expect(tag(adminPage, `chart-visibility-${open.id}`)).not.toHaveClass(/el-tag--danger/)
      await expect(tag(adminPage, `dashboard-visibility-${dashboard.id}`)).toHaveText('仅自己')
    } finally {
      await adminPage.close()
    }
  })
})

test('#664 US-98 无权图表开着联动、仪表盘没有筛选器：弹窗仍提示可能有看不到的联动，被拒时说明原因可能来自它，不说名称；往公开的仪表盘加受限图表（选已有的、新建返回）都提示去哪里改，照常保存', async ({
  page,
}) => {
  test.setTimeout(120_000)
  await withFixture(async ({ admin, ds, dataset, owner, ownerApi, makerApi, open, secret }) => {
    const input = (name: string) => page.locator(`input[data-test="${name}"], [data-test="${name}"] input`)
    const { id } = await createDashboardApi(ownerApi, [
      { chartId: open.id, x: 0, y: 0, w: 6, h: 5 },
      { chartId: secret.id, x: 6, y: 0, w: 6, h: 5, crossFilter: { fields: [dimension(dataset, 'region')], excludedChartIds: [] } },
    ], [])
    await share(makerApi, 'charts', secret.id, 'SPECIFIC_USERS', [])
    await uiLogin(page, owner.username, owner.password)

    await test.step('可见范围：没有筛选器也提示；被拒时说明', async () => {
      await setAccess(admin, ds.id, 'GRANTED', [])
      await page.goto(`/dashboards/${id}`)
      await expect(restricted(page, secret.id)).toBeVisible()
      const dialog = await draftVisibility(page, page, { mode: 'ALL_USERS' })
      await expect(dialog.locator('[data-test="visibility-hidden-conditions-notice"]')).toContainText('可能还有你看不到的联动')
      await expect(dialog.locator('[data-test="visibility-conditions-notice"]')).toHaveCount(0)
      await dialog.locator('[data-test="visibility-save"]').click()
      await expect(dialog.locator('[data-test="visibility-not-granted"]')).toContainText('原因可能来自仪表盘里你无权查看的图表')
      await expect(dialog).not.toContainText(secret.name)
      await dialog.locator('[data-test="visibility-cancel"]').click()
      await setAccess(admin, ds.id, 'GRANTED', [owner.id])
    })

    const limited = await createChartApi(ownerApi, 'e2e-visd-limited-', amountSpec(dataset, 'KPI', []))
    await share(ownerApi, 'charts', limited.id, 'SPECIFIC_USERS', [])
    const notice = tag(page, 'limited-charts-notice')
    await test.step('还没公开：不提示；公开后提示', async () => {
      await tag(page, 'enter-edit').click()
      await tag(page, 'add-chart').click()
      await input('add-chart-search').fill(limited.name)
      await tag(page, `add-chart-btn-${limited.id}`).click()
      await tag(page, 'add-chart-close').click()
      await waitForChartReady(dashboardCard(page, limited.id))
      await expect(notice).toHaveCount(0)
      await setVisibilityInUi(page, page, { mode: 'ALL_USERS' })
      await expect(notice).toContainText('还没有对同一批人开放，不在图表可见范围里的人打开仪表盘会看到“无权查看”')
      await expect(tag(page, `limited-chart-${limited.id}`)).toHaveText(`「${limited.name}」到图表页点“可见范围”修改`)
      const saved = waitForResponse(page, 'PUT', `${DASHBOARDS}/${id}`)
      await tag(page, 'save-dashboard').click()
      await browserJson(saved, 200)
      await expect(tag(page, 'enter-edit')).toBeVisible()
      await expect(notice).toHaveCount(0)
    })
    await test.step('新建图表返回：自动保存后提示', async () => {
      await tag(page, 'enter-edit').click()
      await tag(page, 'new-chart').click()
      await pickRemoteSelect(page, 'dataset-select', dataset.name)
      await expect(tag(page, 'editor-dataset')).toContainText(dataset.name)
      await tag(page, 'type-KPI').click()
      await input('chart-name-input').fill(`${limited.name}-新`)
      await addFieldToZone(page, 'amount', 'measures')
      const created = waitForResponse(page, 'POST', '/api/charts')
      await page.locator('[data-test="config-panel"] [data-test="save"]').click()
      const chart = await browserJson<ChartDto>(created, 201)
      await expect(tag(page, `limited-chart-${chart.id}`)).toHaveText(`「${chart.name}」到图表页点“可见范围”修改`)
      expect((await getDashboard(ownerApi, id)).layout.map((i) => i.chartId)).toContain(chart.id)
    })
  })
})
