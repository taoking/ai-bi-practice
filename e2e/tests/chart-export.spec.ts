import { expect, test, type Page } from '@playwright/test'
import { readFile } from 'node:fs/promises'
import { createUngranted, expectNotGranted } from '../support/access'
import { Api, seedUser } from '../support/api'
import { targetLogs } from '../support/audit'
import {
  createSyncedSampleDatasource, createTableDatasetApi, expectRegionAmountQueryResult, formatExpectedNumber,
  waitForChartReady, type ChartDto, type QueryResultDto,
} from '../support/chart'
import {
  browserJson, chartDataPath, createPublicDashboardApi, dashboardCard, EAST, regionFilter, selectRegion, waitForResponse,
} from '../support/dashboard'
import { EXPECTED } from '../support/env'
import {
  createPublicChartApi, expectedPivotTable, expectSamePivot, fieldId, filterColumn, filterFirstRow, measure,
  pivotSpec, readPivotTable, type PivotTable,
} from '../support/pivot'
import { filled } from '../support/reportFormulas'
import { uiLogin } from '../support/ui'
import { readExport, xlsxCell, type ExportedReport } from '../support/xlsx'

test.use({ actionTimeout: 10_000 })

async function download(page: Page, admin: Api, actorId: number, chart: ChartDto, result: QueryResultDto,
  card?: { dashboardId: number; dashboardName: string; filterIds: string[]; crossFilterChartIds: number[] }) {
  const button = page.locator(card ? `[data-test="card-export-${chart.id}"]` : '[data-test="export"]')
  const start = page.waitForEvent('download')
  await button.click()
  const file = await start
  expect(file.suggestedFilename()).toContain(chart.name)
  const data = await readFile(await file.path())
  const out = readExport(data)
  expect(out.sheet.name).toBe(chart.name)
  const events = (await targetLogs(admin, 'CHART', chart.id)).filter((e) => e.action === 'CHART_EXPORTED')
  const event = events.at(-1)!
  expect(event.actor.id).toBe(actorId)
  expect(event.details).toEqual({
    chartType: chart.chartType, datasetId: chart.datasetId, rowCount: result.rowCount, columnCount: out.table.columnCount,
    truncated: result.truncated, fileBytes: data.length, ...card,
  })
  expect(JSON.stringify(event)).not.toMatch(/华东|线上/)
  const notice = chart.chartType === 'PIVOT' ? '个组合；小计和总计按全部数据计算' : '行'
  expect(out.footer.slice(1)).toEqual(result.truncated ? [`只包含前 ${result.rowCount} ${notice}`] : [])
  return out
}

/** Expand merged labels but keep numeric values numeric until formatting for comparison with the DOM. */
function checkPivot(out: ExportedReport, shown: PivotTable) {
  const [channels, labels, ...rows] = filled(out.table)
  expect(labels.slice(0, 2)).toEqual(['region', 'city'])
  expect(channels.slice(2).map((name, i) => [name, labels[i + 2]])).toEqual(shown.columns)
  expect(rows).toHaveLength(shown.lines.length)
  rows.forEach((row, i) => {
    const { path, cells } = shown.lines[i]
    expect(row.slice(0, 2)).toEqual(path.length === 1 ? [path[0], path[0]] : path)
    const values = row.slice(2).map((text, j) => {
      if (text === '' || text === '未返回') return text
      const cell = xlsxCell(out.sheet, i + 3, j + 3)
      expect(cell.type).toBe('number')
      return formatExpectedNumber(Number(cell.value))
    })
    expect(values, path.join('/')).toEqual(cells)
  })
}

