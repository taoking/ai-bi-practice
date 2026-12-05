// PRD US-73 / §2.7 并发编辑冲突（#149）：两个浏览器上下文同时打开编辑同一张图表，
// 先保存的一方成功；后保存的一方触发 409 VERSION_CONFLICT，看到通用冲突对话框；
// 取消保留当前草稿且不覆盖服务端；重新加载后恢复到最新版本并可再次保存成功。
import { expect, test } from '@playwright/test'
import { Api, seedUser } from '../support/api'
import {
  createRegionAmountBarChartApi,
  createSyncedSampleDatasource,
  createTableDatasetApi,
  waitForChartReady,
  type ChartDto,
} from '../support/chart'
import { ADMIN, uniq } from '../support/env'
import { uiLogin } from '../support/ui'

const CHART_NAME_INPUT = 'input[data-test="chart-name-input"], [data-test="chart-name-input"] input'

test.describe('US-73 并发编辑冲突 (#149)', () => {
  test('#149 US-73 两个浏览器上下文同时编辑同一张图表：后保存触发 409 冲突对话框，取消保草稿，重载恢复并可再次保存', async ({
    browser,
  }) => {
    const admin = await Api.admin()
    const editorUser = await seedUser(admin, 'EDITOR', 'e2e-cc-')
    const editorApi = await Api.login(editorUser.username, editorUser.password)

    const ds = await createSyncedSampleDatasource(admin, 'pg', 'e2e-cc-')
    const dataset = await createTableDatasetApi(editorApi, ds.id, ds.schema, 'sales_orders', uniq('e2e-cc-dset-'))
    const initialName = uniq('e2e-cc-chart-')
    const chart = await createRegionAmountBarChartApi(editorApi, dataset, initialName)
    const nameA = `${initialName}-A`
    const nameB = `${initialName}-B`
    const nameB2 = `${initialName}-B2`

    const ctxA = await browser.newContext()
    const ctxB = await browser.newContext()
    try {
      const pageA = await ctxA.newPage()
      const pageB = await ctxB.newPage()

      await uiLogin(pageA, editorUser.username, editorUser.password)
      await uiLogin(pageB, ADMIN.username, ADMIN.password)

      await pageA.goto(`/charts/${chart.id}/edit`)
      await pageB.goto(`/charts/${chart.id}/edit`)

      const inputA = pageA.locator(CHART_NAME_INPUT)
      const inputB = pageB.locator(CHART_NAME_INPUT)
      await expect(inputA).toHaveValue(initialName)
      await expect(inputB).toHaveValue(initialName)
      await waitForChartReady(pageA)
      await waitForChartReady(pageB)

      // Context A saves first → 200, version bumps by 1.
      await inputA.fill(nameA)
      const saveARes = pageA.waitForResponse(
        (res) =>
          res.request().method() === 'PUT' && res.url().endsWith(`/api/charts/${chart.id}`) && res.status() === 200,
      )
      await pageA.locator('[data-test="config-panel"] [data-test="save"]').click()
      const savedA = (await (await saveARes).json()) as ChartDto
      expect(savedA.name).toBe(nameA)
      expect(savedA.version).toBe(chart.version + 1)
      await expect(pageA.locator('.chart-editor__title')).toHaveText(`编辑图表「${nameA}」`)

      // Context B saves with the stale version → 409 VERSION_CONFLICT and opens ConflictDialog.
      await inputB.fill(nameB)
      const conflictRes1 = pageB.waitForResponse(
        (res) =>
          res.request().method() === 'PUT' && res.url().endsWith(`/api/charts/${chart.id}`) && res.status() === 409,
      )
      await pageB.locator('[data-test="config-panel"] [data-test="save"]').click()
      const conflictBody1 = (await (await conflictRes1).json()) as { code: string }
      expect(conflictBody1.code).toBe('VERSION_CONFLICT')

      const dialog = pageB.locator('[data-test="conflict-dialog"]')
      await expect(dialog).toBeVisible()
      await expect(dialog).toContainText('该内容已被其他人修改')

      // "取消（留在当前页）" closes the dialog, keeps B's draft, and does not overwrite server data.
      await pageB.locator('[data-test="conflict-cancel"]').click()
      await expect(dialog).toBeHidden()
      await expect(inputB).toHaveValue(nameB)
      const serverAfterCancel = (await (await admin.get(`/api/charts/${chart.id}`)).json()) as ChartDto
      expect(serverAfterCancel.name).toBe(nameA)
      expect(serverAfterCancel.version).toBe(savedA.version)

      // Trying to save again still hits 409; clicking "重新加载（放弃我的修改）" reloads A's latest state.
      const conflictRes2 = pageB.waitForResponse(
        (res) =>
          res.request().method() === 'PUT' && res.url().endsWith(`/api/charts/${chart.id}`) && res.status() === 409,
      )
      await pageB.locator('[data-test="config-panel"] [data-test="save"]').click()
      expect(((await (await conflictRes2).json()) as { code: string }).code).toBe('VERSION_CONFLICT')
      await expect(dialog).toBeVisible()

      const reloadGetRes = pageB.waitForResponse(
        (res) =>
          res.request().method() === 'GET' && res.url().endsWith(`/api/charts/${chart.id}`) && res.status() === 200,
      )
      await pageB.locator('[data-test="conflict-reload"]').click()
      await reloadGetRes
      await expect(dialog).toBeHidden()
      await expect(inputB).toHaveValue(nameA)
      await expect(pageB.locator('.chart-editor__title')).toHaveText(`编辑图表「${nameA}」`)
      await waitForChartReady(pageB)

      // After reload, Context B holds the latest version and can save a new edit cleanly.
      await inputB.fill(nameB2)
      const saveBRes = pageB.waitForResponse(
        (res) =>
          res.request().method() === 'PUT' && res.url().endsWith(`/api/charts/${chart.id}`) && res.status() === 200,
      )
      await pageB.locator('[data-test="config-panel"] [data-test="save"]').click()
      const savedB = (await (await saveBRes).json()) as ChartDto
      expect(savedB.name).toBe(nameB2)
      expect(savedB.version).toBe(savedA.version + 1)
      await expect(pageB.locator('.chart-editor__title')).toHaveText(`编辑图表「${nameB2}」`)
    } finally {
      await ctxA.close()
      await ctxB.close()
      await editorApi.dispose()
      await admin.dispose()
    }
  })
})
