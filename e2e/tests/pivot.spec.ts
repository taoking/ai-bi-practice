// 透视表（US-53 / CH-12，CR-006 P-8，#444）：编辑器、图表页、仪表盘三处用真实示例库取数，页面上的每个格子、
// 小计、总计都和 sample-data/expected/expected.json 的 `pivots` 比对，三种数据库各跑一遍。
import { expect, test, type Page } from '@playwright/test'
import { Api, seedUser } from '../support/api'
import {
  addFieldToZone, createSqlDatasetApi, createSyncedSampleDatasource, createTableDatasetApi, formatExpectedNumber,
  sampleTableSqlRef, waitForChartError, waitForChartReady, type ChartDto, type DatasetDto, type QueryResultDto,
} from '../support/chart'
import {
  browserJson, chartDataPath, createDashboardApi, dashboardCard, EAST, regionFilter, selectRegion, waitForResponse,
} from '../support/dashboard'
import { EXPECTED, type SampleDb } from '../support/env'
import {
  CONTINUED, createChartApi, expectedPivotTable, expectSamePivot, fieldId, filterColumn, filterFirstRow, measure,
  NOT_RETURNED, PIVOT_MEASURES, pivotSpec, readPivotTable, SUBTOTAL, TOTAL, type PivotTable,
} from '../support/pivot'
import { queryLog } from '../support/querylog'
import { SEARCH, uiLogin } from '../support/ui'

const DBS = ['pg', 'mysql', 'mariadb'] as const
const SALES = EXPECTED.sales_orders
const CHANNELS = SALES.pivots.region_city_channel
const PRODUCTS = SALES.pivots.product_year_quarter
const PREVIEW = '/api/charts/preview'

async function salesDataset(admin: Api, db: SampleDb): Promise<DatasetDto> {
  const ds = await createSyncedSampleDatasource(admin, db, 'e2e-pivot-')
  return createTableDatasetApi(admin, ds.id, ds.schema, 'sales_orders')
}

async function openAs(page: Page, admin: Api, role: 'EDITOR' | 'VIEWER', path: string): Promise<void> {
  const user = await seedUser(admin, role, 'e2e-pivot-')
  await uiLogin(page, user.username, user.password)
  await page.goto(path)
}

