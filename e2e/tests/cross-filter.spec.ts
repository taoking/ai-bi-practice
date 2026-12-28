// 图表联动（US-64 / DB-06，CR-006 L-5，#445）：真实后端和示例库，点画布上的柱、折线、饼和汇总表单元格，
// 其他图表的数值和 sample-data/expected/expected.json 比对；所有者配置、停用与恢复、越权。
import { expect, test, type Browser, type Page } from '@playwright/test'
import { Api, expectError, seedUser, type Role } from '../support/api'
import {
  createSqlDatasetApi, createSyncedSampleDatasource, createTableDatasetApi, expectBarChartRenderedRegions,
  formatExpectedNumber, sampleTableSqlRef, waitForChartReady, type DatasetDto,
} from '../support/chart'
import {
  amountSpec, clickSpot, colorAt, dimension, expectedAmount, expectedLines, expectKpi, expectTable, findBars,
  findCategory, findMarks, findOnLine, findSlice, LinkedDashboard, readTable, seriesAt, TOTAL_AMOUNT, updateChartSpec, updateSql, type Selection,
} from '../support/crossFilter'
import {
  browserJson, chartDataPath, createPublicDashboardApi, DASHBOARDS, dashboardWrite, EAST, getDashboard, gridItem, readGridItem,
  regionFilter, selectRegion, updateDashboard, waitForResponse,
  type DashboardDto, type DashboardQueryResult, type LayoutItem,
} from '../support/dashboard'
import { EXPECTED, type SampleDb } from '../support/env'
import { createPublicChartApi, fieldId, measure, pivotSpec } from '../support/pivot'
import { uiLogin } from '../support/ui'

const DBS = ['pg', 'mysql', 'mariadb'] as const
const SALES = EXPECTED.sales_orders
const CHANNELS = 'region_city_channel'
const PRODUCTS = 'product_year_quarter'
const ONLINE = '线上'
const tag = (page: Page, name: string) => page.locator(`[data-test="${name}"]`)

async function salesDataset(admin: Api, db: SampleDb, timezone?: string): Promise<DatasetDto> {
  const ds = await createSyncedSampleDatasource(admin, db, 'e2e-link-', timezone)
  return createTableDatasetApi(admin, ds.id, ds.schema, 'sales_orders')
}

async function loginAs(page: Page, admin: Api, role: Role) {
  const user = await seedUser(admin, role, 'e2e-link-')
  await uiLogin(page, user.username, user.password)
  return user
}

/** A second person with a browser of their own. */
async function newPageAs(browser: Browser, admin: Api, role: Role): Promise<Page> {
  const context = await browser.newContext({ viewport: { width: 1280, height: 800 } })
  const page = await context.newPage()
  await loginAs(page, admin, role)
  return page
}