for (const role of ['ADMIN', 'EDITOR', 'VIEWER', 'UNGRANTED'] as const) {
  test(`#618 US-54 ${role} 柱图、仪表盘透视表导出与筛选联动后的页面一致，审计仅含编号`, async ({ page }) => {
    const admin = await Api.admin()
    try {
      const user = role === 'UNGRANTED' ? await createUngranted(admin) : await seedUser(admin, role, 'e2e-ce-')
      const ds = await createSyncedSampleDatasource(admin, 'pg', 'e2e-ce-')
      const dataset = await createTableDatasetApi(admin, ds.id, ds.schema, 'sales_orders')
      if (role === 'UNGRANTED') {
        const api = await Api.login(user.username, user.password)
        try {
          await expectNotGranted(await api.get(`/api/datasets/${dataset.id}`))
        } finally {
          await api.dispose()
        }
      }
      const channel = { fieldId: fieldId(dataset, 'channel') }
      const base = { specVersion: 1, datasetId: dataset.id, measures: [measure(dataset, 'amount', 'SUM')], filters: [], sorts: [] }
      const bar = await createPublicChartApi(admin, '柱图-', { ...base, chartType: 'BAR', dimensions: [{ fieldId: fieldId(dataset, 'region') }] })
      const source = await createPublicChartApi(admin, '渠道-', { ...base, chartType: 'TABLE', mode: 'AGGREGATE', dimensions: [channel] })
      const pivot = await createPublicChartApi(admin, '透视表-', pivotSpec(dataset, 'region_city_channel'))
      const filter = regionFilter(dataset)
      const dashboard = await createPublicDashboardApi(admin, [
        { chartId: source.id, x: 0, y: 0, w: 12, h: 4, crossFilter: { fields: [channel], excludedChartIds: [] } },
        { chartId: pivot.id, x: 0, y: 4, w: 12, h: 7 },
      ], [filter])
      await uiLogin(page, user.username, user.password)
      const barResponse = waitForResponse(page, 'GET', `/api/charts/${bar.id}/data`)
      await page.goto(`/charts/${bar.id}`)
      await waitForChartReady(page)
      const result = await browserJson<QueryResultDto>(barResponse, 200)
      expectRegionAmountQueryResult(result, role)
      const out = await download(page, admin, user.id, bar, result)
      expect(out.table.matrix).toEqual([['region', 'amount（求和）'], ...result.rows.map((r) => r.map(String))])
      result.rows.forEach((_, i) => expect(xlsxCell(out.sheet, i + 2, 2).type).toBe('number'))

      const path = chartDataPath(dashboard.id, pivot.id)
      const card = dashboardCard(page, pivot.id)
      const byChannel = dashboardCard(page, source.id)
      await page.goto(`/dashboards/${dashboard.id}`)
      await waitForChartReady(card)
      const filtered = waitForResponse(page, 'POST', path)
      await selectRegion(page, filter.id)
      await browserJson(filtered, 200)
      await waitForChartReady(byChannel)
      const linked = waitForResponse(page, 'POST', path)
      await byChannel.getByRole('button', { name: '线上', exact: true }).click()
      const current = await browserJson<QueryResultDto>(linked, 200)
      const visible = await readPivotTable(card)
      const east = filterFirstRow(EXPECTED.sales_orders.pivots.region_city_channel, EAST)
      expectSamePivot(visible, expectedPivotTable(filterColumn(east, '线上')), role)
      const context = { dashboardId: dashboard.id, dashboardName: dashboard.name, filterIds: [filter.id], crossFilterChartIds: [source.id] }
      checkPivot(await download(page, admin, user.id, pivot, current, context), visible)

      if (role === 'VIEWER') {
        await page.route('**' + path, (route) => route.fulfill({
          status: 504, json: { code: 'QUERY_TIMEOUT', message: '查询超时', requestId: 'qa618-timeout' },
        }), { times: 1 })
        await page.locator(`[data-test="cross-filter-remove-${source.id}"]`).click()
        await expect(card).toContainText('查询超时')
        await expect(page.locator(`[data-test="card-export-${pivot.id}"]`)).toBeDisabled()
        const fresh = waitForResponse(page, 'POST', path)
        await page.locator(`[data-test="card-refresh-${pivot.id}"]`).click()
        const after = await browserJson<QueryResultDto>(fresh, 200)
        const recovered = await readPivotTable(card)
        expectSamePivot(recovered, expectedPivotTable(east), '重试后没有旧联动')
        checkPivot(await download(page, admin, user.id, pivot, after, { ...context, crossFilterChartIds: [] }), recovered)
      }
    } finally {
      await admin.dispose()
    }
  })
}

test('#618 US-54 明细表截断：数字类型、列序、行数与截断提示', async ({ page }) => {
  const admin = await Api.admin()
  try {
    const user = await seedUser(admin, 'VIEWER', 'e2e-det-')
    const ds = await createSyncedSampleDatasource(admin, 'pg', 'e2e-det-')
    const dataset = await createTableDatasetApi(admin, ds.id, ds.schema, 'sales_orders')
    const fields = ['order_id', 'customer_name', 'amount']
    const chart = await createPublicChartApi(admin, '明细-', {
      specVersion: 1, datasetId: dataset.id, chartType: 'TABLE', mode: 'DETAIL', limit: 5, filters: [],
      columns: fields.map((column) => ({ fieldId: fieldId(dataset, column) })),
    })
    await uiLogin(page, user.username, user.password)
    const response = waitForResponse(page, 'GET', `/api/charts/${chart.id}/data`)
    await page.goto(`/charts/${chart.id}`)
    await waitForChartReady(page)
    const result = await browserJson<QueryResultDto>(response, 200)
    expect(result).toMatchObject({ truncated: true, rowCount: 5 })
    const out = await download(page, admin, user.id, chart, result)
    expect(out.table.matrix).toEqual([fields, ...result.rows.map((row) => row.map(String))])
    result.rows.forEach((_, i) => expect(xlsxCell(out.sheet, i + 2, 3).type).toBe('number'))
  } finally {
    await admin.dispose()
  }
})
