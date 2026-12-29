// 按人可见范围专项验收（#648，V-10，PRD US-98，按人可见范围设计 §2.3、§6.1～§6.3）：图表、仪表盘新建后只有所有者和管理员能看；
// 只公开仪表盘不会公开里面的图表；页面和直接调接口都拿不到无权图表的数据、筛选器默认值、候选值和联动。
// 查看中撤权和编辑在 visibility-dashboard-ui.spec.ts。
import { expect, test, type Page } from '@playwright/test'
import { Api, expectError, seedUser, type User } from '../support/api'
import { targetLogs } from '../support/audit'
import {
  addFieldToZone, createSyncedSampleDatasource, createTableDatasetApi, expectBarChartRenderedRegions, expectRegionAmountQueryResult,
  expectedRegionAmounts, pickRemoteSelect, waitForChartReady, type ChartDto, type DatasetDto, type FieldValuesDto, type QueryResultDto,
} from '../support/chart'
import { amountSpec, dimension } from '../support/crossFilter'
import {
  browserJson, chartDataPath, createDashboardApi, dashboardCard, DASHBOARDS, dashboardWrite, EAST, getDashboard, readGridItem,
  regionFilter, selectRegion, updateDashboard, waitForResponse, type DashboardDto, type DashboardQueryResult,
} from '../support/dashboard'
import { ADMIN, uniq } from '../support/env'
import { createChartApi, fieldId } from '../support/pivot'
import { uiLogin } from '../support/ui'
import { draftVisibility, setVisibilityInUi, share } from '../support/visibility'
import {
  chartResource, dashboardResource, expectCannotRead, expectCanRead, expectHiddenInUi, expectNotVisible, searchList,
} from '../support/visibilityCases'

const tag = (page: Page, name: string) => page.locator(`[data-test="${name}"]`)
const input = (page: Page, name: string) => page.locator(`input[data-test="${name}"], [data-test="${name}"] input`)
const REGIONS = expectedRegionAmounts().map(({ region }) => region).sort()
const CHART_REFUSED = '你没有权限查看这张图表'
const VALUES_REFUSED = '当前仪表盘上没有你可查看的相关图表，无法获取该筛选器的候选值'

type Person = User & { password: string }

/** The four people of the acceptance: an admin, the owner, another EDITOR who may use the datasource too, a VIEWER. */
async function withPeople(prefix: string, run: (f: {
  admin: Api; ds: { id: number; schema: string }; owner: Person; ownerApi: Api; other: Person; otherApi: Api; viewer: Person; viewerApi: Api
}) => Promise<void>): Promise<void> {
  const admin = await Api.admin()
  const apis = [admin]
  const login = async (user: Person) => {
    const api = await Api.login(user.username, user.password)
    apis.push(api)
    return api
  }
  try {
    const ds = await createSyncedSampleDatasource(admin, 'pg', prefix)
    const owner = await seedUser(admin, 'EDITOR', prefix)
    const other = await seedUser(admin, 'EDITOR', prefix)
    const viewer = await seedUser(admin, 'VIEWER', prefix)
    await run({
      admin, ds, owner, ownerApi: await login(owner), other, otherApi: await login(other), viewer, viewerApi: await login(viewer),
    })
  } finally {
    await Promise.all(apis.map((api) => api.dispose()))
  }
}