for (const [db, kind] of [
  ['pg', '单表数据集'], ['mysql', '单表数据集'], ['mariadb', '单表数据集'], ['pg', 'SQL 数据集'], ['mariadb', 'SQL 数据集'],
] as const) {
  test(`#445 US-64 sample-${db} ${kind}：VIEWER 点画布上的柱、折线、饼，其他图表只剩这部分，再点一次或点叉取消`, async ({ page }) => {
    test.setTimeout(150_000)
    const admin = await Api.admin()
    let dataset = await salesDataset(admin, db)
    if (kind === 'SQL 数据集') {
      dataset = await createSqlDatasetApi(admin, dataset.datasourceId,
        `SELECT region, channel, order_time, product_code, amount FROM ${sampleTableSqlRef(db, 'sales_orders')}`)
    }
    const [region, channel] = ['region', 'channel'].map((column) => dimension(dataset, column))
    const quarter = dimension(dataset, ['order_time', 'QUARTER'])
    const bar = await createPublicChartApi(admin, '各区域-', amountSpec(dataset, 'BAR', ['region']))
    const grouped = await createPublicChartApi(admin, '各区域分渠道-', amountSpec(dataset, 'BAR', ['region'], { series: [channel] }))
    // Without points there is only the line between them to click (CR-006 §3.7).
    const line = await createPublicChartApi(admin, '各季度-',
      amountSpec(dataset, 'LINE', [['order_time', 'QUARTER']], { series: [], options: { showPoints: false } }))
    const pie = await createPublicChartApi(admin, '各渠道-', amountSpec(dataset, 'PIE', ['channel']))
    const kpi = await createPublicChartApi(admin, '合计-', amountSpec(dataset, 'KPI', []))
    const cells = await createPublicChartApi(admin, '区域和渠道-', amountSpec(dataset, 'TABLE', ['region', 'channel']))
    const products = await createPublicChartApi(admin, '各商品-', amountSpec(dataset, 'TABLE', ['product_code']))
    const sources = [bar, grouped, line, pie].map((c) => c.id)
    const not = (own: number, other: number) => [...sources.filter((id) => id !== own), other]
    const dashboard = await createPublicDashboardApi(admin, [
      { chartId: kpi.id, x: 0, y: 0, w: 12, h: 2 },
      { chartId: bar.id, x: 0, y: 2, w: 6, h: 4, crossFilter: { fields: [region], excludedChartIds: not(bar.id, products.id) } },
      { chartId: line.id, x: 6, y: 2, w: 6, h: 4, crossFilter: { fields: [quarter], excludedChartIds: not(line.id, cells.id) } },
      { chartId: grouped.id, x: 0, y: 6, w: 6, h: 4, crossFilter: { fields: [region, channel], excludedChartIds: not(grouped.id, products.id) } },
      { chartId: pie.id, x: 6, y: 6, w: 6, h: 4, crossFilter: { fields: [channel], excludedChartIds: not(pie.id, products.id) } },
      { chartId: cells.id, x: 0, y: 10, w: 6, h: 4 },
      { chartId: products.id, x: 6, y: 10, w: 6, h: 4 },
    ], [])
    await loginAs(page, admin, 'VIEWER')
    const linked = new LinkedDashboard(page, dashboard.id)
    await linked.open([...sources, kpi.id, cells.id, products.id])
    const context = `sample-${db} ${kind}`
    const from = (chart: { id: number }, ...selections: Selection[]) => ({ sourceChartId: chart.id, selections })
    const all = { cells: expectedLines(CHANNELS, 1, true), products: expectedLines(PRODUCTS, 1, false) }
    await expectKpi(linked.card(kpi.id), TOTAL_AMOUNT, `${context} 点击前`)
    await expectTable(linked.card(cells.id), all.cells, `${context} 点击前`)

    // Bars: one, then another, then the same again. The clicked chart keeps all its bars.
    const barCard = linked.card(bar.id)
    const [east] = await findBars(barCard, EAST)
    const [north] = await findBars(barCard, '华北')
    // Polled: a bar keeps the colour of the mouse over it for a moment.
    const sameColor = async () => String(await colorAt(page, barCard, north)) === String(await colorAt(page, barCard, east))
    await expect.poll(sameColor, '点击前颜色相同').toBe(true)
    const plain = await colorAt(page, barCard, east)
    for (const [spot, other, name] of [[east, north, EAST], [north, east, '华北']] as const) {
      await linked.expectRefetch(() => clickSpot(barCard, spot), [kpi.id, cells.id],
        [from(bar, { ...region, value: name })], `${context} 柱 ${name}`)
      await expect(linked.tag(bar.id)).toContainText(`region = ${name}（来自：${bar.name}）`)
      await expect(linked.tags()).toHaveCount(1)
      await expectKpi(linked.card(kpi.id), expectedAmount(CHANNELS, 1, false, [name]), `${context} 柱 ${name}`)
      await expectTable(linked.card(cells.id), expectedLines(CHANNELS, 1, true, [name]), `${context} 柱 ${name}`)
      await expect.poll(() => colorAt(page, barCard, spot), `${name} 高亮`).toEqual(plain)
      await expect.poll(() => colorAt(page, barCard, other), `${name} 以外变淡`).not.toEqual(plain)
    }
    // The helper reads the bars in the order it sees their tooltips: leave the last one on the first bar.
    await findBars(barCard, EAST)
    await expectBarChartRenderedRegions(page, `${context} 来源图不过滤`, undefined, barCard)
    await linked.expectRefetch(() => clickSpot(barCard, north), [kpi.id, cells.id], [], `${context} 再点一次取消`)
    await expect(linked.tags()).toHaveCount(0)
    await expect.poll(() => colorAt(page, barCard, east), '取消后不再变淡').toEqual(plain)
    await expectKpi(linked.card(kpi.id), TOTAL_AMOUNT, `${context} 取消后`)

    // The bars of a series: the X value and the series value. Which series a bar belongs to is read
    // from the picture, before anything is selected.
    const groupedCard = linked.card(grouped.id)
    const bars = []
    for (const at of await findBars(groupedCard, EAST)) bars.push({ at, ...(await seriesAt(page, groupedCard, at)) })
    expect(bars.map((b) => [EAST, b.name, b.value].join()).sort(), `${context} 各系列的柱`)
      .toEqual(expectedLines(CHANNELS, 1, true, [EAST]).map((cells) => cells.join()).sort())
    for (const { at, name } of bars) {
      const series = name === '—' ? null : name
      await linked.expectRefetch(() => clickSpot(groupedCard, at), [kpi.id, cells.id],
        [from(grouped, { ...region, value: EAST }, { ...channel, value: series })], `${context} 柱和系列 ${name}`)
      await expectKpi(linked.card(kpi.id), expectedAmount(CHANNELS, 1, true, [EAST, series]), `${context} 柱和系列 ${name}`)
      await expectTable(linked.card(cells.id), expectedLines(CHANNELS, 1, true, [EAST, series]), `${context} 柱和系列 ${name}`)
    }
    await linked.expectRefetch(() => linked.removeTag(grouped.id), [kpi.id, cells.id], [], `${context} 点叉取消`)

    // The line beside a point: the nearest quarter. Its last order is at 23:59:59 on the last day.
    const spot = await findOnLine(linked.card(line.id), '2025 Q4')
    await linked.expectRefetch(() => clickSpot(linked.card(line.id), spot), [kpi.id, products.id],
      [from(line, { ...quarter, value: '2025-10-01' })], `${context} 折线`)
    await expect(linked.tag(line.id)).toContainText('order_time = 2025 Q4')
    await expectKpi(linked.card(kpi.id), expectedAmount(PRODUCTS, 0, true, ['2025-10-01']), `${context} 折线`)
    await expectTable(linked.card(products.id), expectedLines(PRODUCTS, 1, true, [undefined, '2025-10-01'])
      .map(([product, , amount]) => [product, amount]), `${context} 折线`)
    await linked.expectRefetch(() => linked.removeTag(line.id), [kpi.id, products.id], [], `${context} 取消折线`)

    // The slice of NULL, together with a bar.
    const slice = await findSlice(linked.card(pie.id), '—')
    const isNull = from(pie, { ...channel, value: null })
    await linked.expectRefetch(() => clickSpot(linked.card(pie.id), slice), [kpi.id, cells.id], [isNull], `${context} 饼：空值`)
    await expect(linked.tag(pie.id)).toContainText('channel 为空')
    await expectKpi(linked.card(kpi.id), expectedAmount(CHANNELS, 0, true, [null]), `${context} 饼：空值`)
    await expectTable(linked.card(cells.id), expectedLines(CHANNELS, 1, true, [undefined, null]), `${context} 饼：空值`)
    const [again] = await findBars(barCard, EAST)
    await linked.expectRefetch(() => clickSpot(barCard, again), [kpi.id, cells.id],
      [isNull, from(bar, { ...region, value: EAST })], `${context} 饼和柱`)
    await expectKpi(linked.card(kpi.id), expectedAmount(CHANNELS, 1, true, [EAST, null]), `${context} 饼和柱`)
    await expectTable(linked.card(cells.id), expectedLines(CHANNELS, 1, true, [EAST, null]), `${context} 饼和柱`)
    await expectTable(linked.card(products.id), all.products, `${context} 被排除的图不变`)
    linked.expectNoRequests(context)
    await admin.dispose()
  })
}