for (const db of DBS) {
  test(`#444 US-53 sample-${db} 编辑器拖出透视表并保存，编辑器和图表页的格子、小计、总计与 expected.json 一致`, async ({ page, browser }) => {
    const admin = await Api.admin()
    const dataset = await salesDataset(admin, db)
    const expected = expectedPivotTable(CHANNELS)

    await openAs(page, admin, 'EDITOR', `/charts/new?datasetId=${dataset.id}`)
    await expect(page.locator('[data-test="editor-dataset"]')).toContainText(dataset.name)
    await page.locator('[data-test="type-PIVOT"]').click()
    for (const column of CHANNELS.row_dimensions) await addFieldToZone(page, column, 'dimensions')
    for (const column of CHANNELS.column_dimensions) await addFieldToZone(page, column, 'series')
    for (const m of PIVOT_MEASURES) await addFieldToZone(page, m.column, 'measures')
    const measures = page.locator('[data-test="zone-measures"] [data-test="zone-item"]')
    await expect(measures).toHaveCount(PIVOT_MEASURES.length)
    const aggregations = PIVOT_MEASURES.map((m) => m.aggregation as string)
    // The preview after the last change; earlier ones may still be on their way.
    const preview = page.waitForResponse((res) =>
      new URL(res.url()).pathname === PREVIEW
      && JSON.stringify(res.request().postDataJSON().spec.measures.map((m: { aggregation: string }) => m.aggregation))
        === JSON.stringify(aggregations))
    await measures.nth(aggregations.indexOf('AVG')).locator('[data-test="aggregation-select"]').click()
    await page.locator('[data-test="agg-AVG"]:visible').click()
    expect((await browserJson<QueryResultDto>(preview, 200)).truncated).toBe(false)
    expectSamePivot(await readPivotTable(page), expected, `${db} 编辑器`)

    const name = `透视表-${dataset.id}`
    await page.locator('input[data-test="chart-name-input"], [data-test="chart-name-input"] input').fill(name)
    const created = waitForResponse(page, 'POST', '/api/charts')
    await page.locator('[data-test="config-panel"] [data-test="save"]').click()
    const chart = await browserJson<ChartDto>(created, 201)
    expect(chart).toMatchObject({ name, chartType: 'PIVOT' })

    // The list, narrowed down by type and name, and from there the chart page.
    await page.goto('/charts')
    await page.locator('[data-test="filter-chart-type"]').click()
    await page.locator('.el-select-dropdown__item:visible').filter({ hasText: /^透视表$/ }).click()
    await page.locator(SEARCH).fill(name)
    const row = page.locator('[data-test="list-table"] .el-table__body tr')
    await expect(row).toHaveCount(1)
    await expect(row.locator('[data-test="chart-type"]')).toHaveText('透视表')
    await row.locator('[data-test="open-view"]').click()
    await expect(page).toHaveURL(new RegExp(`/charts/${chart.id}$`))
    expectSamePivot(await readPivotTable(page), expected, `${db} 图表页（EDITOR）`)

    const viewer = await browser.newContext()
    const viewerPage = await viewer.newPage()
    await openAs(viewerPage, admin, 'VIEWER', `/charts/${chart.id}`)
    expectSamePivot(await readPivotTable(viewerPage), expected, `${db} 图表页（VIEWER）`)
    await viewer.close()
    await admin.dispose()
  })

  test(`#444 US-53 US-64 sample-${db} 仪表盘上的透视表：联动、筛选器过滤后，去重计数和平均值的小计、总计与 expected.json 一致`, async ({ page }) => {
    const admin = await Api.admin()
    const dataset = await salesDataset(admin, db)
    const [region, channel] = ['region', 'channel'].map((column) => ({ fieldId: fieldId(dataset, column) }))
    const source = await createChartApi(admin, '联动来源-', {
      specVersion: 1, datasetId: dataset.id, chartType: 'TABLE', mode: 'AGGREGATE',
      dimensions: [region, channel], measures: [measure(dataset, 'amount', 'SUM')], filters: [], sorts: [],
    })
    const pivot = await createChartApi(admin, '透视表-', pivotSpec(dataset, 'region_city_channel'))
    const filter = regionFilter(dataset)
    const dashboard = await createDashboardApi(admin, [
      { chartId: source.id, x: 0, y: 0, w: 12, h: 4, crossFilter: { fields: [region, channel], excludedChartIds: [] } },
      { chartId: pivot.id, x: 0, y: 4, w: 12, h: 7 },
    ], [filter])
    const path = chartDataPath(dashboard.id, pivot.id)
    const pivotCard = dashboardCard(page, pivot.id)
    /** Does `act`, waits until the pivot table has its new data, and compares it. */
    async function expectAfter(act: () => Promise<void>, expected: PivotTable, context: string): Promise<void> {
      const data = waitForResponse(page, 'POST', path)
      await act()
      await browserJson(data, 200)
      expectSamePivot(await readPivotTable(pivotCard), expected, `${db} ${context}`)
    }
    /** Clicks a value of the source table; "—" is NULL. */
    const clickSource = (text: string) => async () => {
      await waitForChartReady(dashboardCard(page, source.id))
      await dashboardCard(page, source.id).getByRole('button', { name: text, exact: true }).first().click()
    }
    const crossFilterTag = page.locator(`[data-test="cross-filter-tag-${source.id}"]`)
    const all = expectedPivotTable(CHANNELS)

    const user = await seedUser(admin, 'VIEWER', 'e2e-pivot-')
    await uiLogin(page, user.username, user.password)
    await expectAfter(async () => void (await page.goto(`/dashboards/${dashboard.id}`)), all, '打开仪表盘')

    await expectAfter(clickSource(EAST), expectedPivotTable(filterFirstRow(CHANNELS, EAST)), '联动：区域 = 华东')
    await expect(crossFilterTag).toContainText(`region = ${EAST}`)
    await expectAfter(clickSource('—'), expectedPivotTable(filterColumn(CHANNELS, null)), '联动：渠道为空')
    await expectAfter(
      () => page.locator(`[data-test="cross-filter-remove-${source.id}"]`).click(), all, '取消联动')

    await expectAfter(
      () => selectRegion(page, filter.id), expectedPivotTable(filterFirstRow(CHANNELS, EAST)), '筛选器：华东')
    await expectAfter(
      clickSource('—'), expectedPivotTable(filterColumn(filterFirstRow(CHANNELS, EAST), null)), '筛选器华东 + 联动渠道为空')

    // US-64: a pivot table is never a source, not even when its cells are clicked.
    await expect(pivotCard.getByTestId('pivot-table').getByRole('button', { name: EAST })).toHaveCount(0)
    await pivotCard.getByTestId('pivot-row').first().locator('td').first().click()
    await expect(page.locator('[data-test^="cross-filter-tag-"]')).toHaveCount(1)
    await admin.dispose()
  })

  test(`#444 US-53 sample-${db} 行的顺序、分页续行和截断：未取全的行不显示，小计和总计仍按全部数据`, async ({ page }) => {
    const admin = await Api.admin()
    const dataset = await salesDataset(admin, db)
    const { columns, lines } = expectedPivotTable(PRODUCTS)
    const total = lines.at(-1)!
    const body = lines.slice(0, -1)
    const rowAt = (n: number) => body.findIndex((line) => line === body.filter((l) => l.kind === 'row')[n])

    const chart = await createChartApi(admin, '透视表-', pivotSpec(dataset, 'product_year_quarter'))
    await openAs(page, admin, 'VIEWER', `/charts/${chart.id}`)
    // Page 1: rows 1 to 20. The 20th is not the last of its product, so there is no subtotal after it.
    const second = rowAt(20)
    expect(body[second - 1].path[0], 'the page ends inside a group').toBe(body[second].path[0])
    expect(await readPivotTable(page)).toEqual({ columns, lines: [...body.slice(0, second), total] })
    const pagination = page.getByTestId('table-pagination')
    await expect(pagination).toContainText(`共 ${body.filter((l) => l.kind === 'row').length} 条`)
    await pagination.getByRole('button', { name: /下一页|next/i }).click()
    const continued = body.slice(second).map((line) =>
      line.kind === 'row' && line.path[0] === body[second].path[0]
        ? { ...line, path: [line.path[0] + CONTINUED, ...line.path.slice(1)] } : line)
    expect(await readPivotTable(page)).toEqual({ columns, lines: [...continued, total] })

    // 10 combinations: all 8 of the first product and both of the second one's first year. The
    // subtotals of the second product are cut off after 2 columns as well.
    const firstOfSecond = rowAt(3)
    const cut = await createChartApi(admin, '透视表截断-', pivotSpec(dataset, 'product_year_quarter', { limit: 10 }))
    await page.goto(`/charts/${cut.id}`)
    const size = PIVOT_MEASURES.length
    const subtotal = body.find((l) => l.kind === 'subtotal' && l.path[0] === body[firstOfSecond].path[0] + SUBTOTAL)!
    const partial = {
      ...subtotal,
      cells: subtotal.cells.map((cell, i) => (i >= 2 * size && i < 8 * size ? NOT_RETURNED : cell)),
    }
    expect(await readPivotTable(page)).toEqual({ columns, lines: [...body.slice(0, firstOfSecond + 1), partial, total] })
    await expect(page.getByTestId('truncated-notice')).toContainText('只显示前 10 个组合；小计和总计按全部数据计算')

    // 9: the second product's first year is incomplete, so the line is left out.
    const dropped = await createChartApi(admin, '透视表截断-', pivotSpec(dataset, 'product_year_quarter', { limit: 9 }))
    await page.goto(`/charts/${dropped.id}`)
    expect(await readPivotTable(page)).toEqual({ columns, lines: [...body.slice(0, firstOfSecond), total] })
    await expect(page.getByTestId('truncated-notice')).toContainText('只显示前 8 个组合；小计和总计按全部数据计算')

    // 1: not even the first line is complete.
    const none = await createChartApi(admin, '透视表截断-', pivotSpec(dataset, 'product_year_quarter', { limit: 1 }))
    await page.goto(`/charts/${none.id}`)
    await waitForChartError(page)
    await expect(page.getByTestId('chart-error')).toContainText('行数上限太小，一行都没有取全')
    await admin.dispose()
  })
}

