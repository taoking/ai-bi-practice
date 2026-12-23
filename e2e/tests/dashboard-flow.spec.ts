import { mkdir, writeFile } from 'node:fs/promises'
import { execFileSync } from 'node:child_process'
import { isAbsolute, join } from 'node:path'
import { expect, test, type Page, type Response } from '@playwright/test'
import { Api } from '../support/api'
import {
  addFieldToZone, expectedRegionAmounts, expectBarChartRenderedRegions, expectPieChartRenderedRegions,
  expectRegionAmountQueryResult, pickRemoteSelect, sampleTableSqlRef, setSqlEditorValue,
  type ChartDto, type DatasetDto, type QueryResultDto,
} from '../support/chart'
import {
  browserJson, chartDataPath, dashboardCard, DASHBOARDS, EAST, getDashboard, gridItem, readGridItem,
  selectRegion, waitForResponse, type DashboardDto, type FilterValue,
} from '../support/dashboard'
import { fillNewDatasource, waitForSyncSettled, type DatasourceDetail } from '../support/datasource'
import { ADMIN, EXPECTED, REPO_ROOT, uniq, type SampleDb } from '../support/env'
import { SEARCH, uiLogin } from '../support/ui'

// Manual screenshots (docs/08-用户手册-img/) target ~1280 px wide and < 300 KB each.
const VIEWPORT = { width: 1280, height: 960 }
const REGIONS = expectedRegionAmounts()
const EAST_ROW = REGIONS.filter(({ region }) => region === EAST)
const tag = (page: Page, testId: string) => page.locator(`[data-test="${testId}"]`)
const editInput = (page: Page, testId: string) =>
  page.locator(`input[data-test="${testId}"], [data-test="${testId}"] input`)

const SHOTS = {
  '01-login': '空登录页',
  '02-datasource': '只读示例库同步成功，显示 sales_orders 表结构',
  '03-table-dataset': '已保存单表数据集的真实数据预览',
  '04-sql-dataset': 'SQL 编辑器和 SELECT 试运行结果',
  '05-chart': '已保存的各区域销售额柱状图',
  '06-dashboard': '保存并重新打开后的双图仪表盘，所有区域',
  '07-dashboard-filter': '选择华东后重新取数的双图仪表盘',
}

async function capture(page: Page, dir: string | undefined, step: keyof typeof SHOTS): Promise<void> {
  if (!dir) return
  await mkdir(dir, { recursive: true })
  await expect(page.locator('.el-message:visible')).toHaveCount(0)
  const tooltips = page.getByTestId('echart').locator(':scope > div:not(:has(canvas)):visible')
  if (step === '07-dashboard-filter') {
    // The pie tooltip shows the exact filtered amount in the manual.
    await expect(tooltips.filter({ hasText: EAST })).toContainText(EAST_ROW[0].formatted)
  } else {
    await page.mouse.move(0, 0)
    await expect(tooltips).toHaveCount(0)
  }
  await page.screenshot({ path: join(dir, `${step}.png`), animations: 'disabled', scale: 'css' })
}

async function createDatasource(page: Page, admin: Api, db: SampleDb, name: string, screenshots?: string) {
  await fillNewDatasource(page, 'reader', name, undefined, db)
  await tag(page, 'test-connection').click()
  await expect(tag(page, 'check-READ_ONLY')).toContainText('连接成功，账号只读')
  const createdResponse = waitForResponse(page, 'POST', '/api/datasources')
  await tag(page, 'datasource-submit').click()
  const datasource = await browserJson<DatasourceDetail>(createdResponse, 201)
  const synced = await waitForSyncSettled(admin, datasource.id)
  expect(synced.sync.status).toBe('SUCCEEDED')
  await page.goto(`/datasources/${datasource.id}`)
  await expect(page.getByTestId('sync-status-tag')).toHaveText('同步成功')
  const schema = EXPECTED.schema[db]
  const tableKey = `table:${JSON.stringify([schema, 'sales_orders'])}`
  await page.locator(`[data-test="node-table"][data-key='${tableKey}']`).click()
  await expect(tag(page, 'node-column').filter({ hasText: 'order_id' })).toBeVisible()
  await capture(page, screenshots, '02-datasource')
  return { name, schema, id: datasource.id, tableKey }
}