for (const db of DBS) {
  test(`#445 US-64 sample-${db} 点汇总表单元格：带时区的月份、空值、布尔值、含特殊字符的文本，数值与 expected.json 一致`, async ({ page }) => {
    const admin = await Api.admin()
    const dataset = await salesDataset(admin, db, 'Asia/Shanghai')
    const f = (column: string | [string, string]) => dimension(dataset, column)
    const table = (prefix: string, columns: (string | [string, string])[], extra = {}) =>
      createPublicChartApi(admin, prefix, amountSpec(dataset, 'TABLE', columns, extra))
    const months = await table('付款月份-', [['paid_at', 'MONTH']], { options: { pageSize: 50 } })
    const paid = await table('是否付款-', ['is_paid'])
    const channels = await table('各渠道-', ['channel'])
    const names = await table('各商品-', ['product_code', 'product_name'])
    const totals = await table('合计-', [], {
      measures: [measure(dataset, 'order_id', 'COUNT'), measure(dataset, 'quantity', 'SUM'), measure(dataset, 'amount', 'SUM')],
    })
    const sources = { [months.id]: [f(['paid_at', 'MONTH'])], [paid.id]: [f('is_paid')], [channels.id]: [f('channel')],
      [names.id]: [f('product_code'), f('product_name')] }
    const ids = Object.keys(sources).map(Number)
    const dashboard = await createPublicDashboardApi(admin, [
      { chartId: totals.id, x: 0, y: 0, w: 12, h: 3 },
      ...ids.map((chartId, i): LayoutItem => ({
        chartId, x: (i % 2) * 6, y: 3 + Math.floor(i / 2) * 4, w: 6, h: 4,
        crossFilter: { fields: sources[chartId], excludedChartIds: ids.filter((id) => id !== chartId) },
      })),
    ], [])
    await loginAs(page, admin, 'VIEWER')
    const linked = new LinkedDashboard(page, dashboard.id)
    await linked.open([totals.id, ...ids])
    const click = async (chartId: number, text: string, selections: Selection[], context: string) => {
      const cell = linked.cell(chartId, text)
      await linked.expectRefetch(() => cell.click(), [totals.id], [{ sourceChartId: chartId, selections }], `${db} ${context}`)
      await expect(cell).toHaveAttribute('aria-pressed', 'true')
    }
    const line = (r: { orders: number; quantity: number; amount: string }) =>
      [String(r.orders), String(r.quantity), formatExpectedNumber(Number(r.amount))]
    const expectTotals = (expected: string[], context: string) =>
      expectTable(linked.card(totals.id), [expected], `${db} ${context}`)
    await expectTotals(line(SALES.totals), '点击前')

    // Orders paid on 2026-01-01 in Shanghai were paid on 2025-12-31 in UTC.
    const january = SALES.paid_at.by_month['Asia/Shanghai'].find((m) => m.month === '2026-01-01')!
    await click(months.id, '2026-01', [{ ...f(['paid_at', 'MONTH']), value: january.month }], '付款月份')
    await expectTotals(line(january), '付款月份')
    await click(months.id, '—', [{ ...f(['paid_at', 'MONTH']), value: null }], '没有付款时间')
    await expect(linked.tag(months.id)).toContainText('paid_at 为空')
    expect((await readTable(linked.card(totals.id)))[0][0]).toBe(String(SALES.null_counts.paid_at))
    await linked.expectRefetch(() => linked.cell(months.id, '—').click(), [totals.id], [], `${db} 再点一次取消`)
    await expect(linked.card(months.id).locator('[aria-pressed="true"]')).toHaveCount(0)
    await expectTotals(line(SALES.totals), '取消后')

    const unpaid = { sourceChartId: paid.id, selections: [{ ...f('is_paid'), value: false }] }
    await click(paid.id, '否', unpaid.selections, '未付款')
    await linked.expectRefetch(() => linked.cell(channels.id, ONLINE).click(), [totals.id],
      [unpaid, { sourceChartId: channels.id, selections: [{ ...f('channel'), value: ONLINE }] }], `${db} 未付款且线上`)
    expect((await readTable(linked.card(totals.id)))[0][2]).toBe(
      expectedAmount('region_city_year_by_paid_channel', 0, true, [false, ONLINE]))
    for (const id of [paid.id, channels.id]) await linked.removeTag(id)
    await expectTotals(line(SALES.totals), '取消后')
    linked.forgetRequests()

    // Names with quotes, %, _ and \: only the column that is clicked becomes a condition.
    const rows = (await readTable(linked.card(names.id))).map(([code, name]) => ({ code, name }))
    expect(rows.map((r) => r.code).sort()).toEqual(SALES.by_product.map((p) => p.product_code).sort())
    for (const { code, name } of rows) {
      const row = linked.card(names.id).locator('.el-table__body tr').filter({ hasText: code })
      await linked.expectRefetch(() => row.getByRole('button').nth(1).click(), [totals.id],
        [{ sourceChartId: names.id, selections: [{ ...f('product_name'), value: name }] }], `${db} ${name}`)
      await expectTotals(line(SALES.by_product.find((p) => p.product_code === code)!), name)
    }
    await admin.dispose()
  })
}

/** Makes a card one column narrower with the mouse. */
async function narrow(page: Page, chartId: number): Promise<void> {
  const before = await readGridItem(page, chartId)
  const column = (await page.getByTestId('dashboard-grid').boundingBox())!.width / 12
  const handle = gridItem(page, chartId).locator('.ui-resizable-e')
  await gridItem(page, chartId).scrollIntoViewIfNeeded()
  await handle.hover()
  const box = (await handle.boundingBox())!
  const [x, y] = [box.x + box.width / 2, box.y + box.height / 2]
  await page.mouse.move(x, y)
  await page.mouse.down()
  await page.mouse.move(x - column, y, { steps: 10 })
  await page.mouse.up()
  await expect(gridItem(page, chartId)).toHaveAttribute('data-w', String(before.w - 1))
}

async function save(page: Page, id: number): Promise<DashboardDto> {
  const saved = waitForResponse(page, 'PUT', `${DASHBOARDS}/${id}`)
  await tag(page, 'save-dashboard').click()
  const dashboard = await browserJson<DashboardDto>(saved, 200)
  await expect(page.getByTestId('dashboard-grid')).toHaveAttribute('data-editable', 'false')
  return dashboard
}