test('#648 US-98 Q1 页面上新建的图表只有所有者和管理员能看：另一个编辑者（有数据源授权）和查看者列表里没有、直链提示无权、取数导出都被拒；指定后只有名单上的人能看，移出后立即失效', async ({
  page, browser,
}) => {
  await withPeople('e2e-vacc1-', async ({ admin, ds, owner, ownerApi, other, otherApi, viewer, viewerApi }) => {
    const dataset = await createTableDatasetApi(ownerApi, ds.id, ds.schema, 'sales_orders')
    const name = uniq('e2e-vacc1-chart-')
    await uiLogin(page, owner.username, owner.password)
    await page.goto('/charts')
    await tag(page, 'chart-create').click()
    await pickRemoteSelect(page, 'dataset-select', dataset.name)
    await expect(tag(page, 'editor-dataset')).toContainText(dataset.name)
    await tag(page, 'type-BAR').click()
    await input(page, 'chart-name-input').fill(name)
    await addFieldToZone(page, 'region', 'dimensions')
    await addFieldToZone(page, 'amount', 'measures')
    const saving = waitForResponse(page, 'POST', '/api/charts')
    await page.locator('[data-test="config-panel"] [data-test="save"]').click()
    const created = await browserJson<ChartDto>(saving, 201)
    expect(created).toMatchObject({ name, visibility: 'SPECIFIC_USERS', visibleUserCount: 0 })
    await expect(tag(page, 'visibility')).toHaveText('仅自己')
    const chart = chartResource(created)
    const sql = (api: Api) => api.get(`/api/charts/${chart.id}/sql`)

    const people = [await browser.newPage(), await browser.newPage(), await browser.newPage()]
    const [adminPage, ...outside] = people
    try {
      await uiLogin(adminPage, ADMIN.username, ADMIN.password)
      for (const p of [page, adminPage]) {
        const rows = await searchList(p, chart)
        await expect(rows).toHaveCount(1)
        await expect(rows.locator('[data-test="visibility"]')).toHaveText('仅自己')
        await rows.locator('[data-test="open-view"]').click()
        await expectBarChartRenderedRegions(p, '新建图表的查看页')
      }
      await expectCanRead('所有者', ownerApi, chart)
      await expectCanRead('管理员', admin, chart)
      // The other EDITOR is not refused for want of the grant.
      expect((await otherApi.get(`/api/datasets/${dataset.id}/preview`)).status()).toBe(200)
      for (const [i, user] of [other, viewer].entries()) {
        await uiLogin(outside[i], user.username, user.password)
        await expectHiddenInUi(outside[i], chart)
      }
      for (const [who, api] of [['另一个编辑者', otherApi], ['查看者', viewerApi]] as const) await expectCannotRead(who, api, chart)
      await expectNotVisible(await sql(otherApi), CHART_REFUSED, '另一个编辑者：查看 SQL')
      await expectError(await sql(viewerApi), 403, 'FORBIDDEN')

      await setVisibilityInUi(page, page, { add: [other.username] })
      await expect(tag(page, 'visibility')).toHaveText('指定 1 人')
      await expectCanRead('名单上的编辑者', otherApi, chart)
      expectRegionAmountQueryResult((await (await chart.reads.data(otherApi)).json()) as QueryResultDto, '名单上的编辑者')
      expect((await sql(otherApi)).status()).toBe(200)
      await expectCannotRead('名单外的查看者', viewerApi, chart)

      await setVisibilityInUi(page, page, { remove: [other.id] })
      await expectCannotRead('移出名单的编辑者', otherApi, chart)
      await expectNotVisible(await sql(otherApi), CHART_REFUSED, '移出名单的编辑者：查看 SQL')
    } finally {
      await Promise.all(people.map((p) => p.close()))
    }
  })
})

