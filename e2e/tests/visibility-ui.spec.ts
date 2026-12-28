// 可见范围弹窗和无权提示（#643，V-07，PRD US-98，按人可见范围设计 §8）：图表和报表在真实页面上设置、撤回，保存后接着
// 改内容不冲突；没有数据源授权的所有者只能收紧。每个接口的权限矩阵在后端 ResourceVisibilityCoverageIT。
import { expect, test, type Page } from '@playwright/test'
import { Api, seedUser } from '../support/api'
import { createSyncedSampleDatasource, createTableDatasetApi, waitForChartReady } from '../support/chart'
import { amountSpec } from '../support/crossFilter'
import { setAccess } from '../support/grants'
import { createChartApi } from '../support/pivot'
import { SEARCH, uiLogin } from '../support/ui'
import { draftVisibility, setVisibilityInUi } from '../support/visibility'

const tag = (page: Page, name: string) => page.locator(`[data-test="${name}"]`)

/** Whatever a new chart starts with. */
async function share(ownerApi: Api, chartId: number, visibility: 'ALL_USERS' | 'SPECIFIC_USERS', userIds: number[]): Promise<void> {
  const path = `/api/charts/${chartId}/visibility`
  const { version } = (await (await ownerApi.get(path)).json()) as { version: number }
  const saved = await ownerApi.put(path, { visibility, userIds, version })
  expect(saved.status(), await saved.text()).toBe(200)
}

test('#643 US-98 图表：所有者按人开放，名单上的人能看，名单外的人原位提示；查看中移出名单后整页切换；保存范围后接着保存内容不冲突', async ({
  page, browser,
}) => {
  const admin = await Api.admin()
  const ds = await createSyncedSampleDatasource(admin, 'pg', 'e2e-vis-')
  const owner = await seedUser(admin, 'EDITOR', 'e2e-vis-')
  const listed = await seedUser(admin, 'VIEWER', 'e2e-vis-')
  const other = await seedUser(admin, 'VIEWER', 'e2e-vis-')
  const ownerApi = await Api.login(owner.username, owner.password)
  const viewers = [await browser.newPage(), await browser.newPage()]
  try {
    const dataset = await createTableDatasetApi(ownerApi, ds.id, ds.schema, 'sales_orders')
    const chart = await createChartApi(ownerApi, 'e2e-vis-', amountSpec(dataset, 'TABLE', ['region']))
    await share(ownerApi, chart.id, 'ALL_USERS', [])
    const [reader, stranger] = viewers
    await uiLogin(reader, listed.username, listed.password)
    await uiLogin(stranger, other.username, other.password)

    // 1. From the list: 0 people first, then one.
    await uiLogin(page, owner.username, owner.password)
    await page.goto('/charts')
    await page.locator(SEARCH).fill(chart.name)
    const row = page.locator('[data-test="list-table"] .el-table__body tr')
    await expect(row).toHaveCount(1)
    await expect(row.locator('[data-test="visibility"]')).toHaveText('所有人')
    await setVisibilityInUi(page, row, { mode: 'SPECIFIC_USERS' })
    await expect(row.locator('[data-test="visibility"]')).toHaveText('仅自己')
    await reader.goto(`/charts/${chart.id}`)
    await expect(tag(reader, 'not-visible')).toContainText('无权查看此图表')
    await expect(tag(reader, 'title')).toHaveCount(0)
    await expect(reader.locator('.el-message')).toHaveCount(0)
    await tag(reader, 'not-visible-back').click()
    await expect(reader).toHaveURL(/\/charts$/)
    await setVisibilityInUi(page, row, { add: [listed.username] })
    await expect(row.locator('[data-test="visibility"]')).toHaveText('指定 1 人')

    // 2. The listed viewer sees it, without the number; the other one does not.
    await reader.locator(SEARCH).fill(chart.name)
    const readerRow = reader.locator('[data-test="list-table"] .el-table__body tr')
    await expect(readerRow).toHaveCount(1)
    await expect(readerRow.locator('[data-test="visibility"]')).toHaveText('指定可见')
    await expect(readerRow.locator('[data-test="set-visibility"]')).toHaveCount(0)
    await readerRow.locator('[data-test="open-view"]').click()
    await waitForChartReady(reader)
    await stranger.goto(`/charts/${chart.id}`)
    await expect(tag(stranger, 'not-visible')).toContainText('无权查看此图表')

    // 3. In the editor: the change raises the version, saving the content afterwards works. The search leaves out the owner.
    await page.goto(`/charts/${chart.id}/edit`)
    const name = page.locator('input[data-test="chart-name-input"], [data-test="chart-name-input"] input')
    await name.fill(`${chart.name}-改`)
    const dialog = await draftVisibility(page, page, { remove: [listed.id] })
    await dialog.locator('input[data-test="user-search"], [data-test="user-search"] input').fill(owner.username)
    await expect(dialog.locator('[data-test="users-empty"]')).toBeVisible()
    await dialog.locator('[data-test="visibility-save"]').click()
    await expect(dialog).toHaveCount(0)
    await expect(tag(page, 'visibility')).toHaveText('仅自己')
    await expect(name).toHaveValue(`${chart.name}-改`)
    const saved = page.waitForResponse((r) => r.request().method() === 'PUT' && r.url().endsWith(`/api/charts/${chart.id}`))
    await tag(page, 'save').click()
    expect((await saved).status()).toBe(200)

    // 4. The viewer still has the page open: the next request changes the whole page.
    await tag(reader, 'export').click()
    await expect(tag(reader, 'not-visible')).toContainText('无权查看此图表')
    await expect(tag(reader, 'title')).toHaveCount(0)
    await expect(reader.locator('[data-testid="chart-container"]')).toHaveCount(0)
  } finally {
    await Promise.all(viewers.map((p) => p.close()))
    await Promise.all([ownerApi, admin].map((a) => a.dispose()))
  }
})