test('#445 US-64 所有者开关联动、排除图表；只改布局不丢；图表改维度后停用，按当前维度重新开启或改回原样后恢复', async ({ page, browser }) => {
  test.setTimeout(180_000)
  const admin = await Api.admin()
  const dataset = await salesDataset(admin, 'pg')
  const owner = await seedUser(admin, 'EDITOR', 'e2e-link-')
  const ownerApi = await Api.login(owner.username, owner.password)
  const byRegion = amountSpec(dataset, 'TABLE', ['region'])
  const byCity = amountSpec(dataset, 'TABLE', ['city'])
  // The source belongs to somebody else: the dashboard's owner does not decide about its dimensions.
  const source = await createPublicChartApi(admin, '来源-', byRegion)
  const kpi = await createPublicChartApi(ownerApi, '合计-', amountSpec(dataset, 'KPI', []))
  const excluded = await createPublicChartApi(ownerApi, '不受影响-', amountSpec(dataset, 'KPI', []))
  const detail = await createPublicChartApi(ownerApi, '明细-', {
    specVersion: 1, datasetId: dataset.id, chartType: 'TABLE', mode: 'DETAIL', limit: 5, filters: [],
    columns: [{ fieldId: fieldId(dataset, 'region') }],
  })
  const pivot = await createPublicChartApi(ownerApi, '透视表-', pivotSpec(dataset, CHANNELS))
  const dashboard = await createPublicDashboardApi(ownerApi, [
    { chartId: source.id, x: 0, y: 0, w: 6, h: 4 },
    { chartId: kpi.id, x: 6, y: 0, w: 3, h: 4 },
    { chartId: excluded.id, x: 9, y: 0, w: 3, h: 4 },
    { chartId: detail.id, x: 0, y: 4, w: 6, h: 4 },
    { chartId: pivot.id, x: 6, y: 4, w: 6, h: 4 },
  ], [])
  const charts = [source, kpi, excluded, detail, pivot].map((c) => c.id)
  // Only the total and the detail table are left as targets.
  const targets = [kpi.id, detail.id]
  const region = { fieldId: fieldId(dataset, 'region') }
  const city = { fieldId: fieldId(dataset, 'city') }
  const sourceItem = (d: DashboardDto) => d.layout.find((item) => item.chartId === source.id)!
  const savedAs = (field: { fieldId: number }, stale: boolean) => expect.objectContaining({
    fields: [expect.objectContaining(field)], excludedChartIds: [excluded.id, pivot.id], stale,
  })
  const amount = (depth: number, match: string[]) => expectedLines(CHANNELS, depth, false, [...match]).at(0)!.at(-1)!
  const shanghai = expectedAmount(CHANNELS, 2, false, [EAST, '上海'])

  await uiLogin(page, owner.username, owner.password)
  const linked = new LinkedDashboard(page, dashboard.id)
  await linked.open(charts, '?mode=edit')
  const button = (id: number) => tag(page, `card-cross-filter-${id}`)
  const toggle = tag(page, 'cross-filter-switch')
  const closeDialog = async () => {
    await tag(page, 'cross-filter-close').click()
    await expect(tag(page, 'cross-filter-dialog')).toBeHidden()
  }

  // Off for every chart at first; what cannot be a source says why.
  for (const [id, reason] of [
    [kpi.id, '指标卡不能作为联动的来源'], [pivot.id, '透视表不能作为联动的来源'],
    [detail.id, '图表没有维度（例如明细表的明细模式），不能作为联动的来源'],
  ] as const) {
    await expect(button(id)).toHaveText('联动')
    await button(id).click()
    await expect(toggle.locator('input')).toBeDisabled()
    await expect(tag(page, 'cross-filter-unavailable')).toHaveText(reason)
    await closeDialog()
  }
  await button(source.id).click()
  await expect(tag(page, 'cross-filter-fields')).toHaveText('开启后，查看者能按这些字段过滤其他图表：region')
  await toggle.click()
  await expect(tag(page, 'cross-filter-fields')).toHaveText('查看者能按这些字段过滤其他图表：region')
  for (const id of charts.slice(1)) await expect(tag(page, `cross-filter-target-${id}`).locator('input')).toBeChecked()
  for (const id of [excluded.id, pivot.id]) await tag(page, `cross-filter-target-${id}`).click()
  await closeDialog()
  await expect(button(source.id)).toHaveText('联动：开')
  expect(sourceItem(await save(page, dashboard.id)).crossFilter).toEqual(savedAs(region, false))

  const selectEast = (l: LinkedDashboard, context: string) => l.expectRefetch(() => l.cell(source.id, EAST).click(), targets,
    [{ sourceChartId: source.id, selections: [{ ...region, value: EAST }] }], context)
  await linked.open(charts)
  await selectEast(linked, '所有者点击')
  await expectKpi(linked.card(kpi.id), amount(1, [EAST]), '所有者点击')
  await expectKpi(linked.card(excluded.id), TOTAL_AMOUNT, '被排除的图')
  expect(new Set((await readTable(linked.card(detail.id))).flat())).toEqual(new Set([EAST]))

  // Edit mode: nothing is filtered and nothing can be clicked; the selection is back afterwards.
  await linked.expectRefetch(() => tag(page, 'enter-edit').click(), targets, [], '进入编辑')
  await expect(tag(page, 'cross-filter-bar')).toHaveCount(0)
  await expect(linked.card(source.id).getByRole('button', { name: EAST })).toHaveCount(0)
  await expectKpi(linked.card(kpi.id), TOTAL_AMOUNT, '编辑模式')
  await linked.expectRefetch(() => tag(page, 'exit-edit').click(), targets,
    [{ sourceChartId: source.id, selections: [{ ...region, value: EAST }] }], '退出编辑')
  await expectKpi(linked.card(kpi.id), amount(1, [EAST]), '退出编辑')

  // Only the layout changes: the configuration stays.
  await tag(page, 'enter-edit').click()
  await narrow(page, source.id)
  const moved = sourceItem(await save(page, dashboard.id))
  expect(moved).toEqual({ chartId: source.id, x: 0, y: 0, w: 5, h: 4, crossFilter: savedAs(region, false) })

  // A VIEWER has the dashboard open and something selected while the chart's dimension changes.
  const viewerPage = await newPageAs(browser, admin, 'VIEWER')
  const viewer = new LinkedDashboard(viewerPage, dashboard.id)
  await viewer.open(charts)
  await expect(tag(viewerPage, 'enter-edit')).toHaveCount(0)
  await selectEast(viewer, 'VIEWER 点击')
  await expectKpi(viewer.card(kpi.id), amount(1, [EAST]), 'VIEWER 点击')
  await updateChartSpec(admin, source.id, byCity)
  const ignored = waitForResponse(viewerPage, 'POST', chartDataPath(dashboard.id, kpi.id))
  const reloaded = waitForResponse(viewerPage, 'GET', `${DASHBOARDS}/${dashboard.id}`)
  await tag(viewerPage, `card-refresh-${kpi.id}`).click()
  expect((await browserJson<DashboardQueryResult & { ignoredCrossFilterChartIds: number[] }>(ignored, 200))
    .ignoredCrossFilterChartIds).toEqual([source.id])
  await expect(viewerPage.getByText('联动配置已变化，已取消相关的选择，正在刷新仪表盘')).toBeVisible()
  expect(sourceItem(await browserJson<DashboardDto>(reloaded, 200)).crossFilter).toEqual(savedAs(region, true))
  const stale = (p: Page) => tag(p, `card-cross-filter-stale-${source.id}`)
  await expect(stale(viewerPage)).toHaveText('联动已停用，图表的维度有改动')
  await expect(viewer.tags()).toHaveCount(0)
  await expectKpi(viewer.card(kpi.id), TOTAL_AMOUNT, '停用后')
  await waitForChartReady(viewer.card(source.id))
  await expect(viewer.card(source.id).getByText('上海', { exact: true })).toBeVisible()
  await expect(viewer.card(source.id).getByRole('button', { name: '上海' })).toHaveCount(0)

  // The owner can still save the layout; that neither turns it on again nor off.
  await linked.open(charts)
  await expect(stale(page)).toBeVisible()
  await tag(page, 'enter-edit').click()
  await expect(button(source.id)).toHaveText('联动：已停用')
  await narrow(page, source.id)
  expect(sourceItem(await save(page, dashboard.id))).toMatchObject({ w: 4, crossFilter: savedAs(region, true) })

  // An ADMIN confirms the new dimension.
  const adminPage = await newPageAs(browser, admin, 'ADMIN')
  const administered = new LinkedDashboard(adminPage, dashboard.id)
  await administered.open(charts, '?mode=edit')
  await tag(adminPage, `card-cross-filter-${source.id}`).click()
  await expect(tag(adminPage, 'cross-filter-old-fields')).toHaveText('原来的维度：region')
  await expect(tag(adminPage, 'cross-filter-new-fields')).toHaveText('现在的维度：city')
  await tag(adminPage, 'cross-filter-reopen').click()
  await expect(tag(adminPage, 'cross-filter-fields')).toHaveText('查看者能按这些字段过滤其他图表：city')
  await tag(adminPage, 'cross-filter-close').click()
  expect(sourceItem(await save(adminPage, dashboard.id)).crossFilter).toEqual(savedAs(city, false))
  const selectShanghai = (l: LinkedDashboard, context: string) =>
    l.expectRefetch(() => l.cell(source.id, '上海').click(), targets,
      [{ sourceChartId: source.id, selections: [{ ...city, value: '上海' }] }], context)
  await administered.open(charts)
  await selectShanghai(administered, 'ADMIN 重新开启后')
  await expectKpi(administered.card(kpi.id), shanghai, 'ADMIN 重新开启后')

  // Changed again and changed back: it works again without anybody saving the dashboard.
  const before = await getDashboard(admin, dashboard.id)
  await updateChartSpec(admin, source.id, byRegion)
  await viewer.open(charts)
  await expect(stale(viewerPage)).toBeVisible()
  await updateChartSpec(admin, source.id, byCity)
  await viewer.open(charts)
  await expect(stale(viewerPage)).toHaveCount(0)
  await selectShanghai(viewer, '改回原样后')
  await expectKpi(viewer.card(kpi.id), shanghai, '改回原样后')
  expect(await getDashboard(admin, dashboard.id)).toEqual(before)

  // Turned off.
  await linked.open(charts, '?mode=edit')
  await button(source.id).click()
  await toggle.click()
  await closeDialog()
  expect(sourceItem(await save(page, dashboard.id)).crossFilter).toBeNull()
  await viewer.open(charts)
  await expect(tag(viewerPage, 'cross-filter-bar')).toHaveCount(0)
  await expect(viewer.card(source.id).getByRole('button', { name: '上海' })).toHaveCount(0)
  await Promise.all([viewerPage, adminPage].map((p) => p.context().close()))
  await ownerApi.dispose()
  await admin.dispose()
})