test('#648 US-98 Q1、Q3 页面上新建的仪表盘只有所有者和管理员能看；只公开仪表盘时，里面未公开的图表对别人是占位、不取数、不说名称；再指定图表后名单上的人看到它', async ({
  page, browser,
}) => {
  test.setTimeout(120_000)
  await withPeople('e2e-vacc2-', async ({ admin, ds, owner, ownerApi, other, otherApi, viewer, viewerApi }) => {
    const dataset = await createTableDatasetApi(ownerApi, ds.id, ds.schema, 'sales_orders')
    const spec = amountSpec(dataset, 'TABLE', ['region'])
    const open = await createChartApi(ownerApi, 'e2e-vacc2-open-', spec)
    await share(ownerApi, 'charts', open.id, 'ALL_USERS', [])
    const kept = await createChartApi(ownerApi, 'e2e-vacc2-kept-', spec)

    const name = uniq('e2e-vacc2-board-')
    await uiLogin(page, owner.username, owner.password)
    await page.goto('/dashboards')
    await tag(page, 'dashboard-create').click()
    await input(page, 'dashboard-name-input').fill(name)
    const creating = waitForResponse(page, 'POST', DASHBOARDS)
    await tag(page, 'dashboard-create-submit').click()
    const created = await browserJson<DashboardDto>(creating, 201)
    expect(created).toMatchObject({ name, visibility: 'SPECIFIC_USERS', visibleUserCount: 0 })
    await tag(page, 'add-chart').click()
    for (const chart of [open, kept]) {
      await input(page, 'add-chart-search').fill(chart.name)
      await tag(page, `add-chart-btn-${chart.id}`).click()
    }
    await tag(page, 'add-chart-close').click()
    const saving = waitForResponse(page, 'PUT', `${DASHBOARDS}/${created.id}`)
    await tag(page, 'save-dashboard').click()
    expect(await browserJson<DashboardDto>(saving, 200)).toMatchObject({ visibility: 'SPECIFIC_USERS', visibleUserCount: 0 })
    const dashboard = dashboardResource(created, open.id)

    const people = [await browser.newPage(), await browser.newPage(), await browser.newPage()]
    const [adminPage, ...outside] = people
    try {
      await uiLogin(adminPage, ADMIN.username, ADMIN.password)
      for (const p of [adminPage, page]) {
        const rows = await searchList(p, dashboard)
        await expect(rows).toHaveCount(1)
        await expect(rows.locator('[data-test="visibility"]')).toHaveText('仅自己')
        await rows.locator('[data-test="open-view"]').click()
        for (const { id } of [open, kept]) await waitForChartReady(dashboardCard(p, id))
      }
      await expectCanRead('所有者', ownerApi, dashboard)
      await expectCanRead('管理员', admin, dashboard)
      for (const [i, user] of [other, viewer].entries()) {
        await uiLogin(outside[i], user.username, user.password)
        await expectHiddenInUi(outside[i], dashboard)
      }
      for (const [who, api] of [['另一个编辑者', otherApi], ['查看者', viewerApi]] as const) {
        await expectCannotRead(who, api, dashboard)
      }

      await test.step('只公开仪表盘：先提醒哪张图表没有公开', async () => {
        const dialog = await draftVisibility(page, page, { mode: 'ALL_USERS' })
        await expect(dialog.locator('[data-test="visibility-limited-chart"]')).toHaveText([kept.name])
        await dialog.locator('[data-test="visibility-save"]').click()
        await expect(dialog).toHaveCount(0)
        await expect(tag(page, 'visibility')).toHaveText('所有人')
      })
      for (const [i, api] of [otherApi, viewerApi].entries()) {
        const asked = chartRequests(outside[i])
        await outside[i].goto(`/dashboards/${dashboard.id}`)
        await expectPlaceholder(outside[i], kept)
        await waitForChartReady(dashboardCard(outside[i], open.id))
        await refreshAll(outside[i], dashboard.id, open.id)
        expect(asked(), 'only the chart that may be seen').toEqual([open.id])
        await expectCanRead('仪表盘公开后', api, dashboard)
        await expectCannotRead('仪表盘公开后', api, chartResource(kept))
        await expectNotVisible(await api.post(chartDataPath(dashboard.id, kept.id), { filterValues: [] }), CHART_REFUSED, '卡片取数')
      }

      await share(ownerApi, 'charts', kept.id, 'SPECIFIC_USERS', [viewer.id])
      for (const p of outside) await p.reload()
      await waitForChartReady(dashboardCard(outside[1], kept.id))
      await expect(tag(outside[1], `restricted-chart-${kept.id}`)).toHaveCount(0)
      await expectPlaceholder(outside[0], kept)
    } finally {
      await Promise.all(people.map((p) => p.close()))
    }
  })
})

/** The charts that any request is about, on a dashboard or by itself, from now on. */
function chartRequests(page: Page): () => number[] {
  const ids = new Set<number>()
  page.on('request', (r) => {
    const id = /^\/api\/(?:dashboards\/\d+\/)?charts\/(\d+)(?:\/|$)/.exec(new URL(r.url()).pathname)?.[1]
    if (id) ids.add(Number(id))
  })
  return () => [...ids]
}

/** Loads every card again and waits for the chart that can be loaded, so that others had the time to be asked for. */
async function refreshAll(page: Page, dashboardId: number, chartId: number): Promise<void> {
  const loaded = waitForResponse(page, 'POST', chartDataPath(dashboardId, chartId))
  await tag(page, 'refresh-all').click()
  expect((await loaded).status()).toBe(200)
  await waitForChartReady(dashboardCard(page, chartId))
}