test('#444 US-53 总计、小计开关重新取数，每页行数不重新取数；只有最细一级时查看 SQL 只有一条', async ({ page }) => {
  const admin = await Api.admin()
  const dataset = await salesDataset(admin, 'pg')
  const { lines } = expectedPivotTable(PRODUCTS)
  const count = (kind: string) => lines.filter((l) => l.kind === kind).length
  const chart = await createChartApi(admin, '透视表-', pivotSpec(dataset, 'product_year_quarter'))
  const user = await seedUser(admin, 'EDITOR', 'e2e-pivot-')
  // An EDITOR can only edit their own charts: build the same one as theirs.
  const editor = await Api.login(user.username, user.password)
  const own = await createChartApi(editor, '透视表-', chart.spec)
  await uiLogin(page, user.username, user.password)
  await page.goto(`/charts/${own.id}/edit`)
  await waitForChartReady(page)

  let previews = 0
  page.on('request', (r) => { if (new URL(r.url()).pathname === PREVIEW) previews++ })
  const at = (id: string) => page.getByTestId(id)
  // No request within twice the 500 ms the editor waits after a change.
  const noRequest = expect(page.waitForRequest((r) => r.url().endsWith(PREVIEW), { timeout: 1_000 }),
    '改每页行数不取数').rejects.toThrow(/Timeout/)
  await page.locator('[data-test="option-pageSize-50"]').click()
  await expect(at('pivot-row')).toHaveCount(count('row'))
  await expect(at('pivot-subtotal')).toHaveCount(count('subtotal'))
  await noRequest

  const totalHeader = at('pivot-column').filter({ hasText: TOTAL })
  const toggle = async (key: string) => {
    const data = waitForResponse(page, 'POST', PREVIEW)
    await page.locator(`[data-test="option-${key}"] .el-switch`).click()
    await browserJson(data, 200)
    await waitForChartReady(page)
  }
  const corner = at('pivot-total').locator('td').last()
  await expect(corner).toHaveText(lines.at(-1)!.cells.at(-1)!)
  await toggle('showGrandTotal')
  await expect(corner).toHaveText('')
  await expect(totalHeader).toHaveCount(1)
  await toggle('showSubtotals')
  await expect(at('pivot-subtotal')).toHaveCount(0)
  await toggle('showRowTotals')
  await expect(totalHeader).toHaveCount(0)
  await toggle('showColumnTotals')
  await expect(at('pivot-total')).toHaveCount(0)
  await expect(at('pivot-row')).toHaveCount(count('row'))
  // One for each of the four switches, none for the page size before them.
  expect(previews).toBe(4)

  // Without column dimensions nothing but the finest level is left to query.
  await page.locator('[data-test="zone-series"] [data-test="zone-item-remove"]').click()
  await expect(at('pivot-measure')).toHaveCount(PIVOT_MEASURES.length)
  await page.locator('[data-test="view-sql"]').click()
  await expect(page.locator('[data-test="view-sql-statement"]')).toHaveCount(1)
  await expect(page.locator('[data-test="view-sql-statement-title"]')).toHaveCount(0)
  await editor.dispose()
  await admin.dispose()
})