test('#445 US-64 两张来源图互相过滤；选中的值从图上消失时保留选择并注明；重置筛选器不清选择，刷新页面清空', async ({ page }) => {
  const admin = await Api.admin()
  const dataset = await salesDataset(admin, 'pg')
  const [regions, cities, channels] = await Promise.all(['region', 'city', 'channel'].map((column) =>
    createPublicChartApi(admin, `按 ${column}-`, amountSpec(dataset, 'TABLE', [column]))))
  const kpi = await createPublicChartApi(admin, '合计-', amountSpec(dataset, 'KPI', []))
  const filter = regionFilter(dataset)
  const source = (chartId: number, x: number, y: number, column: string, excludedChartIds: number[] = []): LayoutItem =>
    ({ chartId, x, y, w: 6, h: 4, crossFilter: { fields: [dimension(dataset, column)], excludedChartIds } })
  const dashboard = await createPublicDashboardApi(admin, [
    source(regions.id, 0, 0, 'region', [cities.id]), source(channels.id, 6, 0, 'channel'), source(cities.id, 0, 4, 'city'),
    { chartId: kpi.id, x: 6, y: 4, w: 6, h: 4 },
  ], [filter])
  const charts = [regions, channels, cities, kpi].map((c) => c.id)
  await loginAs(page, admin, 'VIEWER')
  const linked = new LinkedDashboard(page, dashboard.id)
  await linked.open(charts)
  const [byRegion, byChannel, byCity, total] = charts.map((id) => linked.card(id))
  const input = (chart: { id: number }, column: string, value: string) =>
    ({ sourceChartId: chart.id, selections: [{ ...dimension(dataset, column), value }] })
  const missing = tag(page, `cross-filter-missing-${regions.id}`)
  const eastOf = expectedLines(CHANNELS, 1, true, [EAST])

  // Each filters the other, and neither itself. The first one leaves out the chart it excludes.
  await linked.expectRefetch(() => linked.cell(regions.id, EAST).click(), [channels.id, kpi.id],
    [input(regions, 'region', EAST)], '区域')
  await expectTable(byChannel, eastOf.map((line) => line.slice(1)), '区域过滤渠道')
  // The table of regions gets only the channel, the total both.
  const both = [regions, cities, kpi].map((c) => waitForResponse(page, 'POST', chartDataPath(dashboard.id, c.id)))
  await linked.cell(channels.id, ONLINE).click()
  const [ofRegions, , ofTotal] = (await Promise.all(both)).map((r) => r.request().postDataJSON().crossFilters)
  expect(ofRegions).toEqual([input(channels, 'channel', ONLINE)])
  expect(ofTotal).toEqual([input(regions, 'region', EAST), input(channels, 'channel', ONLINE)])
  await expectTable(byRegion, expectedLines(CHANNELS, 1, true, [undefined, ONLINE]).map(([r, , a]) => [r, a]), '渠道过滤区域')
  await expectTable(byChannel, eastOf.map((line) => line.slice(1)), '来源图不被自己过滤')
  await expectKpi(total, expectedAmount(CHANNELS, 1, true, [EAST, ONLINE]), '区域和渠道')
  await linked.removeTag(channels.id)
  await expectKpi(total, expectedAmount(CHANNELS, 1, false, [EAST]), '只剩区域')
  await waitForChartReady(byRegion)
  await waitForChartReady(byCity)
  linked.forgetRequests()

  // 北京 is not in 华东: the selected region leaves its chart, and stays in effect.
  await linked.cell(cities.id, '北京').click()
  await expectTable(byRegion, [expectedLines(CHANNELS, 2, false, ['华北', '北京']).map(([r, , a]) => [r, a])[0]], '城市过滤区域')
  await expect(missing).toHaveText('当前图上没有这个值')
  await expect(linked.tag(regions.id)).toContainText(`region = ${EAST}`)
  await expect(tag(page, `cross-filter-missing-${cities.id}`)).toHaveCount(0)
  await expect(byRegion.locator('[aria-pressed="true"]')).toHaveCount(0)
  await expectKpi(total, '—', '华东且北京：没有订单')
  await linked.removeTag(cities.id)
  await expect(missing).toHaveCount(0)
  await expect(linked.cell(regions.id, EAST)).toHaveAttribute('aria-pressed', 'true')
  await expectKpi(total, expectedAmount(CHANNELS, 1, false, [EAST]), '城市取消后')

  // The same with the filter bar; its reset leaves the selection alone.
  await linked.cell(regions.id, '华南').click()
  await expectKpi(total, expectedAmount(CHANNELS, 1, false, ['华南']), '华南')
  await selectRegion(page, filter.id)
  await expect(missing).toHaveText('当前图上没有这个值')
  await expectKpi(total, '—', '筛选器华东且联动华南')
  await tag(page, 'filter-bar-reset').click()
  await expect(missing).toHaveCount(0)
  await expect(linked.tag(regions.id)).toContainText('region = 华南')
  await expectKpi(total, expectedAmount(CHANNELS, 1, false, ['华南']), '重置筛选器后')

  await linked.open(charts)
  await expect(linked.tags()).toHaveCount(0)
  await expect(tag(page, 'cross-filter-hint')).toBeVisible()
  await expectKpi(total, TOTAL_AMOUNT, '刷新页面后')
  await admin.dispose()
})