async function expectPlaceholder(page: Page, chart: ChartDto): Promise<void> {
  const card = tag(page, `restricted-chart-${chart.id}`)
  await expect(card).toContainText('无权查看此图表')
  await expect(card).toContainText(`如需查看，请联系图表所有者：${chart.ownerName}`)
  await expect(tag(page, `card-title-${chart.id}`)).toHaveText('无权查看的图表')
  await expect(page.locator('body')).not.toContainText(chart.name)
  for (const action of ['export', 'view-sql', 'open', 'refresh', 'cross-filter']) {
    await expect(tag(page, `card-${action}-${chart.id}`), action).toHaveCount(0)
  }
}

interface Mixed {
  admin: Api
  owner: Person
  ownerApi: Api
  other: Person
  otherApi: Api
  viewer: Person
  viewerApi: Api
  /** The EDITOR who owns `secret` and does not own the dashboard. */
  makerApi: Api
  dataset: DatasetDto
  open: ChartDto
  secret: ChartDto
  secretValue: string
  dashboard: DashboardDto
}

/**
 * A dashboard for everybody. `open` is for everybody; `secret` is only for its owner, another EDITOR than the owner of
 * the dashboard, and filters the other charts by region. Filter `for-secret`, with a default value, acts on nothing but
 * `secret`; filter `for-open` on nothing but `open`.
 */
async function withMixed(prefix: string, run: (f: Mixed) => Promise<void>): Promise<void> {
  await withPeople(prefix, async ({ ds, ...people }) => {
    const { admin, ownerApi } = people
    const maker = await seedUser(admin, 'EDITOR', prefix)
    const makerApi = await Api.login(maker.username, maker.password)
    try {
      const dataset = await createTableDatasetApi(ownerApi, ds.id, ds.schema, 'sales_orders')
      const open = await createChartApi(ownerApi, `${prefix}open-`, amountSpec(dataset, 'TABLE', ['region']))
      await share(ownerApi, 'charts', open.id, 'ALL_USERS', [])
      const secret = await createChartApi(makerApi, `${prefix}secret-`, amountSpec(dataset, 'TABLE', ['region']))
      const secretValue = uniq('机密默认值-')
      // The owner of the dashboard has to see the chart to add it.
      await share(makerApi, 'charts', secret.id, 'ALL_USERS', [])
      const { id } = await createDashboardApi(ownerApi, [
        { chartId: open.id, x: 0, y: 0, w: 6, h: 5 },
        { chartId: secret.id, x: 6, y: 0, w: 6, h: 5, crossFilter: { fields: [dimension(dataset, 'region')], excludedChartIds: [] } },
      ], [
        { ...regionFilter(dataset, 'for-secret'), name: '机密筛选器', excludedChartIds: [open.id], defaultValues: [secretValue] },
        { ...regionFilter(dataset, 'for-open'), excludedChartIds: [secret.id] },
      ])
      await share(ownerApi, 'dashboards', id, 'ALL_USERS', [])
      await share(makerApi, 'charts', secret.id, 'SPECIFIC_USERS', [])
      await run({ ...people, makerApi, dataset, open, secret, secretValue, dashboard: await getDashboard(admin, id) })
    } finally {
      await makerApi.dispose()
    }
  })
}

