// Sprint 3 主线 E2E（#149）：示例数据源（自动同步完）→ 选 sales_orders 建单表数据集 →
// 新建柱状图（各区域销售额：region + SUM(amount)）→ 预览 → 保存 → 从 /charts 列表重开编辑器
// 与 /charts/:id 查看页，断言具体区域名称与数字与 sample-data/expected/expected.json 完全一致。
// PG、MySQL 各跑一遍；等待图表渲染只用 data-render-state，严禁固定 sleep。
import { expect, test, type Page } from '@playwright/test'
import { Api, seedUser } from '../support/api'
import {
  createSyncedSampleDatasource,
  expectBarChartRenderedRegions,
  expectRegionAmountQueryResult,
  type ChartDto,
  type QueryResultDto,
} from '../support/chart'
import { EXPECTED, uniq, type SampleDb } from '../support/env'
import { SEARCH, uiLogin } from '../support/ui'
import { openToAll } from '../support/visibility'

const DBS: readonly { db: SampleDb; label: string }[] = [
  { db: 'pg', label: 'sample-pg' },
  { db: 'mysql', label: 'sample-mysql' },
]

const DS_NAME_INPUT = 'input[data-test="name-input"], [data-test="name-input"] input'
const CHART_NAME_INPUT = 'input[data-test="chart-name-input"], [data-test="chart-name-input"] input'

/** Picks an option from a filterable remote Element Plus el-select by exact name. */
async function pickRemoteSelect(page: Page, selectTestId: string, name: string): Promise<void> {
  const select = page.locator(`[data-test="${selectTestId}"]`)
  await expect(select).toBeVisible()
  await select.click()
  const input = select.locator('input')
  await input.fill(name)
  const option = page.locator('.el-select-dropdown__item').filter({ hasText: name }).first()
  await expect(option).toBeVisible()
  await option.click()
}

/** Adds a dataset field to a chart editor channel via its field-panel dropdown menu (US-48). */
async function addFieldToZone(page: Page, fieldName: string, zoneKey: 'dimensions' | 'measures'): Promise<void> {
  const fieldItem = page
    .locator('[data-test="field-item"]')
    .filter({ has: page.locator('[data-test="field-name"]', { hasText: new RegExp(`^${fieldName}$`) }) })
  await expect(fieldItem).toHaveCount(1)
  const fieldId = await fieldItem.getAttribute('data-field-id')
  expect(fieldId, `field ${fieldName} has data-field-id`).toBeTruthy()
  await fieldItem.locator('[data-test="field-menu"]').click()
  const menuItem = page.locator(`[data-test="add-to-${zoneKey}"][data-field-id="${fieldId}"]:visible`)
  await expect(menuItem).toBeVisible()
  await menuItem.click()
}