async function createTableDataset(
  page: Page, ds: { name: string; id: number; schema: string; tableKey: string }, name: string, screenshots?: string,
) {
  await page.goto('/datasets')
  await tag(page, 'dataset-create').click()
  await pickRemoteSelect(page, 'datasource-select', ds.name)
  await page.locator(`[data-test="node-table"][data-key='${ds.tableKey}']`).click()
  await expect(tag(page, 'picked-table')).toHaveText(`${ds.schema}.sales_orders`)
  await editInput(page, 'name-input').fill(name)
  const createdResponse = waitForResponse(page, 'POST', '/api/datasets')
  await tag(page, 'save').click()
  const dataset = await browserJson<DatasetDto>(createdResponse, 201)
  expect(dataset).toMatchObject({ name, datasourceId: ds.id, kind: 'TABLE' })
  expect(dataset.fields.map((field) => field.columnName)).toEqual(EXPECTED.tables.sales_orders.columns.map((col) => col.name))
  await expect(page).toHaveURL(new RegExp(`/datasets/${dataset.id}$`))
  const previewResponse = waitForResponse(page, 'GET', `/api/datasets/${dataset.id}/preview`)
  await page.getByRole('tab', { name: '预览' }).click()
  const preview = await browserJson<QueryResultDto>(previewResponse, 200)
  expect(preview.rowCount).toBe(Math.min(preview.limit, EXPECTED.tables.sales_orders.rows))
  expect(preview.truncated).toBe(EXPECTED.tables.sales_orders.rows > preview.limit)
  await expect(page.getByTestId('preview-table')).toBeVisible()
  await capture(page, screenshots, '03-table-dataset')
  return dataset
}

async function createSqlDataset(
  page: Page, db: SampleDb, ds: { name: string; id: number }, name: string, screenshots?: string,
) {
  await page.goto('/datasets')
  await tag(page, 'dataset-create-sql').click()
  await pickRemoteSelect(page, 'datasource-select', ds.name)
  await editInput(page, 'name-input').fill(name)
  const sql = `SELECT order_id, region, amount\nFROM ${sampleTableSqlRef(db, 'sales_orders')}`
  await setSqlEditorValue(page, sql)
  const dryRunResponse = waitForResponse(page, 'POST', '/api/datasets/sql/dry-run')
  await page.getByTestId('sql-dry-run').click()
  const preview = await browserJson<QueryResultDto>(dryRunResponse, 200)
  expect(preview.rowCount).toBe(Math.min(preview.limit, EXPECTED.tables.sales_orders.rows))
  expect(preview.truncated).toBe(EXPECTED.tables.sales_orders.rows > preview.limit)
  expect(preview.columns.map((col) => col.label)).toEqual(['order_id', 'region', 'amount'])
  await expect(page.getByTestId('sql-inferred-column')).toHaveCount(3)
  await capture(page, screenshots, '04-sql-dataset')
  const createdResponse = waitForResponse(page, 'POST', '/api/datasets/sql')
  await tag(page, 'save').click()
  const dataset = await browserJson<DatasetDto>(createdResponse, 201)
  expect(dataset).toMatchObject({ name, datasourceId: ds.id, kind: 'SQL' })
  await expect(page).toHaveURL(new RegExp(`/datasets/${dataset.id}$`))
  return dataset
}