test('#648 US-98 Q3 混合仪表盘：无权的卡片从打开起就不请求；页面、详情里没有它的名称、筛选器和默认值；仪表盘所有者在查看页同样看不到', async ({
  browser,
}) => {
  await withMixed('e2e-vacc3-', async ({ owner, ownerApi, other, viewer, viewerApi, makerApi, open, secret, secretValue, dashboard }) => {
    const path = `${DASHBOARDS}/${dashboard.id}`
    const shown = async (user: Person, check: (page: Page, asked: () => number[], bodies: () => Promise<string[]>) => Promise<void>) => {
      const page = await browser.newPage()
      try {
        await uiLogin(page, user.username, user.password)
        const asked = chartRequests(page)
        const recorded: Promise<string>[] = []
        const bodies = () => Promise.all(recorded)
        page.on('response', (r) => { if (new URL(r.url()).pathname.startsWith('/api/')) recorded.push(r.text().catch(() => '')) })
        await page.goto(`/dashboards/${dashboard.id}`)
        await waitForChartReady(dashboardCard(page, open.id))
        await refreshAll(page, dashboard.id, open.id)
        expect(asked(), 'only the chart that may be seen').toEqual([open.id])
        expect((await bodies()).some((body) => body.includes(dashboard.name)), 'the answers were recorded').toBe(true)
        await check(page, asked, bodies)
      } finally {
        await page.close()
      }
    }
    for (const user of [viewer, other, owner]) {
      await test.step(user === owner ? '仪表盘所有者' : user.role, () => shown(user, async (page, asked, bodies) => {
        await expectPlaceholder(page, secret)
        expect(await readGridItem(page, secret.id)).toEqual({ chartId: secret.id, x: 6, y: 0, w: 6, h: 5 })
        await expect(tag(page, 'filter-item-for-open')).toBeVisible()
        await expect(tag(page, 'filter-item-for-secret')).toHaveCount(0)
        await expect(page.locator('body')).not.toContainText(secretValue)
        const before = (await bodies()).length
        const filtered = waitForResponse(page, 'POST', chartDataPath(dashboard.id, open.id))
        await selectRegion(page, 'for-open')
        expect((await browserJson<QueryResultDto>(filtered, 200)).rows.map(([region]) => region)).toEqual([EAST])
        expect(asked(), 'nor after a change of the filter').toEqual([open.id])
        // Every answer so far, with the candidate values and the filtered data.
        const answers = await bodies()
        expect(answers.length, 'candidate values and data').toBeGreaterThanOrEqual(before + 2)
        // The owner needs the filters to save the dashboard, but learns nothing about the chart.
        for (const text of [secret.name, ...(user === owner ? [] : [secretValue, '机密筛选器', 'for-secret'])]) {
          expect(answers.filter((body) => body.includes(text)), text).toEqual([])
        }
      }))
    }

    await test.step('详情接口：只留位置和所有者；能看的人看到全部', async () => {
      const hidden = {
        id: secret.id, accessible: false, name: null, chartType: null, datasetId: null, ownerId: secret.ownerId, ownerName: secret.ownerName,
      }
      const forOpen = dashboard.filters[1]
      const seen = await getDashboard(viewerApi, dashboard.id)
      expect(seen.charts[1]).toEqual(hidden)
      expect(seen.layout[1]).toEqual({ ...dashboard.layout[1], crossFilter: null })
      expect(seen.filters).toEqual([{ ...forOpen, excludedChartIds: [] }])
      const full = await getDashboard(makerApi, dashboard.id)
      expect(full.charts[1]).toMatchObject({ id: secret.id, accessible: true, name: secret.name })
      expect(full.layout).toEqual(dashboard.layout)
      expect(full.filters).toEqual(dashboard.filters)

      const mine = await getDashboard(ownerApi, dashboard.id)
      expect(mine.charts[1]).toEqual(hidden)
      expect(mine.filters).toEqual(dashboard.filters)
      // Saving answers like reading, and has cleared the cross filter of the chart.
      const saved = await ownerApi.put(path, dashboardWrite(mine))
      const text = await saved.text()
      expect(saved.status(), text).toBe(200)
      expect((JSON.parse(text) as DashboardDto).charts[1]).toEqual(hidden)
      expect(text).not.toContain(secret.name)
      expect((await getDashboard(makerApi, dashboard.id)).layout[1].crossFilter ?? null).toBeNull()
    })
  })
})

