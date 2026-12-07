// Sprint 4 Batch 1 E2E (#190): 饼/环图与负值拦截（CH-08 / US-46 / US-50）、
// 图表编辑页字符串 IN 筛选候选值远程下拉搜索（US-35 / US-52）、
// 删除引用保护与引用详情弹窗跳转（UX-09 / US-72）。
// 等待图表渲染只用 data-render-state，严禁固定 sleep。
import { expect, test } from '@playwright/test'
import { Api, seedUser } from '../support/api'
import {
  addFieldToZone,
  createRegionAmountBarChartApi,
  createSqlDatasetApi,
  createSyncedSampleDatasource,
  createTableDatasetApi,
  expectedRegionAmounts,
  expectPieChartRenderedRegions,
  expectRegionAmountQueryResult,
  waitForChartError,
  waitForChartReady,
  type ChartDto,
  type FieldValuesDto,
  type QueryResultDto,
  type ResourceRefDto,
} from '../support/chart'
import { ADMIN, EXPECTED, uniq } from '../support/env'
import { SEARCH, uiLogin } from '../support/ui'

const CHART_NAME_INPUT = 'input[data-test="chart-name-input"], [data-test="chart-name-input"] input'

interface ResourceInUseErrorBody {
  code: string
  requestId: string
  details: {
    references: ResourceRefDto[]
    total: number
  }
}