test('#445 US-64 SQL 数据集字段类型变化：仍可点击时旧值报 TYPE_MISMATCH 并清掉选择；变成不可点击时停用，改回后恢复', async ({ page }) => {
  const admin = await Api.admin()
  const { datasourceId } = await salesDataset(admin, 'pg')
  const sql = (type: string) =>
    `SELECT CAST(EXTRACT(YEAR FROM order_date) AS ${type}) AS order_year, amount FROM ${sampleTableSqlRef('pg', 'sales_orders')}`
  const dataset = await createSqlDatasetApi(admin, datasourceId, sql('integer'))
  const year = dimension(dataset, 'order_year')
  const type = (d: DatasetDto) => d.fields.find((field) => field.id === year.fieldId)!.dataType
  expect(type(dataset)).toBe('INTEGER')
  const source = await createPublicChartApi(admin, '各年-', amountSpec(dataset, 'TABLE', ['order_year']))
  const kpi = await createPublicChartApi(admin, '合计-', amountSpec(dataset, 'KPI', []))
  const dashboard = await createPublicDashboardApi(admin, [
    { chartId: source.id, x: 0, y: 0, w: 6, h: 4, crossFilter: { fields: [year], excludedChartIds: [] } },
    { chartId: kpi.id, x: 6, y: 0, w: 6, h: 4 },
  ], [])
  const charts = [source.id, kpi.id]
  await loginAs(page, admin, 'VIEWER')
  const linked = new LinkedDashboard(page, dashboard.id)
  await linked.open(charts)
  const total = linked.card(kpi.id)
  const click2025 = async (value: string | number) => {
    await linked.expectRefetch(() => linked.cell(source.id, '2025').click(), [kpi.id],
      [{ sourceChartId: source.id, selections: [{ ...year, value }] }], `2025 传 ${JSON.stringify(value)}`)
    await expectKpi(total, formatExpectedNumber(Number(SALES.by_year.find((y) => y.year === '2025-01-01')!.amount)), '2025')
  }
  const notice = page.getByText('联动配置已变化，已取消相关的选择，正在刷新仪表盘')
  /** Refreshes the total, whose request still has the old value; the page then loads the dashboard again. */
  const refresh = async () => {
    const data = waitForResponse(page, 'POST', chartDataPath(dashboard.id, kpi.id))
    const reloaded = waitForResponse(page, 'GET', `${DASHBOARDS}/${dashboard.id}`)
    await tag(page, `card-refresh-${kpi.id}`).click()
    const response = await data
    expect(response.request().postDataJSON().crossFilters).toHaveLength(1)
    const crossFilter = (await browserJson<DashboardDto>(reloaded, 200)).layout[0].crossFilter as unknown as { stale: boolean }
    await expect(notice.first()).toBeVisible()
    await expect(linked.tags()).toHaveCount(0)
    await expectKpi(total, TOTAL_AMOUNT, '选择清掉后')
    await waitForChartReady(linked.card(source.id))
    linked.forgetRequests()
    return { status: response.status(), body: await response.json(), stale: crossFilter.stale }
  }

  await click2025(2025)
  expect(type(await updateSql(admin, dataset.id, sql('varchar(4)')))).toBe('STRING')
  const mismatch = await refresh()
  expect(mismatch).toMatchObject({ status: 400, stale: false, body: { code: 'VALIDATION_FAILED' } })
  expect(mismatch.body.fieldErrors).toEqual([
    expect.objectContaining({ field: 'crossFilters[0].selections[0].value', code: 'TYPE_MISMATCH' }),
  ])
  await expect(notice).toHaveCount(0)
  // The new values work at once.
  await click2025('2025')

  expect(type(await updateSql(admin, dataset.id, sql('numeric(10, 2)')))).toBe('DECIMAL')
  const ignored = await refresh()
  expect(ignored).toMatchObject({ status: 200, stale: true, body: { ignoredCrossFilterChartIds: [source.id] } })
  await expect(tag(page, `card-cross-filter-stale-${source.id}`)).toBeVisible()
  await expect(linked.card(source.id).getByRole('button', { name: '2025' })).toHaveCount(0)

  expect(type(await updateSql(admin, dataset.id, sql('integer')))).toBe('INTEGER')
  await linked.open(charts)
  await expect(tag(page, `card-cross-filter-stale-${source.id}`)).toHaveCount(0)
  await click2025(2025)
  await admin.dispose()
})

test('#445 US-64 最多 10 张来源图同时有选择：第 11 张提示且不生效，取消一张后可以再选', async ({ page }) => {
  const admin = await Api.admin()
  const dataset = await salesDataset(admin, 'pg')
  const region = dimension(dataset, 'region')
  const sources = []
  for (let i = 0; i < 11; i++) sources.push(await createPublicChartApi(admin, `来源 ${i + 1}-`, amountSpec(dataset, 'TABLE', ['region'])))
  const kpi = await createPublicChartApi(admin, '合计-', amountSpec(dataset, 'KPI', []))
  const ids = sources.map((c) => c.id)
  const dashboard = await createPublicDashboardApi(admin, [
    ...ids.map((chartId, i): LayoutItem => ({
      chartId, x: (i % 3) * 4, y: Math.floor(i / 3) * 3, w: 4, h: 3,
      crossFilter: { fields: [region], excludedChartIds: ids.filter((id) => id !== chartId) },
    })),
    { chartId: kpi.id, x: 8, y: 9, w: 4, h: 3 },
  ], [])
  const user = await loginAs(page, admin, 'VIEWER')
  const linked = new LinkedDashboard(page, dashboard.id)
  await linked.open([...ids, kpi.id])
  const selection = (id: number) => ({ sourceChartId: id, selections: [{ ...region, value: EAST }] })
  for (let i = 0; i < 10; i++) {
    await linked.expectRefetch(() => linked.cell(ids[i], EAST).click(), [kpi.id], ids.slice(0, i + 1).map(selection), `第 ${i + 1} 张`)
  }
  const east = expectedAmount(CHANNELS, 1, false, [EAST])
  await expectKpi(linked.card(kpi.id), east, '10 张都选华东')
  await linked.cell(ids[10], EAST).click()
  await expect(page.getByText('最多在 10 张图表上同时选择，请先取消一个')).toBeVisible()
  await expect(linked.tags()).toHaveCount(10)
  await expect(linked.tag(ids[10])).toHaveCount(0)
  await expect(linked.cell(ids[10], EAST)).toHaveAttribute('aria-pressed', 'false')
  // With 10 selected, another value of one of them is still possible.
  await linked.expectRefetch(() => linked.cell(ids[0], '华北').click(), [kpi.id],
    [{ sourceChartId: ids[0], selections: [{ ...region, value: '华北' }] }, ...ids.slice(1, 10).map(selection)], '切换')
  await linked.expectRefetch(() => linked.removeTag(ids[0]), [kpi.id], ids.slice(1, 10).map(selection), '取消一张')
  await linked.expectRefetch(() => linked.cell(ids[10], EAST).click(), [kpi.id], ids.slice(1).map(selection), '第 11 张')
  await expectKpi(linked.card(kpi.id), east, '换成第 11 张')

  const viewer = await Api.login(user.username, user.password)
  await expectError(await viewer.post(chartDataPath(dashboard.id, kpi.id), { filterValues: [], crossFilters: ids.map(selection) }),
    400, 'VALIDATION_FAILED')
  await viewer.dispose()
  await admin.dispose()
})