test('#643 US-98 没有数据源授权的所有者：扩大范围在弹窗里说明并保留草稿，仍可收紧；名单里有人被删除后重开弹窗，移除别人不会被拒', async ({
  page,
}) => {
  const admin = await Api.admin()
  const ds = await createSyncedSampleDatasource(admin, 'pg', 'e2e-vis2-')
  const owner = await seedUser(admin, 'EDITOR', 'e2e-vis2-')
  const people = [await seedUser(admin, 'VIEWER', 'e2e-vis2-'), await seedUser(admin, 'VIEWER', 'e2e-vis2-')]
  const deleted = await seedUser(admin, 'VIEWER', 'e2e-vis2-')
  const ownerApi = await Api.login(owner.username, owner.password)
  try {
    const dataset = await createTableDatasetApi(ownerApi, ds.id, ds.schema, 'sales_orders')
    const chart = await createChartApi(ownerApi, 'e2e-vis2-', amountSpec(dataset, 'TABLE', ['region']))
    await share(ownerApi, chart.id, 'SPECIFIC_USERS', [people[0].id, deleted.id])
    await setAccess(admin, ds.id, 'GRANTED', [])

    await uiLogin(page, owner.username, owner.password)
    await page.goto(`/charts/${chart.id}`)
    await expect(tag(page, 'visibility')).toHaveText('指定 2 人')
    const dialog = await draftVisibility(page, page, { add: [people[1].username] })
    await dialog.locator('[data-test="visibility-save"]').click()
    await expect(dialog.locator('[data-test="visibility-not-granted"]')).toContainText('不能扩大可见范围；缩小可见范围仍可保存')
    await expect(dialog.locator('[data-test="member-count"]')).toContainText('3 人')
    await dialog.locator('[data-test="visibility-cancel"]').click()

    // The page still knows the old list. A dialog that used it would send somebody who is new to the backend.
    expect((await admin.delete(`/api/users/${deleted.id}`)).status()).toBe(204)
    await setVisibilityInUi(page, page, { remove: [people[0].id] })
    await expect(tag(page, 'visibility')).toHaveText('仅自己')
  } finally {
    await Promise.all([ownerApi, admin].map((a) => a.dispose()))
  }
})