test('#444 US-94 仪表盘上透视表的查看 SQL：每一级一条，都带联动条件，指纹与 query.executed 一致', async ({ page }) => {
  const admin = await Api.admin()
  const dataset = await salesDataset(admin, 'pg')
  const region = { fieldId: fieldId(dataset, 'region') }
  const source = await createChartApi(admin, '联动来源-', {
    specVersion: 1, datasetId: dataset.id, chartType: 'TABLE', mode: 'AGGREGATE',
    dimensions: [region], measures: [measure(dataset, 'amount', 'SUM')], filters: [], sorts: [],
  })
  const pivot = await createChartApi(admin, '透视表-', pivotSpec(dataset, 'region_city_channel'))
  const dashboard = await createDashboardApi(admin, [
    { chartId: source.id, x: 0, y: 0, w: 12, h: 4, crossFilter: { fields: [region], excludedChartIds: [] } },
    { chartId: pivot.id, x: 0, y: 4, w: 12, h: 6 },
  ], [])
  await openAs(page, admin, 'EDITOR', `/dashboards/${dashboard.id}`)
  await waitForChartReady(dashboardCard(page, pivot.id))
  await waitForChartReady(dashboardCard(page, source.id))
  const data = waitForResponse(page, 'POST', chartDataPath(dashboard.id, pivot.id))
  await dashboardCard(page, source.id).getByRole('button', { name: EAST, exact: true }).click()
  await browserJson(data, 200)
  await waitForChartReady(dashboardCard(page, pivot.id))

  await page.locator(`[data-test="card-view-sql-${pivot.id}"]`).click()
  const statements = page.locator('[data-test="view-sql-statement"]')
  await expect(page.locator('[data-test="view-sql-statement-title"]')).toHaveText([
    '最细一级（格子）', '列总计（也用来确定有哪些列）', '行总计', '小计（按前 1 个行维度，分列）',
    '小计的行总计（按前 1 个行维度）', '右下角总计',
  ])
  const fingerprints: string[] = []
  for (const statement of await statements.all()) {
    await expect(statement.locator('[data-test="view-sql-param"]')).toHaveCount(1)
    await expect(statement.locator('[data-test="view-sql-param"]')).toContainText(EAST)
    fingerprints.push((await statement.locator('[data-test="view-sql-sha256"] code').textContent())!)
  }
  const executed = queryLog('query.executed', { chartId: pivot.id }).at(-1)!
  expect(executed.statementCount).toBe(String(fingerprints.length))
  expect([executed.sqlSha256, ...executed.extraSqlSha256.split(',')]).toEqual(fingerprints)
  await admin.dispose()
})