test('#445 US-94 仪表盘查看 SQL：带上联动条件，列出不作用于本图表的来源图名称，不触发重新拉取', async ({ page }) => {
  const admin = await Api.admin()
  const dataset = await salesDataset(admin, 'pg')
  const others = await createTableDatasetApi(admin, dataset.datasourceId, dataset.source!.schema, 'regions')
  const [regions, channels] = await Promise.all(['region', 'channel'].map((column) =>
    createPublicChartApi(admin, `按 ${column}-`, amountSpec(dataset, 'TABLE', [column]))))
  const name = others.fields.find((f) => f.dataType === 'STRING')!
  const elsewhere = await createPublicChartApi(admin, '其他数据集-', {
    specVersion: 1, datasetId: others.id, chartType: 'TABLE', mode: 'AGGREGATE', dimensions: [{ fieldId: name.id }],
    measures: [measure(others, name.columnName, 'COUNT')], filters: [],
  })
  const kpi = await createPublicChartApi(admin, '合计-', amountSpec(dataset, 'KPI', []))
  const dashboard = await createPublicDashboardApi(admin, [
    { chartId: regions.id, x: 0, y: 0, w: 6, h: 4, crossFilter: { fields: [dimension(dataset, 'region')], excludedChartIds: [] } },
    { chartId: channels.id, x: 6, y: 0, w: 6, h: 4,
      crossFilter: { fields: [dimension(dataset, 'channel')], excludedChartIds: [kpi.id, regions.id] } },
    { chartId: elsewhere.id, x: 0, y: 4, w: 6, h: 4, crossFilter: { fields: [{ fieldId: name.id }], excludedChartIds: [] } },
    { chartId: kpi.id, x: 6, y: 4, w: 6, h: 4 },
  ], [])
  await loginAs(page, admin, 'EDITOR')
  const linked = new LinkedDashboard(page, dashboard.id)
  await linked.open([regions, channels, elsewhere, kpi].map((c) => c.id))
  await linked.expectRefetch(() => linked.cell(channels.id, ONLINE).click(), [], [], '渠道不作用于别的图')
  await expect(linked.tag(channels.id)).toBeVisible()
  await linked.card(elsewhere.id).locator('.el-table__body').getByRole('button').first().click()
  await expect(linked.tag(elsewhere.id)).toBeVisible()
  await linked.expectRefetch(() => linked.cell(regions.id, EAST).click(), [channels.id, kpi.id],
    [{ sourceChartId: regions.id, selections: [{ ...dimension(dataset, 'region'), value: EAST }] }], '区域')

  let reloads = 0
  page.on('request', (r) => { if (new URL(r.url()).pathname === `${DASHBOARDS}/${dashboard.id}`) reloads++ })
  const ignored = tag(page, 'view-sql-ignored-cross-filters')
  const params = tag(page, 'view-sql-param')
  const openSql = async (chartId: number) => {
    const response = waitForResponse(page, 'POST', `${DASHBOARDS}/${dashboard.id}/charts/${chartId}/sql`)
    await tag(page, `card-view-sql-${chartId}`).click()
    const sent = (await response).request().postDataJSON().crossFilters as { sourceChartId: number }[]
    await browserJson(response, 200)
    await expect(tag(page, 'view-sql-content')).toBeVisible()
    return sent.map((s) => s.sourceChartId).sort((a, b) => a - b)
  }
  expect(await openSql(kpi.id)).toEqual([regions.id, channels.id, elsewhere.id].sort((a, b) => a - b))
  await expect(params).toHaveCount(1)
  await expect(params).toContainText(EAST)
  await expect(ignored).toContainText('这些图表上的联动选择不作用于本图表：')
  for (const chart of [channels, elsewhere]) await expect(ignored).toContainText(chart.name)
  await expect(ignored).not.toContainText(regions.name)
  await page.keyboard.press('Escape')
  await expect(tag(page, 'view-sql-content')).toBeHidden()

  // The chart that was clicked: its own selection is not sent.
  expect(await openSql(regions.id)).toEqual([channels.id, elsewhere.id].sort((a, b) => a - b))
  await expect(params).toHaveCount(0)
  await expect(ignored).toContainText(channels.name)
  await page.keyboard.press('Escape')
  await expect(linked.tags()).toHaveCount(3)
  linked.expectNoRequests('查看 SQL')
  expect(reloads).toBe(0)
  await admin.dispose()
})

test('#445 US-64 越权：VIEWER 直接调接口，不能用所有者没放开的来源图、字段和值过滤；图表换维度后新旧字段都不生效', async () => {
  const admin = await Api.admin()
  const dataset = await salesDataset(admin, 'pg')
  const user = await seedUser(admin, 'VIEWER', 'e2e-link-')
  const viewer = await Api.login(user.username, user.password)
  const spec = amountSpec(dataset, 'BAR', ['region'])
  const [source, off, elsewhere, target, excluded] = await Promise.all(
    [spec, spec, spec, amountSpec(dataset, 'KPI', []), amountSpec(dataset, 'KPI', [])]
      .map((s, i) => createPublicChartApi(admin, `越权 ${i}-`, s)))
  const region = dimension(dataset, 'region')
  const city = dimension(dataset, 'city')
  const on = { fields: [region], excludedChartIds: [] }
  await createPublicDashboardApi(admin, [{ chartId: elsewhere.id, x: 0, y: 0, w: 6, h: 4, crossFilter: on }], [])
  const dashboard = await createPublicDashboardApi(admin, [
    { chartId: source.id, x: 0, y: 0, w: 6, h: 4, crossFilter: { ...on, excludedChartIds: [excluded.id] } },
    { chartId: off.id, x: 6, y: 0, w: 6, h: 4 },
    { chartId: target.id, x: 0, y: 4, w: 6, h: 4 },
    { chartId: excluded.id, x: 6, y: 4, w: 6, h: 4 },
  ], [])
  const click = (chart: { id: number }, ...selections: Record<string, unknown>[]) => ({ sourceChartId: chart.id, selections })
  const post = (chart: { id: number }, crossFilters: unknown[], what: 'data' | 'sql' = 'data') =>
    viewer.post(`${DASHBOARDS}/${dashboard.id}/charts/${chart.id}/${what}`, { filterValues: [], crossFilters })
  const east = click(source, { ...region, value: EAST })
  const amountOf = async (chart: { id: number }, crossFilters: unknown[], ignored: number[]) => {
    const res = await post(chart, crossFilters)
    expect(res.status(), await res.text()).toBe(200)
    const body = (await res.json()) as DashboardQueryResult & { ignoredCrossFilterChartIds: number[] }
    expect(body.ignoredCrossFilterChartIds).toEqual(ignored)
    return formatExpectedNumber(Number(body.rows[0][0]))
  }

  // What the owner opened works, also for a value that is not on the chart.
  expect(await amountOf(target, [east], [])).toBe(expectedAmount(CHANNELS, 1, false, [EAST]))
  // Refused.
  for (const [chart, crossFilters, field, code] of [
    [target, [click(elsewhere, { ...region, value: EAST })], 'crossFilters[0].sourceChartId', 'NOT_FOUND'],
    [target, [east, east], 'crossFilters[1].sourceChartId', 'DUPLICATE'],
    [source, [east], 'crossFilters[0].sourceChartId', 'INVALID_VALUE'],
    [target, [click(source, { ...city, value: '上海' })], 'crossFilters[0].selections[0].fieldId', 'NOT_FOUND'],
    [target, [click(source, { ...region, value: EAST }, { ...city, value: '上海' })], 'crossFilters[0].selections[1].fieldId', 'NOT_FOUND'],
    [target, [click(source, { ...region, value: 5 })], 'crossFilters[0].selections[0].value', 'TYPE_MISMATCH'],
    [target, [click(source, { ...region, value: [EAST] })], 'crossFilters[0].selections[0].value', 'TYPE_MISMATCH'],
  ] as const) {
    const error = await expectError(await post(chart, [...crossFilters]), 400, 'VALIDATION_FAILED')
    expect(error.fieldErrors, field).toEqual([expect.objectContaining({ field, code })])
  }
  // Ignored: not turned on, target left out.
  expect(await amountOf(target, [click(off, { ...region, value: EAST })], [off.id])).toBe(TOTAL_AMOUNT)
  expect(await amountOf(excluded, [east], [source.id])).toBe(TOTAL_AMOUNT)
  // The SQL stays closed, and the configuration cannot be changed.
  await expectError(await post(target, [east], 'sql'), 403, 'FORBIDDEN')
  await expectError(await viewer.put(`${DASHBOARDS}/${dashboard.id}`, dashboardWrite(dashboard)), 403, 'FORBIDDEN')

  // The chart's owner changes the dimension: neither the old nor the new field gets through.
  await updateChartSpec(admin, source.id, amountSpec(dataset, 'BAR', ['city']))
  expect(await amountOf(target, [east], [source.id])).toBe(TOTAL_AMOUNT)
  expect(await amountOf(target, [click(source, { ...city, value: '上海' })], [source.id])).toBe(TOTAL_AMOUNT)
  // Once the dashboard's owner agrees, only the new one does.
  const current = await getDashboard(admin, dashboard.id)
  await updateDashboard(admin, dashboard.id, {
    ...dashboardWrite(current),
    layout: current.layout.map((item) => item.chartId === source.id
      ? { ...item, crossFilter: { fields: [city], excludedChartIds: [excluded.id] } } : item),
  })
  expect(await amountOf(target, [click(source, { ...city, value: '上海' })], []))
    .toBe(expectedAmount(CHANNELS, 2, false, [EAST, '上海']))
  await expectError(await post(target, [east]), 400, 'VALIDATION_FAILED')
  await viewer.dispose()
  await admin.dispose()
})