async function createChart(page: Page, dataset: DatasetDto, type: 'BAR' | 'PIE', name: string, fromDashboard = false) {
  if (fromDashboard) {
    await tag(page, 'new-chart').click()
  } else {
    await page.goto('/charts')
    await tag(page, 'chart-create').click()
  }
  await pickRemoteSelect(page, 'dataset-select', dataset.name)
  await expect(tag(page, 'editor-dataset')).toContainText(dataset.name)
  await tag(page, `type-${type}`).click()
  await editInput(page, 'chart-name-input').fill(name)
  await addFieldToZone(page, 'region', 'dimensions')
  const previewResponse = waitForResponse(page, 'POST', '/api/charts/preview')
  await addFieldToZone(page, 'amount', 'measures')
  expectRegionAmountQueryResult(await browserJson<QueryResultDto>(previewResponse, 200), `${type} 编辑预览`)
  const createdResponse = waitForResponse(page, 'POST', '/api/charts')
  await page.locator('[data-test="config-panel"] [data-test="save"]').click()
  const chart = await browserJson<ChartDto>(createdResponse, 201)
  expect(chart).toMatchObject({ name, datasetId: dataset.id, chartType: type })
  if (!fromDashboard) await expect(page).toHaveURL(new RegExp(`/charts/${chart.id}/edit$`))
  return chart
}

async function addDashboardChart(page: Page, chart: ChartDto) {
  await editInput(page, 'add-chart-search').fill(chart.name)
  const add = tag(page, `add-chart-btn-${chart.id}`)
  await expect(add).toHaveText('添加')
  await add.click()
  await expect(add).toHaveText('已添加')
  return add
}

async function configureRegionFilter(page: Page, chartIds: number[]) {
  await tag(page, 'config-filters').click()
  await tag(page, 'add-filter').click()
  // New filters default to the dataset of the first chart. Select its exact region field.
  const field = tag(page, 'filter-field-select').getByRole('combobox')
  await expect(field).toBeEnabled()
  await field.click()
  await page.locator('.el-select-dropdown__item:visible').filter({ hasText: /^region（[^）]+）$/ }).click()
  await editInput(page, 'filter-name-input').fill('区域')
  for (const id of chartIds) {
    await expect(tag(page, `filter-scope-chart-${id}`).locator('input')).toBeChecked()
  }
  await tag(page, 'filter-config-confirm').click()
  await expect(tag(page, 'filter-config-dialog')).toBeHidden()
}

async function moveAndResizeChart(page: Page, chartId: number) {
  const grid = page.getByTestId('dashboard-grid')
  const item = gridItem(page, chartId)
  const header = item.getByTestId('dashboard-grid-header')
  await header.scrollIntoViewIfNeeded()
  const original = await readGridItem(page, chartId)
  expect(original).toMatchObject({ x: 0, y: 4, w: 6, h: 4 })
  const gridBox = (await grid.boundingBox())!
  const itemBox = (await item.boundingBox())!
  const headerBox = (await header.boundingBox())!
  const columnWidth = gridBox.width / 12
  const position = { x: headerBox.width / 2, y: headerBox.height / 2 }
  await header.hover({ position })
  const x = headerBox.x + position.x
  const y = headerBox.y + position.y
  await page.mouse.down()
  // Move right first to avoid passing through the first card on the way up.
  await page.mouse.move(x + columnWidth * 6, y, { steps: 12 })
  await page.mouse.move(x + columnWidth * 6, y - itemBox.height, { steps: 12 })
  await page.mouse.up()
  await expect(item).toHaveAttribute('data-x', '6')
  await expect(item).toHaveAttribute('data-y', '0')

  const handle = item.locator('.ui-resizable-e')
  await handle.hover()
  const resizeBox = (await handle.boundingBox())!
  const resizeX = resizeBox.x + resizeBox.width / 2
  const resizeY = resizeBox.y + resizeBox.height / 2
  await page.mouse.move(resizeX, resizeY)
  await page.mouse.down()
  await page.mouse.move(resizeX - columnWidth, resizeY, { steps: 10 })
  await page.mouse.up()
  await expect(item).toHaveAttribute('data-w', '5')
  expect(await readGridItem(page, chartId)).toEqual({ ...original, x: 6, y: 0, w: 5 })
}

async function assertChartData(response: Promise<Response>, values: FilterValue[], context: string) {
  const res = await response
  expect(res.request().postDataJSON()).toEqual({ filterValues: values })
  const result = await browserJson<QueryResultDto>(Promise.resolve(res), 200)
  expectRegionAmountQueryResult(result, context, values.length ? EAST_ROW : REGIONS)
}