test.describe('CH-08 / US-46 / US-50 / US-35 / US-52 饼/环图与筛选候选值下拉 (#190)', () => {
  test('#190 US-46 / US-50 / US-35 / US-52 饼图预览对齐 expected.json → 切环图与百分比标签保存 → 字符串 IN 远程下拉搜索选「华东」对齐期望值', async ({
    page,
  }) => {
    const admin = await Api.admin()
    const editor = await seedUser(admin, 'EDITOR', 'e2e-pie-')
    const editorApi = await Api.login(editor.username, editor.password)
    const ds = await createSyncedSampleDatasource(admin, 'pg', 'e2e-pie-')
    const dataset = await createTableDatasetApi(editorApi, ds.id, ds.schema, 'sales_orders', uniq('饼图订单-'))
    const regionField = dataset.fields.find((f) => f.columnName === 'region')
    expect(regionField, 'sales_orders has region field').toBeTruthy()

    const chartName = uniq('各区域销售额饼图-')

    await uiLogin(page, editor.username, editor.password)
    await page.goto(`/charts/new?datasetId=${dataset.id}`)
    await expect(page.locator('[data-test="editor-dataset"]')).toContainText(dataset.name)

    // 1. Build PIE chart (region + SUM(amount)) and verify preview matches expected.json.
    await page.locator('[data-test="type-PIE"]').click()
    await page.locator(CHART_NAME_INPUT).fill(chartName)

    await addFieldToZone(page, 'region', 'dimensions')
    const initialPreviewRes = page.waitForResponse(
      (res) =>
        res.request().method() === 'POST' && res.url().endsWith('/api/charts/preview') && res.status() === 200,
    )
    await addFieldToZone(page, 'amount', 'measures')

    const initialResult = (await (await initialPreviewRes).json()) as QueryResultDto
    expectRegionAmountQueryResult(initialResult, '饼图初始预览')
    await expectPieChartRenderedRegions(page, '饼图初始预览')

    // Default PieOptions: donut = false, showPercent = true.
    await expect(page.locator('[data-test="option-donut-false"]')).toHaveClass(/is-active/)
    const showPercentSwitch = page.locator('[data-test="option-showPercent"] .el-switch')
    await expect(showPercentSwitch).toHaveClass(/is-checked/)

    // 2. Switch to donut and toggle percent label option, then verify render-state and saved spec.
    await page.locator('[data-test="option-donut-true"]').click()
    await expect(page.locator('[data-test="option-donut-true"]')).toHaveClass(/is-active/)
    await expectPieChartRenderedRegions(page, '切换环图后预览')

    await showPercentSwitch.click()
    await expect(showPercentSwitch).not.toHaveClass(/is-checked/)
    await waitForChartReady(page)

    const saveChartRes = page.waitForResponse(
      (res) => res.request().method() === 'POST' && res.url().endsWith('/api/charts') && res.status() === 201,
    )
    await page.locator('[data-test="config-panel"] [data-test="save"]').click()
    const savedChart = (await (await saveChartRes).json()) as ChartDto
    expect(savedChart.chartType).toBe('PIE')
    expect(savedChart.spec.options).toEqual({ donut: true, showPercent: false })
    await expect(page).toHaveURL(new RegExp(`/charts/${savedChart.id}/edit$`))

    // Verify saved donut chart on /charts/:id view page.
    const viewDataRes = page.waitForResponse(
      (res) =>
        res.request().method() === 'GET' &&
        res.url().endsWith(`/api/charts/${savedChart.id}/data`) &&
        res.status() === 200,
    )
    await page.locator('[data-test="open-view"]').click()
    await expect(page).toHaveURL(new RegExp(`/charts/${savedChart.id}$`))
    await expect(page.locator('[data-test="chart-type"]')).toHaveText('饼图')
    expectRegionAmountQueryResult((await (await viewDataRes).json()) as QueryResultDto, '环图查看页')
    await expectPieChartRenderedRegions(page, '环图查看页')

    // 3. Reopen editor and add STRING IN filter on `region` with remote candidate search (US-35 / US-52).
    await page.locator('[data-test="edit"]').click()
    await expect(page).toHaveURL(new RegExp(`/charts/${savedChart.id}/edit$`))
    await waitForChartReady(page)

    await addFieldToZone(page, 'region', 'filters')
    const filterZone = page.locator('[data-test="zone-filters"]')
    await filterZone.locator('[data-test="filter-operator-select"]').click()
    await page.locator('[data-test="op-IN"]:visible').click()

    const listSelect = filterZone.locator('[data-test="filter-list-select"]')
    await expect(listSelect).toBeVisible()

    // Open dropdown -> fetches GET /api/datasets/{id}/fields/{fieldId}/values without `q`.
    const valuesPath = `/api/datasets/${dataset.id}/fields/${regionField!.id}/values`
    const allValuesRes = page.waitForResponse((res) => {
      if (res.request().method() !== 'GET' || res.status() !== 200) return false
      const url = new URL(res.url())
      return url.pathname === valuesPath && !url.searchParams.has('q')
    })
    await listSelect.click()
    const allValues = (await (await allValuesRes).json()) as FieldValuesDto
    const expectedAllRegions = EXPECTED.sales_orders.by_region.map((r) => r.region)
    expect(allValues.truncated).toBe(false)
    expect(allValues.values).toHaveLength(expectedAllRegions.length)
    expect(new Set(allValues.values)).toEqual(new Set(expectedAllRegions))
    await expect(page.locator('[data-test="filter-candidate-option"]:visible')).toHaveCount(expectedAllRegions.length)

    // Remote search "华东" -> fetches GET .../values?q=华东.
    const searchValuesRes = page.waitForResponse((res) => {
      if (res.request().method() !== 'GET' || res.status() !== 200) return false
      const url = new URL(res.url())
      return url.pathname === valuesPath && url.searchParams.get('q') === '华东'
    })
    await listSelect.locator('input').fill('华东')
    const searchedValues = (await (await searchValuesRes).json()) as FieldValuesDto
    expect(searchedValues.truncated).toBe(false)
    expect(searchedValues.values).toEqual(['华东'])

    const eastOption = page.locator('[data-test="filter-candidate-option"]:visible', { hasText: /^华东$/ }).first()
    await expect(eastOption).toBeVisible()

    // Select "华东" -> triggers chart preview returning ONLY 华东 with exact expected amount.
    const filteredPreviewRes = page.waitForResponse(
      (res) =>
        res.request().method() === 'POST' && res.url().endsWith('/api/charts/preview') && res.status() === 200,
    )
    await eastOption.click()
    await page.keyboard.press('Escape')

    const eastExpected = expectedRegionAmounts().find((r) => r.region === '华东')!
    const filteredResult = (await (await filteredPreviewRes).json()) as QueryResultDto
    expect(filteredResult.truncated).toBe(false)
    expect(filteredResult.rowCount).toBe(1)
    expect(filteredResult.rows).toEqual([['华东', eastExpected.amount]])

    await expectPieChartRenderedRegions(page, '筛选华东后饼图', [eastExpected])

    await editorApi.dispose()
    await admin.dispose()
  })

  test('#190 US-46 / US-47 饼图含负值度量：提示「饼图不支持负值」、不渲染图表且 data-render-state="error"', async ({
    page,
  }) => {
    const admin = await Api.admin()
    const editor = await seedUser(admin, 'EDITOR', 'e2e-pie-neg-')
    const ds = await createSyncedSampleDatasource(admin, 'pg', 'e2e-pie-neg-')
    const negDataset = await createSqlDatasetApi(
      admin,
      ds.id,
      'SELECT region, -amount AS neg_amount FROM "sample"."sales_orders"',
      uniq('负金额SQL-'),
    )

    await uiLogin(page, editor.username, editor.password)
    await page.goto(`/charts/new?datasetId=${negDataset.id}`)
    await expect(page.locator('[data-test="editor-dataset"]')).toContainText(negDataset.name)

    await page.locator('[data-test="type-PIE"]').click()
    await addFieldToZone(page, 'region', 'dimensions')

    const previewRes = page.waitForResponse(
      (res) =>
        res.request().method() === 'POST' && res.url().endsWith('/api/charts/preview') && res.status() === 200,
    )
    await addFieldToZone(page, 'neg_amount', 'measures')
    const result = (await (await previewRes).json()) as QueryResultDto
    expect(result.rowCount).toBe(EXPECTED.sales_orders.by_region.length)
    expect(result.rows.every(([, v]) => Number(v) < 0)).toBe(true)

    await waitForChartError(page)
    await expect(page.locator('[data-testid="chart-error"]')).toBeVisible()
    await expect(page.locator('[data-testid="chart-error"]')).toContainText('饼图不支持负值')
    await expect(page.locator('[data-testid="echart"]')).toHaveCount(0)

    await admin.dispose()
  })
})