test('#444 US-53 2 行高的卡片放 2 个列维度的透视表：能看到明细行，能滚动到总计行；高的卡片总计行固定', async ({ page }) => {
  const admin = await Api.admin()
  const dataset = await salesDataset(admin, 'pg')
  const pivot = await createChartApi(admin, '透视表-', pivotSpec(dataset, 'region_city_channel', {
    series: [{ fieldId: fieldId(dataset, 'channel') }, { fieldId: fieldId(dataset, 'is_paid') }],
  }))
  for (const [h, fixed] of [[2, false], [4, true]] as const) {
    const dashboard = await createDashboardApi(admin, [{ chartId: pivot.id, x: 0, y: 0, w: 6, h }], [])
    if (h === 2) await openAs(page, admin, 'VIEWER', `/dashboards/${dashboard.id}`)
    else await page.goto(`/dashboards/${dashboard.id}`)
    const card = dashboardCard(page, pivot.id)
    await waitForChartReady(card)
    const total = card.getByTestId('pivot-total')
    // The rows are wider than the card: look at their first cells.
    for (const n of [0, 1]) await expect(card.getByTestId('pivot-row').nth(n).locator('td').first()).toBeInViewport({ ratio: 1 })
    if (fixed) await expect(total).toBeInViewport({ ratio: 0.1 })
    else await expect(total).not.toBeInViewport()
    await card.getByTestId('pivot-scroller').hover()
    await page.mouse.wheel(0, 5000)
    await expect(total).toBeInViewport({ ratio: 0.1 })
    if (fixed) await expect(card.locator('thead')).toBeInViewport({ ratio: 0.1 })
    else await expect(card.locator('thead')).not.toBeInViewport()
  }
  await admin.dispose()
})