test('#648 US-98 Q3 绕过页面直接调接口：无权图表不论带什么条件都是同样的 403；只管它的筛选器查不到候选值（仪表盘所有者也一样）；用它联动不生效', async () => {
  await withMixed('e2e-vacc4-', async ({ admin, ownerApi, other, otherApi, viewerApi, makerApi, dataset, open, secret, dashboard }) => {
    const region = { fieldId: fieldId(dataset, 'region') }
    const values = (filterId: string) => `${DASHBOARDS}/${dashboard.id}/filters/${filterId}/values`
    const from = (sourceChartId: number, selection: object) => ({ filterValues: [], crossFilters: [{ sourceChartId, selections: [selection] }] })
    const outside = [['查看者', viewerApi], ['另一个编辑者', otherApi], ['仪表盘所有者', ownerApi]] as const

    await test.step('目标图无权：取数、导出、查看 SQL', async () => {
      const bodies: [string, object][] = [
        ['不带条件', { filterValues: [] }],
        ['它的筛选器', { filterValues: [{ filterId: 'for-secret', values: [EAST] }] }],
        ['不作用于它的筛选器', { filterValues: [{ filterId: 'for-open', values: [EAST] }] }],
        ['不存在的筛选器', { filterValues: [{ filterId: 'no-such', values: [EAST] }] }],
        ['联动', from(open.id, { ...region, value: EAST })],
      ]
      for (const [who, api] of outside) {
        for (const [what, body] of bodies) {
          for (const exit of ['data', 'export', 'sql']) {
            const res = await api.post(`${DASHBOARDS}/${dashboard.id}/charts/${secret.id}/${exit}`, body)
            if (exit === 'sql' && api === viewerApi) await expectError(res, 403, 'FORBIDDEN')
            else await expectNotVisible(res, CHART_REFUSED, `${who}：${exit}，${what}`)
          }
        }
      }
    })

    await test.step('候选值', async () => {
      for (const [who, api] of outside) {
        await expectNotVisible(await api.get(values('for-secret')), VALUES_REFUSED, who)
        await expectNotVisible(await api.get(`${values('for-secret')}?q=${encodeURIComponent('华')}`), VALUES_REFUSED, `${who}：搜索`)
      }
      for (const [api, filterId] of [
        [viewerApi, 'for-open'], [otherApi, 'for-open'], [ownerApi, 'for-open'], [admin, 'for-secret'], [makerApi, 'for-secret'],
      ] as const) {
        const res = await api.get(values(filterId))
        expect(res.status(), await res.text()).toBe(200)
        expect([...((await res.json()) as FieldValuesDto).values].sort()).toEqual(REGIONS)
      }
    })

    await test.step('来源图无权：联动被忽略，字段和值对不对都一样', async () => {
      const load = async (api: Api, body: object, exit = 'data') => {
        const res = await api.post(`${DASHBOARDS}/${dashboard.id}/charts/${open.id}/${exit}`, body)
        expect(res.status(), await res.text()).toBe(200)
        return res
      }
      const query = async (api: Api, body: object) => {
        const { rows, ignoredCrossFilterChartIds } = (await (await load(api, body)).json()) as DashboardQueryResult & { ignoredCrossFilterChartIds?: number[] }
        return { regions: rows.map(([name]) => name).sort(), ignored: ignoredCrossFilterChartIds ?? [] }
      }
      const east = from(secret.id, { ...region, value: EAST })
      const selections = [
        { ...region, value: EAST }, { ...region, value: 5 }, { fieldId: fieldId(dataset, 'city'), value: '上海' }, { fieldId: 999_999_999, value: EAST },
      ]
      for (const [who, api] of outside) {
        for (const selection of selections) {
          expect(await query(api, from(secret.id, selection)), `${who}：${JSON.stringify(selection)}`)
            .toEqual({ regions: REGIONS, ignored: [secret.id] })
        }
      }
      expect(await query(makerApi, east), '能看来源图的人：联动生效').toEqual({ regions: [EAST], ignored: [] })

      type Sql = { sql: string; parameters?: unknown }
      const plain = (await (await load(otherApi, { filterValues: [] }, 'sql')).json()) as Sql
      const linked = (await (await load(otherApi, east, 'sql')).json()) as Sql
      expect(linked).toMatchObject({ sql: plain.sql, ignoredCrossFilterChartIds: [secret.id] })
      await load(otherApi, east, 'export')
      const logs = await targetLogs(admin, 'CHART', open.id)
      expect(logs.filter((log) => log.action === 'CHART_EXPORTED').map(({ actor, details }) => ({ by: actor.id, crossFilterChartIds: details.crossFilterChartIds })))
        .toEqual([{ by: other.id, crossFilterChartIds: [] }])
    })

    await test.step('图表指定给他之后，同样的请求都成功', async () => {
      await share(makerApi, 'charts', secret.id, 'SPECIFIC_USERS', [other.id])
      expect((await otherApi.post(chartDataPath(dashboard.id, secret.id), { filterValues: [] })).status()).toBe(200)
      expect((await otherApi.get(values('for-secret'))).status()).toBe(200)
      await expectNotVisible(await viewerApi.get(values('for-secret')), VALUES_REFUSED, '查看者仍不能')
    })
  })
})