for (const db of ['pg', 'mysql'] as const) {
  const label = `sample-${db}`
  test(`#190 US-60–63 ${label} 双库主链：数据源、单表与 SQL、柱图和饼图、布局持久化、华东与重置`, async ({ page }, testInfo) => {
    test.setTimeout(150_000)
    await page.setViewportSize(VIEWPORT)
    const screenshots = db === 'pg' ? process.env.E2E_MANUAL_SCREENSHOTS : undefined
    if (screenshots) expect(isAbsolute(screenshots), 'E2E_MANUAL_SCREENSHOTS must be an absolute path').toBe(true)
    const name = (base: string) => screenshots ? base : uniq(`${base}-${db}-`)
    const admin = await Api.admin()
    try {
      if (screenshots) {
        await page.goto('/login')
        await expect(page.locator('input[name="username"]')).toHaveValue('')
        await expect(page.locator('input[name="password"]')).toHaveValue('')
        await capture(page, screenshots, '01-login')
      }
      await uiLogin(page, ADMIN.username, ADMIN.password)
      const datasource = await createDatasource(page, admin, db, name('示例销售数据源'), screenshots)
      const tableDataset = await createTableDataset(page, datasource, name('销售订单（单表）'), screenshots)
      const sqlDataset = await createSqlDataset(page, db, datasource, name('销售订单（SQL）'), screenshots)
      const dataset = db === 'pg' ? sqlDataset : tableDataset
      const bar = await createChart(page, dataset, 'BAR', name('各区域销售额'))
      await page.goto(`/charts/${bar.id}`)
      await expectBarChartRenderedRegions(page, `${label} 柱图查看页`)
      await capture(page, screenshots, '05-chart')
      const pie = await createChart(page, dataset, 'PIE', name('各区域销售额占比'))

      await page.goto('/dashboards')
      await tag(page, 'dashboard-create').click()
      const dashboardName = name('区域销售总览')
      await editInput(page, 'dashboard-name-input').fill(dashboardName)
      const createdResponse = waitForResponse(page, 'POST', DASHBOARDS)
      await tag(page, 'dashboard-create-submit').click()
      const dashboard = await browserJson<DashboardDto>(createdResponse, 201)
      const dashboardPath = `/dashboards/${dashboard.id}`
      await expect(page).toHaveURL(new RegExp(`${dashboardPath}\\?mode=edit$`))
      let writes = 0
      page.on('request', (request) => {
        if (request.method() === 'PUT' && new URL(request.url()).pathname === `${DASHBOARDS}/${dashboard.id}`) writes++
      })
      await page.goto(`${dashboardPath}?mode=edit&appendChartId=${bar.id}`)
      await expect(tag(page, 'new-chart')).toBeEnabled()
      await page.reload()
      await expect(tag(page, 'new-chart')).toBeEnabled()
      expect(writes).toBe(0)
      await tag(page, 'add-chart').click()
      const duplicate = await addDashboardChart(page, bar)
      await duplicate.click()
      await expect(page.getByText('该图表已在仪表盘中，不能重复添加')).toBeVisible()
      await addDashboardChart(page, pie)
      await tag(page, 'add-chart-close').click()
      await expect(tag(page, 'add-chart-dialog')).toBeHidden()
      await expect(page.getByTestId('dashboard-grid-item')).toHaveCount(2)
      await moveAndResizeChart(page, pie.id)
      await configureRegionFilter(page, [bar.id, pie.id])

      const layout = await Promise.all([bar.id, pie.id].map((id) => readGridItem(page, id)))
      const savedLayout = layout.map((item) => ({ ...item, crossFilter: null }))
      const saveResponse = waitForResponse(page, 'PUT', `${DASHBOARDS}/${dashboard.id}`)
      await tag(page, 'save-dashboard').click()
      const saved = await browserJson<DashboardDto>(saveResponse, 200)
      expect(saved.layout).toEqual(savedLayout)
      expect(saved.version).toBe(dashboard.version + 1)
      expect(saved.charts).toEqual([bar, pie].map(({ id }) => expect.objectContaining({ id, datasetId: dataset.id })))
      expect(saved.filters).toEqual([expect.objectContaining({
        name: '区域', type: 'SELECT', datasetId: dataset.id, defaultValues: [], excludedChartIds: [],
        fieldId: dataset.fields.find(({ columnName }) => columnName === 'region')?.id,
      })])
      const filter = saved.filters[0]
      await expect(page).toHaveURL(new RegExp(`${dashboardPath}$`))

      await page.goto('/dashboards')
      await page.locator(SEARCH).fill(dashboardName)
      const chartIds = [bar.id, pie.id]
      const responses = () => chartIds.map((id) => waitForResponse(page, 'POST', chartDataPath(dashboard.id, id)))
      const openResponses = responses()
      await tag(page, 'open-view').filter({ has: page.getByText(dashboardName, { exact: true }) }).click()
      await expect(page).toHaveURL(new RegExp(`${dashboardPath}$`))
      await expect(page.getByTestId('dashboard-grid')).toHaveAttribute('data-editable', 'false')
      expect(await Promise.all(chartIds.map((id) => readGridItem(page, id)))).toEqual(layout)
      expect((await getDashboard(admin, dashboard.id)).layout).toEqual(savedLayout)

      async function assertDashboardCharts(data: Promise<Response>[], values: FilterValue[], phase: string) {
        await Promise.all(data.map((response, i) => assertChartData(response, values, `${label} ${phase} ${chartIds[i]}`)))
        const expected = values.length ? EAST_ROW : REGIONS
        await expectBarChartRenderedRegions(page, `${label} ${phase} 柱图`, expected, dashboardCard(page, bar.id))
        await expectPieChartRenderedRegions(page, `${label} ${phase} 饼图`, expected, dashboardCard(page, pie.id))
      }

      await assertDashboardCharts(openResponses, [], '打开已保存仪表盘')
      await capture(page, screenshots, '06-dashboard')
      const filteredResponses = responses()
      await selectRegion(page, filter.id)
      await assertDashboardCharts(filteredResponses, [{ filterId: filter.id, values: [EAST] }], '筛选华东')
      await capture(page, screenshots, '07-dashboard-filter')
      const resetResponses = responses()
      await tag(page, 'filter-bar-reset').click()
      await assertDashboardCharts(resetResponses, [], '重置全部区域')
      await expect(tag(page, 'filter-bar-reset')).toBeDisabled()

      await page.goto(`${dashboardPath}?mode=edit`)
      const appendResponse = waitForResponse(page, 'PUT', `${DASHBOARDS}/${dashboard.id}`)
      const added = await createChart(page, dataset, 'BAR', name('回跳新增柱图'), true)
      const appended = await browserJson<DashboardDto>(appendResponse, 200)
      expect(appended.layout.map(({ chartId }) => chartId)).toEqual([bar.id, pie.id, added.id])
      await expect(page.getByTestId('dashboard-grid-item')).toHaveCount(3)
      await page.goBack()
      await page.goForward()
      await expect(page.getByTestId('dashboard-grid-item')).toHaveCount(3)
      expect(writes).toBe(2) // manual save plus the single automatic append

      if (screenshots) {
        const commit = execFileSync('git', ['rev-parse', 'HEAD'], { cwd: REPO_ROOT, encoding: 'utf8' }).trim()
        await writeFile(join(screenshots, 'metadata.json'), JSON.stringify({
          commit, test: testInfo.title, db: label, viewport: VIEWPORT,
          command: 'E2E_MANUAL_SCREENSHOTS=<目录> npm test -- tests/dashboard-flow.spec.ts --grep sample-pg',
          screenshots: Object.entries(SHOTS).map(([step, description]) => ({ file: `${step}.png`, description })),
        }, null, 2) + '\n')
      }
    } finally {
      await admin.dispose()
    }
  })
}