test.describe('UX-09 / US-72 删除引用保护与引用详情弹窗 (#190)', () => {
  test('#190 US-72 删除被数据集引用的数据源 → 409 RESOURCE_IN_USE，弹窗列出引用数据集与总数，点击跳转数据集详情', async ({
    page,
  }) => {
    const admin = await Api.admin()
    const ds = await createSyncedSampleDatasource(admin, 'pg', 'e2e-ref-ds-')
    const dataset = await createTableDatasetApi(admin, ds.id, ds.schema, 'regions', uniq('引用数据源的数据集-'))

    await uiLogin(page, ADMIN.username, ADMIN.password)
    await page.goto('/datasources')
    await page.locator(SEARCH).fill(ds.name)
    await expect(page.locator(`[data-test="actions-${ds.id}"] [data-test="delete"]`)).toBeVisible()

    await page.locator(`[data-test="actions-${ds.id}"] [data-test="delete"]`).click()
    const deleteRes = page.waitForResponse(
      (res) =>
        res.request().method() === 'DELETE' && res.url().endsWith(`/api/datasources/${ds.id}`) && res.status() === 409,
    )
    await page.getByRole('dialog').getByRole('button', { name: '删除' }).click()
    const err = (await (await deleteRes).json()) as ResourceInUseErrorBody
    expect(err.code).toBe('RESOURCE_IN_USE')
    expect(err.details.total).toBe(1)
    expect(err.details.references).toHaveLength(1)
    expect(err.details.references[0]).toMatchObject({ type: 'DATASET', id: dataset.id, name: dataset.name })

    const dialog = page.locator('[data-test="references-dialog"]')
    await expect(dialog).toBeVisible()
    await expect(dialog.locator('[data-test="references-total"]')).toContainText('共 1 项引用')
    await expect(dialog.locator('[data-test="reference-type"]')).toHaveText(['数据集'])
    await expect(dialog.locator('[data-test="reference-link"]')).toHaveText([dataset.name])

    await dialog.locator('[data-test="reference-link"]').first().click()
    await expect(dialog).toBeHidden()
    await expect(page).toHaveURL(new RegExp(`/datasets/${dataset.id}$`))
    await expect(page.locator('[data-test="title"]')).toHaveText(dataset.name)

    expect((await admin.get(`/api/datasources/${ds.id}`)).status()).toBe(200)
    await admin.dispose()
  })

  test('#190 US-72 删除被图表引用的数据集 → 409 RESOURCE_IN_USE，弹窗列出引用图表与总数，点击跳转图表查看页', async ({
    page,
  }) => {
    const admin = await Api.admin()
    const editor = await seedUser(admin, 'EDITOR', 'e2e-ref-dset-')
    const editorApi = await Api.login(editor.username, editor.password)
    const ds = await createSyncedSampleDatasource(admin, 'pg', 'e2e-ref-dset-')
    const dataset = await createTableDatasetApi(editorApi, ds.id, ds.schema, 'sales_orders', uniq('被引用的数据集-'))
    const chart = await createRegionAmountBarChartApi(editorApi, dataset, uniq('引用数据集的图表-'))

    await uiLogin(page, editor.username, editor.password)
    await page.goto('/datasets')
    await page.locator(SEARCH).fill(dataset.name)
    await expect(page.locator(`[data-test="actions-${dataset.id}"] [data-test="delete"]`)).toBeVisible()

    await page.locator(`[data-test="actions-${dataset.id}"] [data-test="delete"]`).click()
    const deleteRes = page.waitForResponse(
      (res) =>
        res.request().method() === 'DELETE' &&
        res.url().endsWith(`/api/datasets/${dataset.id}`) &&
        res.status() === 409,
    )
    await page.getByRole('dialog').getByRole('button', { name: '删除' }).click()
    const err = (await (await deleteRes).json()) as ResourceInUseErrorBody
    expect(err.code).toBe('RESOURCE_IN_USE')
    expect(err.details.total).toBe(1)
    expect(err.details.references).toHaveLength(1)
    expect(err.details.references[0]).toMatchObject({ type: 'CHART', id: chart.id, name: chart.name })

    const dialog = page.locator('[data-test="references-dialog"]')
    await expect(dialog).toBeVisible()
    await expect(dialog.locator('[data-test="references-total"]')).toContainText('共 1 项引用')
    await expect(dialog.locator('[data-test="reference-type"]')).toHaveText(['图表'])
    await expect(dialog.locator('[data-test="reference-link"]')).toHaveText([chart.name])

    await dialog.locator('[data-test="reference-link"]').first().click()
    await expect(dialog).toBeHidden()
    await expect(page).toHaveURL(new RegExp(`/charts/${chart.id}$`))
    await expect(page.locator('[data-test="title"]')).toHaveText(chart.name)

    expect((await admin.get(`/api/datasets/${dataset.id}`)).status()).toBe(200)
    await editorApi.dispose()
    await admin.dispose()
  })

  test('#190 US-72 删除名下有资源的用户 → 409 RESOURCE_IN_USE，弹窗按类型列出全部资源与总数，点击跳转对应详情页', async ({
    page,
  }) => {
    const admin = await Api.admin()
    const targetUser = await seedUser(admin, 'EDITOR', 'e2e-ref-usr-')
    const targetApi = await Api.login(targetUser.username, targetUser.password)
    const ds = await createSyncedSampleDatasource(admin, 'pg', 'e2e-ref-usr-')
    const dataset = await createTableDatasetApi(targetApi, ds.id, ds.schema, 'sales_orders', uniq('用户名下数据集-'))
    const chart = await createRegionAmountBarChartApi(targetApi, dataset, uniq('用户名下图表-'))

    await uiLogin(page, ADMIN.username, ADMIN.password)
    await page.goto('/users')
    await page.locator(SEARCH).fill(targetUser.username)
    const deleteBtn = page.locator(`[data-test="actions-${targetUser.username}"] [data-test="delete"]`)
    await expect(deleteBtn).toBeVisible()

    await deleteBtn.click()
    const deleteRes = page.waitForResponse(
      (res) =>
        res.request().method() === 'DELETE' &&
        res.url().endsWith(`/api/users/${targetUser.id}`) &&
        res.status() === 409,
    )
    await page.getByRole('dialog').getByRole('button', { name: '删除' }).click()
    const err = (await (await deleteRes).json()) as ResourceInUseErrorBody
    expect(err.code).toBe('RESOURCE_IN_USE')
    expect(err.details.total).toBe(2)
    expect(err.details.references).toHaveLength(2)
    expect(err.details.references[0]).toMatchObject({ type: 'DATASET', id: dataset.id, name: dataset.name })
    expect(err.details.references[1]).toMatchObject({ type: 'CHART', id: chart.id, name: chart.name })

    const dialog = page.locator('[data-test="references-dialog"]')
    await expect(dialog).toBeVisible()
    await expect(dialog.locator('[data-test="references-total"]')).toContainText('共 2 项引用')
    await expect(dialog.locator('[data-test="reference-type"]')).toHaveText(['数据集', '图表'])
    await expect(dialog.locator('[data-test="reference-link"]')).toHaveText([dataset.name, chart.name])
    await expect(dialog.locator('[data-test="references-action"]')).toHaveText('改为禁用')

    // Clicking the chart item jumps to its detail page.
    await dialog.locator('[data-test="reference-link"]').nth(1).click()
    await expect(dialog).toBeHidden()
    await expect(page).toHaveURL(new RegExp(`/charts/${chart.id}$`))
    await expect(page.locator('[data-test="title"]')).toHaveText(chart.name)

    const userAfter = await admin.getUser(targetUser.id)
    expect(userAfter.enabled).toBe(true)
    await targetApi.dispose()
    await admin.dispose()
  })
})