for (const db of DBS) {
  test(`#444 US-53 sample-${db} 画不成透视表时查看者看到的提示：超过 200 列、超过 256 个字符的长文本`, async ({ page }) => {
    const admin = await Api.admin()
    const dataset = await salesDataset(admin, db)
    const wide = await createChartApi(admin, '透视表列太多-', pivotSpec(dataset, 'region_city_channel', {
      series: [{ fieldId: fieldId(dataset, 'order_date'), timeGrain: 'DAY' }],
    }))
    await openAs(page, admin, 'VIEWER', `/charts/${wide.id}`)
    await waitForChartError(page)
    await expect(page.getByTestId('chart-error'))
      .toContainText('透视表的列超过 200 列，请把列维度移到行上，或缩小筛选范围')

    // One group has a text of 257 characters; the text itself must not matter on PostgreSQL.
    const memo = await createSqlDatasetApi(admin, dataset.datasourceId,
      `SELECT CASE WHEN region = '${EAST}' THEN REPEAT('长', 257) ELSE region END AS region, city, channel, `
      + `order_date, quantity, amount FROM ${sampleTableSqlRef(db, 'sales_orders')}`)
    const long = await createChartApi(admin, '透视表长文本-', pivotSpec(memo, 'region_city_channel'))
    await page.goto(`/charts/${long.id}`)
    if (db === 'pg') {
      const { columns, lines } = expectedPivotTable(CHANNELS)
      const renamed = lines.map((l) => ({ ...l, path: l.path.map((p) => p.replace(EAST, '长'.repeat(257))) }))
      expectSamePivot(await readPivotTable(page), { columns, lines: renamed }, 'pg 长文本')
    } else {
      await waitForChartError(page)
      await expect(page.getByTestId('chart-error')).toContainText(
        '维度里有超过 256 个字符的长文本，数据库无法可靠地区分和排序，不能画成透视表。请换用较短的字段做维度，或把这类值筛选掉')
    }
    await admin.dispose()
  })
}

for (const db of ['mysql', 'mariadb'] as const) {
  test(`#444 US-53 sample-${db} 只差大小写的值是同一组，去重计数和平均值的小计仍对得上`, async ({ page }) => {
    const admin = await Api.admin()
    const { datasourceId } = await salesDataset(admin, db)
    const mixed = await createSqlDatasetApi(admin, datasourceId,
      `SELECT CASE WHEN MOD(order_id, 2) = 0 THEN 'Shop' ELSE 'SHOP' END AS region, region AS city, channel, `
      + `order_date, quantity, amount FROM ${sampleTableSqlRef(db, 'sales_orders')}`)
    const chart = await createChartApi(admin, '透视表大小写-', pivotSpec(mixed, 'region_city_channel', { series: [] }))
    await openAs(page, admin, 'VIEWER', `/charts/${chart.id}`)
    const { columns, lines } = await readPivotTable(page)
    expect(columns).toEqual(PIVOT_MEASURES.map((m) => [m.header]))
    const shop = lines[0].path[0]
    expect(['Shop', 'SHOP']).toContain(shop)
    // The only group holds all orders, so every line is one of the region level or the grand total.
    const { lines: known } = expectedPivotTable(CHANNELS)
    const rowTotals = (cells: string[]) => cells.slice(-PIVOT_MEASURES.length)
    const total = rowTotals(known.at(-1)!.cells)
    const byName = (a: { path: string[] }, b: { path: string[] }) => (a.path.join() < b.path.join() ? -1 : 1)
    expect(lines.slice(0, -2).sort(byName)).toEqual(known.filter((l) => l.kind === 'subtotal')
      .map((l) => ({ kind: 'row', path: [shop, l.path[0].replace(SUBTOTAL, '')], cells: rowTotals(l.cells) }))
      .sort(byName))
    expect(lines.slice(-2)).toEqual([
      { kind: 'subtotal', path: [shop + SUBTOTAL], cells: total },
      { kind: 'total', path: [TOTAL], cells: total },
    ])
    await admin.dispose()
  })
}

/** The largest tables: 3 row and 2 column dimensions, 5 measures, everything on: 8 statements. */
function eightStatements(dataset: DatasetDto, dimensions: unknown[], series: unknown[]): Record<string, unknown> {
  return {
    specVersion: 1, datasetId: dataset.id, chartType: 'PIVOT', dimensions, series,
    measures: [
      measure(dataset, 'amount', 'SUM'), measure(dataset, 'quantity', 'SUM'), measure(dataset, 'order_id', 'COUNT'),
      measure(dataset, 'customer_name', 'COUNT_DISTINCT'), measure(dataset, 'amount', 'AVG'),
    ],
    filters: [], sorts: [], options: { pageSize: 100 },
  }
}

const SAMPLES = Number(process.env.E2E_PIVOT_SAMPLES ?? 3)
const WARM_UPS = 3