test('#648 US-98 Q3 空仪表盘、只有别的数据集的图表、图表被排除：筛选器和默认值对别人都不出现，候选值被拒，所有者在查看页也看不到；放上未排除的图表后才有', async ({
  page, browser,
}) => {
  await withPeople('e2e-vacc5-', async ({ admin, ds, owner, ownerApi, otherApi, viewer, viewerApi }) => {
    const dataset = await createTableDatasetApi(ownerApi, ds.id, ds.schema, 'sales_orders')
    const elsewhere = await createTableDatasetApi(ownerApi, ds.id, ds.schema, 'regions')
    const target = await createChartApi(ownerApi, 'e2e-vacc5-', amountSpec(dataset, 'TABLE', ['region']))
    const foreign = await createChartApi(ownerApi, 'e2e-vacc5-', {
      specVersion: 1, datasetId: elsewhere.id, chartType: 'TABLE', mode: 'AGGREGATE', dimensions: [dimension(elsewhere, 'region_name')],
      measures: [{ fieldId: fieldId(elsewhere, 'region_code'), aggregation: 'COUNT' }], filters: [],
    })
    for (const { id } of [target, foreign]) await share(ownerApi, 'charts', id, 'ALL_USERS', [])
    const secretValue = uniq('机密默认值-')
    const filter = { ...regionFilter(dataset), name: '机密筛选器', defaultValues: [secretValue] }
    const { id } = await createDashboardApi(ownerApi, [], [filter])
    await share(ownerApi, 'dashboards', id, 'ALL_USERS', [])
    const values = `${DASHBOARDS}/${id}/filters/${filter.id}/values`
    const place = (chart: ChartDto, x: number) => ({ chartId: chart.id, x, y: 0, w: 6, h: 4 })
    const save = async (layout: ReturnType<typeof place>[], excludedChartIds: number[]) =>
      updateDashboard(ownerApi, id, { ...dashboardWrite(await getDashboard(ownerApi, id)), layout, filters: [{ ...filter, excludedChartIds }] })

    const viewerPage = await browser.newPage()
    try {
      await uiLogin(page, owner.username, owner.password)
      await uiLogin(viewerPage, viewer.username, viewer.password)
      const cases: [string, () => Promise<unknown>, number[]][] = [
        ['空仪表盘', async () => undefined, []],
        ['只有别的数据集的图表', () => save([place(foreign, 0)], []), [foreign.id]],
        ['同数据集的图表被排除', () => save([place(foreign, 0), place(target, 6)], [target.id]), [foreign.id, target.id]],
      ]
      for (const [what, prepare, chartIds] of cases) {
        await test.step(what, async () => {
          await prepare()
          for (const [who, api] of [['查看者', viewerApi], ['另一个编辑者', otherApi]] as const) {
            const res = await api.get(`${DASHBOARDS}/${id}`)
            expect(((await res.json()) as DashboardDto).filters, who).toEqual([])
            const text = await res.text()
            for (const secret of [secretValue, filter.name]) expect(text, who).not.toContain(secret)
            await expectNotVisible(await api.get(values), VALUES_REFUSED, who)
          }
          expect((await getDashboard(ownerApi, id)).filters, 'the owner can go on editing it').toHaveLength(1)
          await expectNotVisible(await ownerApi.get(values), VALUES_REFUSED, '所有者')
          expect((await admin.get(values)).status(), '管理员').toBe(200)
          for (const p of [page, viewerPage]) {
            await p.goto(`/dashboards/${id}`)
            await expect(tag(p, 'title')).toBeVisible()
            if (chartIds.length === 0) await expect(tag(p, 'dashboard-empty')).toBeVisible()
            for (const chartId of chartIds) await waitForChartReady(dashboardCard(p, chartId))
            await expect(tag(p, 'filter-bar')).toHaveCount(0)
          }
        })
      }

      await test.step('放上未排除的图表：筛选器和默认值出现，候选值能查', async () => {
        await save([place(foreign, 0), place(target, 6)], [])
        for (const api of [viewerApi, otherApi, ownerApi]) {
          expect((await getDashboard(api, id)).filters).toEqual([expect.objectContaining({ id: filter.id, defaultValues: [secretValue] })])
          const res = await api.get(values)
          expect([...((await res.json()) as FieldValuesDto).values].sort()).toEqual(REGIONS)
        }
        for (const p of [page, viewerPage]) {
          await p.reload()
          await expect(tag(p, `filter-item-${filter.id}`)).toBeVisible()
        }
      })
    } finally {
      await viewerPage.close()
    }
  })
})