test('#445 US-64 横向柱图和堆叠柱图：点到的是鼠标下的那根柱、那一段', async ({ page }) => {
  const admin = await Api.admin()
  const dataset = await salesDataset(admin, 'pg')
  const [region, channel] = ['region', 'channel'].map((column) => dimension(dataset, column))
  const horizontal = await createPublicChartApi(admin, '横向-',
    amountSpec(dataset, 'BAR', ['region'], { options: { orientation: 'HORIZONTAL' } }))
  const stacked = await createPublicChartApi(admin, '堆叠-',
    amountSpec(dataset, 'BAR', ['region'], { series: [channel], options: { stacking: 'STACKED' } }))
  const kpi = await createPublicChartApi(admin, '合计-', amountSpec(dataset, 'KPI', []))
  const dashboard = await createPublicDashboardApi(admin, [
    { chartId: horizontal.id, x: 0, y: 0, w: 6, h: 4, crossFilter: { fields: [region], excludedChartIds: [stacked.id] } },
    { chartId: stacked.id, x: 6, y: 0, w: 6, h: 4, crossFilter: { fields: [region, channel], excludedChartIds: [horizontal.id] } },
    { chartId: kpi.id, x: 0, y: 4, w: 6, h: 3 },
  ], [])
  await loginAs(page, admin, 'VIEWER')
  const linked = new LinkedDashboard(page, dashboard.id)
  await linked.open([horizontal, stacked, kpi].map((c) => c.id))

  for (const name of [EAST, '西部']) {
    const spots = await findMarks(linked.card(horizontal.id), name)
    await linked.expectRefetch(() => clickSpot(linked.card(horizontal.id), spots[Math.floor(spots.length / 2)]), [kpi.id],
      [{ sourceChartId: horizontal.id, selections: [{ ...region, value: name }] }], `横向 ${name}`)
    await expectKpi(linked.card(kpi.id), expectedAmount(CHANNELS, 1, false, [name]), `横向 ${name}`)
  }
  await linked.expectRefetch(() => linked.removeTag(horizontal.id), [kpi.id], [], '取消')

  // The top and the bottom segment of the same bar; which channels they are is read from the picture.
  const stackedCard = linked.card(stacked.id)
  const marks = await findMarks(stackedCard, EAST)
  const segments = []
  for (const at of [marks[0], marks.at(-1)!]) segments.push({ at, ...(await seriesAt(page, stackedCard, at)) })
  expect(segments[0].name).not.toBe(segments[1].name)
  for (const { at, name, value } of segments) {
    const series = name === '—' ? null : name
    await linked.expectRefetch(() => clickSpot(stackedCard, at), [kpi.id],
      [{ sourceChartId: stacked.id, selections: [{ ...region, value: EAST }, { ...channel, value: series }] }], `堆叠 ${name}`)
    expect(value, `堆叠 ${name}`).toBe(expectedAmount(CHANNELS, 1, true, [EAST, series]))
    await expectKpi(linked.card(kpi.id), value, `堆叠 ${name}`)
  }
  await admin.dispose()
})

test('#445 US-64 不能点的值：超出安全范围的整数、超过 1000 个字符的文本、小数和没有粒度的日期时间列，鼠标不变手型，点了不联动', async ({ page }) => {
  const admin = await Api.admin()
  const { datasourceId } = await salesDataset(admin, 'pg')
  const dataset = await createSqlDatasetApi(admin, datasourceId,
    `SELECT CASE WHEN region = '${EAST}' THEN 9007199254740993 ELSE 5 END AS big, `
    + `CASE WHEN region = '${EAST}' THEN REPEAT('长', 1001) WHEN region = '华北' THEN REPEAT('长', 1000) ELSE '短' END AS memo, `
    + `CAST(1.5 AS numeric(4, 2)) AS ratio, CAST('2026-01-01 10:00:00' AS timestamp) AS at_time, amount `
    + `FROM ${sampleTableSqlRef('pg', 'sales_orders')}`)
  const table = await createPublicChartApi(admin, '不能点的值-', amountSpec(dataset, 'TABLE', ['big', 'memo', 'ratio', 'at_time']))
  const bar = await createPublicChartApi(admin, '大整数-', amountSpec(dataset, 'BAR', ['big']))
  const kpi = await createPublicChartApi(admin, '合计-', amountSpec(dataset, 'KPI', []))
  const [big, memo] = ['big', 'memo'].map((column) => dimension(dataset, column))
  const dashboard = await createPublicDashboardApi(admin, [
    { chartId: table.id, x: 0, y: 0, w: 12, h: 5, crossFilter: { fields: [big, memo], excludedChartIds: [bar.id] } },
    { chartId: bar.id, x: 0, y: 5, w: 6, h: 4, crossFilter: { fields: [big], excludedChartIds: [table.id] } },
    { chartId: kpi.id, x: 6, y: 5, w: 6, h: 4 },
  ], [])
  await loginAs(page, admin, 'VIEWER')
  const linked = new LinkedDashboard(page, dashboard.id)
  await linked.open([table, bar, kpi].map((c) => c.id))
  const rows = linked.card(table.id).locator('.el-table__body tr')
  const row = (memoText: string) => rows.filter({ has: page.getByText(memoText, { exact: true }) })
  const buttons = async (memoText: string) => {
    const cells = await row(memoText).locator('td').all()
    return Promise.all(cells.map((cell) => cell.getByRole('button').count()))
  }
  // big, memo, ratio, at_time, amount
  expect(await buttons('长'.repeat(1001))).toEqual([0, 0, 0, 0, 0])
  expect(await buttons('长'.repeat(1000))).toEqual([1, 1, 0, 0, 0])
  expect(await buttons('短')).toEqual([1, 1, 0, 0, 0])
  for (const cell of await row('长'.repeat(1001)).locator('td').all()) await cell.click({ position: { x: 5, y: 5 } })

  const barCard = linked.card(bar.id)
  const [five] = await findBars(barCard, '5')
  expect(five, '5 可以点').toBeDefined()
  const unsafe = '9007199254740992'
  expect(await findBars(barCard, unsafe), '柱子上没有手型').toEqual([])
  // A real click on that bar: the place has the colour of the other bar, so it is not beside it.
  const onUnsafe = await findCategory(barCard, unsafe, five.y)
  await expect.poll(async () => String(await colorAt(page, barCard, onUnsafe)) === String(await colorAt(page, barCard, five)),
    '点在柱子上').toBe(true)
  await barCard.getByTestId('echart').click({ position: onUnsafe })
  await expect(linked.tags()).toHaveCount(0)
  linked.expectNoRequests('点不能点的值')
  await linked.expectRefetch(() => clickSpot(barCard, five), [kpi.id],
    [{ sourceChartId: bar.id, selections: [{ ...big, value: 5 }] }], '5')
  await admin.dispose()
})