for (const { db, label } of DBS) {
  const schema = EXPECTED.schema[db]

  test.describe(`Sprint 3 主线 E2E：${label} (#149)`, () => {
    test(`#149 主线 ${label}：示例数据源 → sales_orders 数据集 → 柱状图预览保存 → 列表重开编辑器与查看页，区域与数字与 expected.json 一致`, async ({
      page,
      browser,
    }) => {
      const admin = await Api.admin()
      const editor = await seedUser(admin, 'EDITOR', `e2e-flow-${db}-`)
      const viewer = await seedUser(admin, 'VIEWER', `e2e-flow-${db}-`)
      const ds = await createSyncedSampleDatasource(admin, db, 'e2e-flow-')

      const datasetName = uniq(`销售订单-${db}-`)
      const chartName = uniq(`各区域销售额-${db}-`)

      await uiLogin(page, editor.username, editor.password)

      // 1. Create single-table dataset on `sales_orders` through UI (/datasets -> /datasets/new).
      await page.goto('/datasets')
      await page.locator('[data-test="dataset-create"]').click()
      await expect(page).toHaveURL(/\/datasets\/new$/)

      await pickRemoteSelect(page, 'datasource-select', ds.name)

      const tableKey = `table:${JSON.stringify([schema, 'sales_orders'])}`
      const salesNode = page.locator(`[data-test="node-table"][data-key='${tableKey}']`)
      await expect(salesNode).toBeVisible()
      await salesNode.click()

      await expect(page.locator('[data-test="picked-table"]')).toHaveText(`${schema}.sales_orders`)
      const dsNameInput = page.locator(DS_NAME_INPUT)
      await expect(dsNameInput).toHaveValue('sales_orders')
      await dsNameInput.fill(datasetName)

      const createDatasetRes = page.waitForResponse(
        (res) => res.request().method() === 'POST' && res.url().endsWith('/api/datasets') && res.status() === 201,
      )
      await page.locator('[data-test="save"]').click()
      const createdDataset = (await (await createDatasetRes).json()) as { id: number }

      await expect(page).toHaveURL(new RegExp(`/datasets/${createdDataset.id}$`))
      await expect(page.locator('[data-test="title"]')).toHaveText(datasetName)
      await expect(page.locator('[data-test="info-source"]')).toHaveText(`${schema}.sales_orders`)
      await expect(page.locator('[data-test="fields"] .el-table__body tbody tr')).toHaveCount(
        EXPECTED.tables.sales_orders.columns.length,
      )

      // 2. Create a BAR chart ("各区域销售额": X = region, measure = SUM(amount)) through UI.
      await page.goto('/charts')
      await page.locator('[data-test="chart-create"]').click()
      await expect(page).toHaveURL(/\/charts\/new$/)

      await pickRemoteSelect(page, 'dataset-select', datasetName)
      await expect(page).toHaveURL(new RegExp(`/charts/new\\?datasetId=${createdDataset.id}$`))
      await expect(page.locator('[data-test="editor-dataset"]')).toContainText(datasetName)

      await page.locator('[data-test="type-BAR"]').click()
      await page.locator(CHART_NAME_INPUT).fill(chartName)

      await addFieldToZone(page, 'region', 'dimensions')

      const initialPreviewRes = page.waitForResponse(
        (res) =>
          res.request().method() === 'POST' && res.url().endsWith('/api/charts/preview') && res.status() === 200,
      )
      await addFieldToZone(page, 'amount', 'measures')

      await expect(page.locator('[data-test="zone-dimensions"] [data-test="zone-item-name"]')).toHaveText(['region'])
      await expect(page.locator('[data-test="zone-measures"] [data-test="zone-item-name"]')).toHaveText(['amount'])

      const previewResult = (await (await initialPreviewRes).json()) as QueryResultDto
      expectRegionAmountQueryResult(previewResult, `${label} 编辑器新建预览`)
      await expectBarChartRenderedRegions(page, `${label} 编辑器新建预览`)

      // 3. Save the chart and verify URL switches to /charts/:id/edit.
      const saveChartRes = page.waitForResponse(
        (res) => res.request().method() === 'POST' && res.url().endsWith('/api/charts') && res.status() === 201,
      )
      await page.locator('[data-test="config-panel"] [data-test="save"]').click()
      const savedChart = (await (await saveChartRes).json()) as ChartDto
      await expect(page).toHaveURL(new RegExp(`/charts/${savedChart.id}/edit$`))
      await expect(page.locator('.chart-editor__title')).toHaveText(`编辑图表「${chartName}」`)

      // 4. Reopen the editor from /charts list and assert region names & amounts match expected.json.
      await page.locator('[data-test="back-to-list"]').click()
      await expect(page).toHaveURL(/\/charts$/)
      await page.locator(SEARCH).fill(chartName)
      const listRow = page.locator('[data-test="list-table"] .el-table__body tr', { hasText: chartName })
      await expect(listRow).toHaveCount(1)
      await expect(listRow.locator('[data-test="chart-type"]')).toHaveText('柱状图')
      await expect(listRow.locator('[data-test="dataset-name"]')).toHaveText(datasetName)

      const reopenPreviewRes = page.waitForResponse(
        (res) =>
          res.request().method() === 'POST' && res.url().endsWith('/api/charts/preview') && res.status() === 200,
      )
      await listRow.locator('[data-test="edit"]').click()
      await expect(page).toHaveURL(new RegExp(`/charts/${savedChart.id}/edit$`))
      await expect(page.locator(CHART_NAME_INPUT)).toHaveValue(chartName)

      const reopenResult = (await (await reopenPreviewRes).json()) as QueryResultDto
      expectRegionAmountQueryResult(reopenResult, `${label} 列表重开编辑器`)
      await expectBarChartRenderedRegions(page, `${label} 列表重开编辑器`)

      // 5. Open /charts/:id view page from /charts list and assert region names & amounts match expected.json.
      await page.locator('[data-test="back-to-list"]').click()
      await expect(page).toHaveURL(/\/charts$/)
      await page.locator(SEARCH).fill(chartName)
      await expect(listRow).toHaveCount(1)

      const viewDataRes = page.waitForResponse(
        (res) =>
          res.request().method() === 'GET' &&
          res.url().endsWith(`/api/charts/${savedChart.id}/data`) &&
          res.status() === 200,
      )
      await listRow.locator('[data-test="open-view"]').click()
      await expect(page).toHaveURL(new RegExp(`/charts/${savedChart.id}$`))
      await expect(page.locator('[data-test="title"]')).toHaveText(chartName)
      await expect(page.locator('[data-test="chart-type"]')).toHaveText('柱状图')
      await expect(page.locator('[data-test="meta-dataset"]')).toHaveText(datasetName)

      const viewResult = (await (await viewDataRes).json()) as QueryResultDto
      expectRegionAmountQueryResult(viewResult, `${label} 查看页 (EDITOR)`)
      await expectBarChartRenderedRegions(page, `${label} 查看页 (EDITOR)`)

      // 6. VIEWER opens /charts/:id and sees the exact same numbers without edit/delete actions.
      await openToAll(admin, 'charts', savedChart)
      const viewerCtx = await browser.newContext()
      try {
        const viewerPage = await viewerCtx.newPage()
        await uiLogin(viewerPage, viewer.username, viewer.password)
        const viewerDataRes = viewerPage.waitForResponse(
          (res) =>
            res.request().method() === 'GET' &&
            res.url().endsWith(`/api/charts/${savedChart.id}/data`) &&
            res.status() === 200,
        )
        await viewerPage.goto(`/charts/${savedChart.id}`)
        await expect(viewerPage.locator('[data-test="title"]')).toHaveText(chartName)
        await expect(viewerPage.locator('[data-test="edit"]')).toHaveCount(0)
        await expect(viewerPage.locator('[data-test="delete"]')).toHaveCount(0)

        const viewerResult = (await (await viewerDataRes).json()) as QueryResultDto
        expectRegionAmountQueryResult(viewerResult, `${label} 查看页 (VIEWER)`)
        await expectBarChartRenderedRegions(viewerPage, `${label} 查看页 (VIEWER)`)
      } finally {
        await viewerCtx.close()
      }

      await admin.dispose()
    })
  })
}