for (const db of DBS) {
  test(`#444 US-53 PRD §12.1 sample-${db} 8 条查询的透视表：两级小计和总计正确，记录含页面的耗时`, async ({ page }, testInfo) => {
    test.setTimeout(90_000 + 2 * (SAMPLES + WARM_UPS) * 10_000)
    const admin = await Api.admin()
    const dataset = await salesDataset(admin, db)
    const f = (column: string, timeGrain?: string) => ({ fieldId: fieldId(dataset, column), ...(timeGrain ? { timeGrain } : {}) })
    const charts = {
      '区域、城市、商品 × 季度、渠道': await createChartApi(admin, '透视表8条-', eightStatements(
        dataset, [f('region'), f('city'), f('product_code')], [f('order_date', 'QUARTER'), f('channel')])),
      '日、城市、商品 × 区域、渠道（截断到 10000 个组合）': await createChartApi(admin, '透视表8条-', eightStatements(
        dataset, [f('order_date', 'DAY'), f('city'), f('product_code')], [f('region'), f('channel')])),
    }
    const [main] = Object.values(charts)
    await openAs(page, admin, 'VIEWER', `/charts/${main.id}`)

    // Subtotals of both levels, over all pages: the row total columns of each region and city.
    const all: PivotTable['lines'] = []
    const next = page.getByTestId('table-pagination').getByRole('button', { name: /下一页|next/i })
    for (;;) {
      const { lines } = await readPivotTable(page)
      all.push(...lines.filter((l) => l.kind === 'subtotal'))
      if (await next.isDisabled()) {
        all.push(lines.at(-1)!)
        break
      }
      await next.click()
    }
    const shown = (path: string) => {
      const found = all.filter((l) => l.path.map((p) => p.replace(CONTINUED, '')).join('/') === path)
      expect(found, path).toHaveLength(1)
      const [amount, quantity, orders, , average] = found[0].cells.slice(-5)
      return { amount, quantity, orders, average }
    }
    const summary = (r: { amount: string; quantity: number; orders: number; avg_amount: string }) => ({
      amount: formatExpectedNumber(Number(r.amount)), quantity: String(r.quantity), orders: String(r.orders),
      average: formatExpectedNumber(Number(r.avg_amount)),
    })
    expect(shown(TOTAL)).toEqual(summary(SALES.totals))
    for (const r of SALES.by_region) expect(shown(r.region + SUBTOTAL), r.region).toEqual(summary(r))
    const cities = CHANNELS.levels.find((l) => l.row_dimensions === 2 && !l.by_columns)!.rows
    expect(all).toHaveLength(cities.length + SALES.by_region.length + 1)
    for (const [region, city, amount] of cities) {
      expect(shown(`${region}/${city ?? '—'}${SUBTOTAL}`).amount).toBe(formatExpectedNumber(Number(amount)))
    }

    for (const [name, chart] of Object.entries(charts)) {
      // From opening the page to the table drawn, and the request for the data alone.
      const samples = { page: [] as number[], request: [] as number[] }
      for (let run = -WARM_UPS; run < SAMPLES; run++) {
        const finished = page.waitForEvent('requestfinished', (r) => r.url().endsWith(`/api/charts/${chart.id}/data`))
        const started = performance.now()
        await page.goto(`/charts/${chart.id}`, { waitUntil: 'commit' })
        await page.locator('[data-testid="chart-container"][data-render-state="ready"]').waitFor()
        const elapsed = performance.now() - started
        const request = await finished
        expect((await request.response())!.status()).toBe(200)
        if (run < 0) continue
        samples.page.push(elapsed)
        samples.request.push(request.timing().responseEnd)
      }
      expect(queryLog('query.executed', { chartId: chart.id }).at(-1)!.statementCount).toBe('8')
      const at = (values: number[], q: number) =>
        Math.round([...values].sort((a, b) => a - b)[Math.ceil(values.length * q) - 1])
      const text = Object.entries(samples)
        .map(([what, v]) => `${what} p50=${at(v, 0.5)} p95=${at(v, 0.95)} max=${at(v, 1)}`).join(' | ')
      const line = `PIVOT-TIMING ${db} | ${name} | n=${SAMPLES} | ${text}（ms）`
      console.log(line)
      testInfo.annotations.push({ type: 'timing', description: line })
      // With the few samples of a normal run the numbers are only recorded (PRD §12.1).
      if (process.env.E2E_PIVOT_SAMPLES) expect(at(samples.page, 0.95), line).toBeLessThan(2_000)
    }
    await admin.dispose()
  })
}
