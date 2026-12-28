// 数据源使用授权的越权用例（#493，PRD US-95，CR-007 §4 每一行）。两面都查：没有授权时该拒的拒（查错误码、数据不变），
// 已发布的内容照常能看。同一批请求加上授权后要成功，证明被拒只是因为授权。界面提示见 datasource-access-ui.spec.ts。
import { expect, test, type APIResponse } from '@playwright/test'
import {
  accessFixture, createUngranted, expectNotGranted, type AccessFixture,
} from '../support/access'
import { Api, expectError, PASSWORD, seedUser, type Role, type User } from '../support/api'
import {
  createSqlDatasetApi, createSyncedSampleDatasource, createTableDatasetApi, expectedRegionAmounts, sampleTableSqlRef,
  type ChartDto, type DatasetDto, type FieldValuesDto, type QueryResultDto,
} from '../support/chart'
import { amountSpec, expectedAmount, updateChartSpec, type CrossFilterInput } from '../support/crossFilter'
import {
  chartDataPath, createDashboardApi, createPublicDashboardApi, dashboardWrite, DASHBOARDS, EAST, getDashboard,
  regionFilter, updateDashboard,
  type DashboardDto, type DashboardQueryResult, type LayoutItem,
} from '../support/dashboard'
import { samplePgSql, uniq } from '../support/env'
import { grantDatasource, setAccess } from '../support/grants'
import { createPublicChartApi, fieldId } from '../support/pivot'

type Call = readonly [method: 'GET' | 'POST' | 'PUT' | 'DELETE', path: string, body: unknown, granted: number]

async function ok<T>(response: Promise<APIResponse>, status = 200): Promise<T> {
  const res = await response
  expect(res.status(), `${res.url()}: ${await res.text()}`).toBe(status)
  return (await res.json()) as T
}

const amounts = (rows: QueryResultDto['rows']) => rows.map(([region, amount]) => ({ region, amount: Number(amount) }))
const REGIONS = expectedRegionAmounts().map(({ region, amount }) => ({ region, amount }))
const byRegion = <T extends { region: unknown }>(rows: T[]) => [...rows].sort((a, b) => String(a.region).localeCompare(String(b.region)))
const EAST_AMOUNT = Number(expectedAmount('region_city_channel', 1, false, [EAST]))
const TOTAL = Number(expectedRegionAmounts().reduce((sum, { amount }) => sum + amount, 0).toFixed(2))

/** Every operation that openapi.yaml marks `x-datasource-access: REQUIRED`, all on content of `f.owner`. */
function requiredCalls(f: AccessFixture, unused: DatasetDto): Call[] {
  const { ds, dataset, charts: { source }, dashboard } = f
  const table = `schema=${ds.schema}&table=sales_orders`
  const spec = amountSpec(dataset, 'TABLE', ['region'])
  const chartWrite = { name: source.name, description: null, spec: source.spec, version: source.version }
  return [
    ['GET', `/api/datasources/${ds.id}`, undefined, 200],
    ['GET', `/api/datasources/${ds.id}/tables`, undefined, 200],
    ['GET', `/api/datasources/${ds.id}/columns?${table}`, undefined, 200],
    ['GET', `/api/datasources/${ds.id}/table-preview?${table}`, undefined, 200],
    ['POST', '/api/datasets', { name: uniq('e2e-access-new-'), datasourceId: ds.id, schema: ds.schema, table: 'sales_orders' }, 201],
    ['GET', `/api/datasets/${dataset.id}`, undefined, 200],
    ['GET', `/api/datasets/${dataset.id}/preview`, undefined, 200],
    ['GET', `/api/datasets/${dataset.id}/fields/${fieldId(dataset, 'region')}/values`, undefined, 200],
    ['PUT', `/api/datasets/${dataset.id}`, { name: uniq('e2e-access-renamed-'), description: null, version: dataset.version }, 200],
    ['DELETE', `/api/datasets/${unused.id}`, undefined, 204],
    ['POST', '/api/charts/preview', { spec }, 200],
    ['POST', '/api/charts/preview/sql', { spec }, 200],
    ['POST', '/api/charts', { name: uniq('e2e-access-new-'), spec }, 201],
    ['PUT', `/api/charts/${source.id}`, { ...chartWrite, name: uniq('e2e-access-renamed-') }, 200],
    ['GET', `/api/charts/${source.id}/sql`, undefined, 200],
    ['POST', `${chartDataPath(dashboard.id, source.id).replace(/data$/, 'sql')}`, { filterValues: [] }, 200],
  ]
}

/** Everything the fixture made, as an ADMIN sees it. */
async function snapshot(admin: Api, f: AccessFixture, unused: DatasetDto) {
  const paths = [
    `/api/datasets/${f.dataset.id}`, `/api/datasets/${unused.id}`, `/api/datasets?datasourceId=${f.ds.id}&size=100`,
    `/api/charts?datasourceId=${f.ds.id}&size=100`, ...Object.values(f.charts).map(({ id }) => `/api/charts/${id}`),
  ]
  return Promise.all(paths.map((path) => ok(admin.get(path))))
}

test.describe('数据源使用授权 (#493, US-95)', () => {
  let admin: Api
  let f: AccessFixture
  test.beforeEach(async () => {
    admin = await Api.admin()
    f = await accessFixture(admin)
  })
  test.afterEach(async () => {
    await f?.dispose()
    await admin.dispose()
  })

  test('#493 US-95 §4 数据源列表、数据集列表：没有授权时不出现、total 不算，加上授权后出现', async () => {
    type Page = { items: { id: number }[]; total: number }
    // These can only show content of this test.
    const own = [
      [`/api/datasources?q=${f.ds.name}`, f.ds.id], [`/api/datasets?q=${f.dataset.name}`, f.dataset.id],
      [`/api/datasets?datasourceId=${f.ds.id}`, f.dataset.id],
    ] as const
    // These also show datasources that are open to all editors, whoever left them: look for our own only. What is
    // listed is all that `total` counts, so it does not give away that something is hidden either.
    const everything = [['/api/datasources', f.ds.id], ['/api/datasets', f.dataset.id]] as const
    const listAll = async (path: string) => {
      const ids: number[] = []
      for (let page = 1; ; page++) {
        const { items, total } = await ok<Page>(f.strangerApi.get(`${path}?page=${page}&size=100`))
        ids.push(...items.map(({ id }) => id))
        if (items.length < 100) {
          expect(total, `${path}: total`).toBe(ids.length)
          return ids
        }
      }
    }
    for (const [path] of own) {
      expect(await ok<Page>(f.strangerApi.get(path)), path).toMatchObject({ items: [], total: 0 })
    }
    for (const [path, id] of everything) expect(await listAll(path), path).not.toContain(id)
    await grantDatasource(admin, f.ds.id, [f.stranger.id])
    for (const [path, id] of own) {
      const page = await ok<Page>(f.strangerApi.get(path))
      expect(page.total, path).toBe(1)
      expect(page.items.map((item) => item.id), path).toEqual([id])
    }
    for (const [path, id] of everything) expect(await listAll(path), path).toContain(id)
  })

  test('#493 US-95 §4、§5 撤销后：表结构、数据集、做图、改图、查看 SQL 共 16 个接口都是 403，自己建的也一样，数据不变；重新授权后都成功', async () => {
    const unused = await createTableDatasetApi(f.ownerApi, f.ds.id, f.ds.schema, 'sales_orders')
    const calls = requiredCalls(f, unused)
    const before = await snapshot(admin, f, unused)

    await setAccess(admin, f.ds.id, 'GRANTED', [])
    for (const [method, path, body] of calls) {
      await test.step(`没有授权 ${method} ${path}`, async () => {
        await expectNotGranted(await f.ownerApi.call(method, path, body), [f.ds.name, f.dataset.name])
      })
    }
    expect(await snapshot(admin, f, unused)).toEqual(before)

    await setAccess(admin, f.ds.id, 'GRANTED', [f.owner.id])
    for (const [method, path, body, status] of calls) {
      await test.step(`有授权 ${method} ${path}`, async () => {
        const res = await f.ownerApi.call(method, path, body)
        expect(res.status(), await res.text()).toBe(status)
      })
    }
  })

  test('#493 US-95 §4 别人的内容同样 403；先查所有者再查授权；借报错试不出表、字段是否存在', async () => {
    const { ds, dataset, charts: { source }, strangerApi } = f
    const read = requiredCalls(f, dataset).filter(([method, path]) => method === 'GET' || /preview|sql/.test(path))
    for (const [method, path, body] of read) {
      await test.step(`${method} ${path}`, async () => {
        await expectNotGranted(await strangerApi.call(method, path, body), [ds.name, dataset.name])
      })
    }
    // Not the owner: refused for that, as it was before the grants.
    for (const [method, path, body] of requiredCalls(f, dataset).filter(([method]) => method === 'PUT' || method === 'DELETE')) {
      await test.step(`不是所有者 ${method} ${path}`, async () => {
        await expectError(await strangerApi.call(method, path, body), 403, 'FORBIDDEN')
      })
    }
    // What does not exist gets the same answer as what does.
    const missing = `schema=${ds.schema}&table=no_such_table`
    await expectNotGranted(await strangerApi.get(`/api/datasources/${ds.id}/columns?${missing}`))
    await expectNotGranted(await strangerApi.get(`/api/datasources/${ds.id}/table-preview?${missing}`))
    await expectNotGranted(await strangerApi.post('/api/datasets', {
      name: uniq('e2e-access-new-'), datasourceId: ds.id, schema: ds.schema, table: 'no_such_table',
    }))
    await expectNotGranted(await strangerApi.get(`/api/datasets/${dataset.id}/fields/999999999/values`))
    const badField = { ...amountSpec(dataset, 'TABLE', ['region']), dimensions: [{ fieldId: 999999999 }] }
    for (const path of ['/api/charts/preview', '/api/charts/preview/sql']) {
      await expectNotGranted(await strangerApi.post(path, { spec: badField }))
    }
    await expectNotGranted(await strangerApi.post('/api/charts', { name: uniq('e2e-access-new-'), spec: badField }))
    // A spec that cannot be read, or a dataset that does not exist, is still 422: nothing to ask a grant for.
    for (const spec of [{ ...source.spec, datasetId: 999999999 }, { ...source.spec, chartType: 'NO_SUCH' }]) {
      await expectError(await strangerApi.post('/api/charts/preview', { spec }), 422, 'CHART_SPEC_INVALID')
    }
    // The same requests with a grant do tell.
    await expectError(await f.ownerApi.get(`/api/datasources/${ds.id}/columns?${missing}`), 404, 'NOT_FOUND')
    await expectError(await f.ownerApi.post('/api/charts/preview', { spec: badField }), 422, 'CHART_SPEC_INVALID')
  })

  test('#493 US-95 §4 修改图表时换数据集：原来的和新的数据源都要授权', async () => {
    const other = await createSyncedSampleDatasource(admin, 'mysql', 'e2e-access-other-')
    const theirs = await createTableDatasetApi(f.ownerApi, other.id, other.schema, 'sales_orders')
    const put = (chart: ChartDto, spec: unknown) =>
      f.ownerApi.put(`/api/charts/${chart.id}`, { name: chart.name, description: null, version: chart.version, spec })
    const onOther = amountSpec(theirs, 'TABLE', ['region'])
    const { spare } = f.charts

    await setAccess(admin, other.id, 'GRANTED', [])
    await expectNotGranted(await put(spare, onOther), [other.name])
    await setAccess(admin, other.id, 'GRANTED', [f.owner.id])
    await setAccess(admin, f.ds.id, 'GRANTED', [])
    await expectNotGranted(await put(spare, onOther), [f.ds.name])
    expect(await ok(admin.get(`/api/charts/${spare.id}`))).toEqual(await ok(f.ownerApi.get(`/api/charts/${spare.id}`)))
    expect(await ok(admin.get(`/api/charts/${spare.id}`))).toMatchObject({ datasetId: f.dataset.id, version: spare.version })

    await setAccess(admin, f.ds.id, 'GRANTED', [f.owner.id])
    const moved = await ok<ChartDto>(put(spare, onOther))
    expect(moved.datasetId).toBe(theirs.id)
  })

  test('#493 US-95 §4 撤销后仍能删除自己的图表、仪表盘；被引用时仍是 409 并列出引用', async () => {
    await setAccess(admin, f.ds.id, 'GRANTED', [])
    const inUse = await expectError(await f.ownerApi.delete(`/api/charts/${f.charts.source.id}`), 409, 'RESOURCE_IN_USE')
    expect(inUse.details?.references).toEqual([
      expect.objectContaining({ type: 'DASHBOARD', id: f.dashboard.id, name: f.dashboard.name, ownerId: f.owner.id }),
    ])
    for (const path of [`/api/charts/${f.charts.spare.id}`, `${DASHBOARDS}/${f.dashboard.id}`, `/api/charts/${f.charts.source.id}`]) {
      const res = await f.ownerApi.delete(path)
      expect(res.status(), `${path}: ${await res.text()}`).toBe(204)
      await expectError(await admin.get(path), 404, 'NOT_FOUND')
    }
  })

  test('#493 US-95 §3.2 第 2～4 条：没有授权时新增筛选器、开联动、扩大作用范围都是 400 NOT_GRANTED，只报这一条，仪表盘不变', async () => {
    const { dataset, charts, dashboard, ownerApi, region } = f
    const city = { fieldId: fieldId(dataset, 'city') }
    const base = dashboardWrite(dashboard)
    const [source, total, cityItem] = base.layout
    const [byRegionFilter, byDate] = base.filters
    const added: LayoutItem = { chartId: charts.spare.id, x: 6, y: 4, w: 6, h: 4 }
    const withCross = (item: LayoutItem, crossFilter: LayoutItem['crossFilter']) => ({ ...item, crossFilter })
    const cases: [string, Partial<typeof base>, string[]][] = [
      ['新增筛选器', { filters: [byRegionFilter, byDate, { ...regionFilter(dataset, 'more'), ...city }] }, ['filters[2].fieldId']],
      ['保留筛选器 ID，换字段', { filters: [{ ...byRegionFilter, ...city }, byDate] }, ['filters[0].fieldId']],
      ['换成不存在的字段，不说不存在', { filters: [{ ...byRegionFilter, fieldId: 999999999 }, byDate] }, ['filters[0].fieldId']],
      ['日期范围改成下拉选择，不说类型不符', { filters: [byRegionFilter, { ...byDate, type: 'SELECT' }] }, ['filters[1].fieldId']],
      ['把筛选器排除的图放回来', { filters: [{ ...byRegionFilter, excludedChartIds: [] }, byDate] }, ['filters[0].excludedChartIds']],
      ['放入同数据集的图而不排除', { layout: [...base.layout, added] },
        ['filters[0].excludedChartIds', 'filters[1].excludedChartIds', 'layout[0].crossFilter.excludedChartIds']],
      ['给另一张图开联动', { layout: [source, total, withCross(cityItem, { fields: [city], excludedChartIds: [] })] },
        ['layout[2].crossFilter.fields']],
      ['改联动字段', { layout: [withCross(source, { ...source.crossFilter!, fields: [city] }), total, cityItem] },
        ['layout[0].crossFilter.fields']],
      ['把联动排除的图放回来', { layout: [withCross(source, { fields: [region], excludedChartIds: [] }), total, cityItem] },
        ['layout[0].crossFilter.excludedChartIds']],
    ]
    const expectRefused = async (response: Promise<APIResponse>, fields: string[]) => {
      const { fieldErrors } = await expectError(await response, 400, 'VALIDATION_FAILED')
      expect(fieldErrors!.map(({ field, code }) => `${field} ${code}`).sort()).toEqual(fields.map((field) => `${field} NOT_GRANTED`).sort())
      for (const { message } of fieldErrors!) expect(message).toContain('你没有这个数据源的使用授权')
    }

    await setAccess(admin, f.ds.id, 'GRANTED', [])
    for (const [name, change, fields] of cases) {
      await test.step(name, () => expectRefused(ownerApi.put(`${DASHBOARDS}/${dashboard.id}`, { ...base, ...change }), fields))
    }
    // A stopped cross filter comes back by itself, so it counts as if it were on.
    await test.step('联动停用期间放入新图', async () => {
      await updateChartSpec(admin, charts.source.id, amountSpec(dataset, 'TABLE', ['city']))
      const stale = await getDashboard(ownerApi, dashboard.id)
      expect(stale.layout[0].crossFilter).toMatchObject({ stale: true })
      const exceptSpare = base.filters.map((filter) => ({ ...filter, excludedChartIds: [...filter.excludedChartIds, charts.spare.id] }))
      await expectRefused(
        ownerApi.put(`${DASHBOARDS}/${dashboard.id}`, { ...base, layout: [...base.layout, added], filters: exceptSpare }),
        ['layout[0].crossFilter.excludedChartIds'],
      )
      await updateChartSpec(admin, charts.source.id, charts.source.spec)
    })
    // The side door of CR-007 §1: a dashboard with a filter and no chart at all reads a whole column.
    await test.step('新建仪表盘：没有图表只有筛选器；放别人的图并开联动', async () => {
      const name = uniq('e2e-access-refused-')
      await expectRefused(f.strangerApi.post(DASHBOARDS, { name, layout: [], filters: [regionFilter(dataset)] }), ['filters[0].fieldId'])
      await expectRefused(
        f.strangerApi.post(DASHBOARDS, { name, layout: [withCross(source, { fields: [region], excludedChartIds: [] })], filters: [] }),
        ['layout[0].crossFilter.fields'],
      )
      expect(await ok(admin.get(`${DASHBOARDS}?q=${name}`))).toMatchObject({ total: 0 })
    })
    expect(await getDashboard(admin, dashboard.id)).toEqual(dashboard)

    // The grant was the only thing missing.
    await setAccess(admin, f.ds.id, 'GRANTED', [f.owner.id])
    const saved = await updateDashboard(ownerApi, dashboard.id, { ...base, layout: [...base.layout, added] })
    expect(saved.layout.map(({ chartId }) => chartId)).toContain(charts.spare.id)
  })

  test('#493 US-95 §3.2 没有授权时仍能原样保存、改名、挪布局、排除新图、减少；减掉的加不回来；能放别人的图', async () => {
    const { charts, dashboard, ownerApi, strangerApi } = f
    await setAccess(admin, f.ds.id, 'GRANTED', [])
    const save = async (change: (d: ReturnType<typeof dashboardWrite>) => Partial<DashboardDto>) => {
      const current = dashboardWrite(await getDashboard(ownerApi, dashboard.id))
      return updateDashboard(ownerApi, dashboard.id, { ...current, ...change(current) })
    }
    const kept = await save(() => ({}))
    expect(kept).toMatchObject({ filters: dashboard.filters, layout: dashboard.layout, version: dashboard.version + 1 })
    const name = uniq('e2e-access-renamed-')
    const moved = await save(({ layout }) => ({ name, layout: layout.map((item) => ({ ...item, y: item.y + 1 })) }))
    expect(moved).toMatchObject({ name, filters: dashboard.filters })
    expect(moved.layout[0].y).toBe(dashboard.layout[0].y + 1)

    const without = (ids: number[]) => [...ids, charts.spare.id]
    const withSpare = await save(({ layout, filters }) => ({
      layout: [
        ...layout.map((item) => item.crossFilter
          ? { ...item, crossFilter: { ...item.crossFilter, excludedChartIds: without(item.crossFilter.excludedChartIds) } } : item),
        { chartId: charts.spare.id, x: 6, y: 5, w: 6, h: 4 },
      ],
      filters: filters.map((filter) => ({ ...filter, excludedChartIds: without(filter.excludedChartIds) })),
    }))
    expect(withSpare.layout).toHaveLength(4)

    const reduced = await save(({ layout, filters }) => ({
      layout: layout.map((item) => ({ ...item, crossFilter: null })), filters: filters.slice(1),
    }))
    expect(reduced.filters.map(({ id }) => id)).toEqual(['by-date'])
    expect(reduced.layout.every((item) => !item.crossFilter)).toBe(true)
    const again = await expectError(await ownerApi.put(`${DASHBOARDS}/${dashboard.id}`, {
      ...dashboardWrite(reduced), filters: [...withSpare.filters.slice(0, 1), ...reduced.filters],
    }), 400, 'VALIDATION_FAILED')
    expect(again.fieldErrors).toEqual([expect.objectContaining({ field: 'filters[0].fieldId', code: 'NOT_GRANTED' })])

    const own = await createDashboardApi(strangerApi, [{ chartId: charts.source.id, x: 0, y: 0, w: 6, h: 4 }], [])
    const data = await ok<QueryResultDto>(strangerApi.post(chartDataPath(own.id, charts.source.id), { filterValues: [] }))
    expect(byRegion(amounts(data.rows))).toEqual(byRegion(REGIONS))
  })

  test('#493 US-95 §4 已发布的内容：没有授权的编辑者和查看者看到的相同，图表、仪表盘、候选值、筛选、联动都照常；名称和筛选值可见', async () => {
    const { dataset, charts, dashboard, region } = f
    const secretValue = uniq('e2e-value-')
    const filtered = await createPublicChartApi(f.ownerApi, 'e2e-access-filtered-', amountSpec(dataset, 'TABLE', ['region'], {
      filters: [{ fieldId: region.fieldId, operator: 'NE', values: [secretValue] }],
    }))
    const viewer = await seedUser(admin, 'VIEWER', 'e2e-access-')
    const viewerApi = await Api.login(viewer.username, viewer.password)
    try {
      const calls: ['GET' | 'POST', string, unknown?][] = [
        ['GET', `/api/charts?q=${charts.source.name}`], ['GET', `/api/charts/${filtered.id}`],
        ['GET', `/api/charts/${charts.source.id}/data`],
        ['GET', `${DASHBOARDS}?q=${encodeURIComponent(dashboard.name)}`], ['GET', `${DASHBOARDS}/${dashboard.id}`],
        ['GET', `${DASHBOARDS}/${dashboard.id}/filters/by-region/values`],
        ['POST', chartDataPath(dashboard.id, charts.total.id), { filterValues: [] }],
        ['POST', chartDataPath(dashboard.id, charts.total.id), { filterValues: [{ filterId: 'by-region', values: [EAST] }] }],
        ['POST', chartDataPath(dashboard.id, charts.total.id), {
          filterValues: [],
          crossFilters: [{ sourceChartId: charts.source.id, selections: [{ ...region, value: EAST }] }] satisfies CrossFilterInput[],
        }],
      ]
      const strip = (body: Record<string, unknown>) => ({ ...body, durationMs: undefined, queriedAt: undefined })
      const answers: Record<string, unknown>[] = []
      for (const [method, path, body] of calls) {
        const [mine, theirs] = [
          await ok<Record<string, unknown>>(f.strangerApi.call(method, path, body)),
          await ok<Record<string, unknown>>(viewerApi.call(method, path, body)),
        ]
        expect(strip(mine), `${method} ${path}`).toEqual(strip(theirs))
        answers.push(mine)
      }
      const [chartList, detail, data, dashboards, , values, all, byFilter, byClick] = answers as [
        { total: number }, ChartDto, QueryResultDto, { total: number }, DashboardDto, FieldValuesDto,
        DashboardQueryResult, DashboardQueryResult, DashboardQueryResult,
      ]
      expect([chartList.total, dashboards.total]).toEqual([1, 1])
      expect(detail.datasetName).toBe(dataset.name)
      expect(JSON.stringify(detail.spec)).toContain(secretValue)
      expect(byRegion(amounts(data.rows))).toEqual(byRegion(REGIONS))
      expect([...values.values].sort()).toEqual(REGIONS.map(({ region: name }) => name).sort())
      expect([all, byFilter, byClick].map(({ rows }) => Number(rows[0][0]))).toEqual([TOTAL, EAST_AMOUNT, EAST_AMOUNT])
    } finally {
      await viewerApi.dispose()
    }
  })

  test('#493 US-95 §4 查看 SQL：同一张已发布的图取数 200、查看 SQL 403，图表页和仪表盘各一遍；自己的图也一样', async () => {
    const { charts: { source }, dashboard } = f
    const calls = [
      ['GET', `/api/charts/${source.id}/data`, `/api/charts/${source.id}/sql`, undefined],
      ['POST', chartDataPath(dashboard.id, source.id), chartDataPath(dashboard.id, source.id).replace(/data$/, 'sql'), { filterValues: [] }],
    ] as const
    const check = async (api: Api) => {
      for (const [method, data, sql, body] of calls) {
        const result = await ok<QueryResultDto>(api.call(method, data, body))
        expect(byRegion(amounts(result.rows))).toEqual(byRegion(REGIONS))
        await expectNotGranted(await api.call(method, sql, body), [f.ds.schema, 'sqlSha256'])
      }
    }
    await check(f.strangerApi)
    for (const [method, , sql, body] of calls) {
      expect(await ok(f.ownerApi.call(method, sql, body))).toMatchObject({ sql: expect.stringContaining('sales_orders') })
    }
    await setAccess(admin, f.ds.id, 'GRANTED', [])
    await check(f.ownerApi)
  })

  test('#493 US-95 §4 按数据源筛选图表、仪表盘：管理员能查到公开了什么，其他角色不论有没有授权都是 403', async () => {
    const { ds, charts, dashboard, dataset } = f
    // Only holds a chart: no filter, no cross filter, so it is not on the list of dashboards.
    const plain = await createDashboardApi(f.ownerApi, [{ chartId: charts.total.id, x: 0, y: 0, w: 6, h: 4 }], [])
    const empty = await createDashboardApi(f.ownerApi, [], [regionFilter(dataset)])
    const chartsPath = `/api/charts?datasourceId=${ds.id}&size=100`
    const dashboardsPath = `${DASHBOARDS}?datasourceId=${ds.id}&size=100`
    const listed = await ok<{ items: { id: number }[]; total: number }>(admin.get(chartsPath))
    expect(new Set(listed.items.map(({ id }) => id))).toEqual(new Set(Object.values(charts).map(({ id }) => id)))
    expect(listed.total).toBe(4)
    const usage = async () => {
      const page = await ok<{ items: { id: number; datasourceUsage: unknown }[] }>(admin.get(dashboardsPath))
      return new Map(page.items.map((item) => [item.id, item.datasourceUsage]))
    }
    const used = await usage()
    expect(used).toEqual(new Map<number, unknown>([
      [dashboard.id, { filterCount: 2, crossFilterCount: 1, staleCrossFilterCount: 0 }],
      [empty.id, { filterCount: 1, crossFilterCount: 0, staleCrossFilterCount: 0 }],
    ]))
    expect(used.has(plain.id)).toBe(false)

    const viewer = await seedUser(admin, 'VIEWER', 'e2e-access-')
    const viewerApi = await Api.login(viewer.username, viewer.password)
    try {
      for (const api of [f.strangerApi, f.ownerApi, viewerApi]) {
        for (const path of [chartsPath, dashboardsPath]) await expectError(await api.get(path), 403, 'FORBIDDEN')
      }
    } finally {
      await viewerApi.dispose()
    }
  })

  for (const role of ['EDITOR', 'VIEWER'] as const) {
    test(`#493 US-95 §4 只有管理员能用的接口：${role} 有授权也是 403，不能查看、修改授权；数据不变`, async () => {
      // An EDITOR on the list, and the strongest a VIEWER can have: granted as an EDITOR, then changed.
      let user: User & { password: string } = f.owner
      if (role === 'VIEWER') {
        user = await createUngranted(admin)
        await grantDatasource(admin, f.ds.id, [user.id])
        await changeRole(admin, user, 'VIEWER')
      }
      const api = await Api.login(user.username, user.password)
      const access = `/api/datasources/${f.ds.id}/access`
      const before = await ok<{ version: number }>(admin.get(access))
      const sql = `SELECT order_id FROM ${sampleTableSqlRef('pg', 'sales_orders')}`
      try {
        const calls = [
          ['GET', access], ['PUT', access, { accessMode: 'ALL_EDITORS', userIds: [], version: before.version }],
          ['POST', `/api/datasources/${f.ds.id}/sync`], ['DELETE', `/api/datasources/${f.ds.id}`],
          ['POST', '/api/datasets/sql/dry-run', { datasourceId: f.ds.id, sql }],
          ['POST', '/api/datasets/sql', { name: uniq('e2e-access-sql-'), datasourceId: f.ds.id, sql }],
          ['GET', '/api/users'], ['GET', '/api/audit-logs'],
        ] as const
        for (const [method, path, body] of calls) {
          await test.step(`${method} ${path}`, async () => expectError(await api.call(method, path, body), 403, 'FORBIDDEN'))
        }
      } finally {
        await api.dispose()
      }
      expect(await ok(admin.get(access))).toEqual(before)
    })
  }

  test('#493 US-95 §5 从下一个请求起生效；改角色后授权保留但不生效；管理员降为编辑者就要授权；同名新用户不继承', async () => {
    const detail = `/api/datasources/${f.ds.id}`
    const { stranger, strangerApi } = f
    const grants = async () => (await ok<{ grants: { userId: number }[] }>(admin.get(`${detail}/access`))).grants.map(({ userId }) => userId)
    // One session throughout: nobody logs in again.
    await expectNotGranted(await strangerApi.get(detail))
    await grantDatasource(admin, f.ds.id, [stranger.id])
    await ok(strangerApi.get(detail))
    await setAccess(admin, f.ds.id, 'GRANTED', [f.owner.id])
    await expectNotGranted(await strangerApi.get(detail))
    await setAccess(admin, f.ds.id, 'ALL_EDITORS', [f.owner.id])
    await ok(strangerApi.get(detail))
    await setAccess(admin, f.ds.id, 'GRANTED', [f.owner.id, stranger.id])

    await changeRole(admin, stranger, 'VIEWER')
    await expectError(await strangerApi.get(detail), 403, 'FORBIDDEN')
    expect(await grants()).toContain(stranger.id)
    await changeRole(admin, stranger, 'EDITOR')
    await ok(strangerApi.get(detail))

    const second = await seedUser(admin, 'ADMIN', 'e2e-access-')
    const secondApi = await Api.login(second.username, second.password)
    try {
      await ok(secondApi.get(detail))
      await changeRole(admin, second, 'EDITOR')
      await expectNotGranted(await secondApi.get(detail))
    } finally {
      await secondApi.dispose()
    }

    expect((await admin.delete(`/api/users/${stranger.id}`)).status()).toBe(204)
    expect(await grants()).toEqual([f.owner.id])
    await admin.createUser({ username: stranger.username, displayName: '同名新用户', role: 'EDITOR', password: PASSWORD })
    const namesake = await Api.login(stranger.username, PASSWORD)
    try {
      await expectNotGranted(await namesake.get(detail))
    } finally {
      await namesake.dispose()
    }
  })
})

async function changeRole(admin: Api, user: User, role: Role): Promise<void> {
  const { displayName, version } = await admin.getUser(user.id)
  await ok(admin.put(`/api/users/${user.id}`, { displayName, role, version }))
}

test('#493 US-95 §4 已发布的图表和筛选器候选值取数失败：没有授权的编辑者和查看者只看到通用提示，没有数据库原文、错误码、表名', async () => {
  const admin = await Api.admin()
  const table = uniq('acc_').replace(/[^a-z0-9_]/g, '_')
  samplePgSql(`CREATE TABLE sample.${table} AS SELECT region, amount FROM sample.sales_orders; GRANT SELECT ON sample.${table} TO bi_reader`)
  const apis: Api[] = [admin]
  try {
    const ds = await createSyncedSampleDatasource(admin, 'pg', 'e2e-access-err-')
    const login = async (user: { username: string; password: string }) => {
      const api = await Api.login(user.username, user.password)
      apis.push(api)
      return api
    }
    const granted = await login(await seedUser(admin, 'EDITOR', 'e2e-access-'))
    const stranger = await login(await createUngranted(admin))
    const viewer = await login(await seedUser(admin, 'VIEWER', 'e2e-access-'))
    const datasets = [
      await createTableDatasetApi(admin, ds.id, ds.schema, table),
      await createSqlDatasetApi(admin, ds.id, `SELECT region, amount FROM ${sampleTableSqlRef('pg', table)}`),
    ]
    const requests: (readonly ['GET' | 'POST', string, unknown])[] = []
    for (const dataset of datasets) {
      const chart = await createPublicChartApi(admin, 'e2e-access-err-', amountSpec(dataset, 'TABLE', ['region']))
      const dashboard = await createPublicDashboardApi(admin, [{ chartId: chart.id, x: 0, y: 0, w: 6, h: 4 }], [regionFilter(dataset)])
      requests.push(
        ['GET', `/api/charts/${chart.id}/data`, undefined], ['POST', chartDataPath(dashboard.id, chart.id), { filterValues: [] }],
        ['GET', `${DASHBOARDS}/${dashboard.id}/filters/by-region/values`, undefined],
      )
    }
    for (const [method, path, body] of requests) await ok(stranger.call(method, path, body))
    samplePgSql(`DROP TABLE sample.${table}`)

    for (const [method, path, body] of requests) {
      await test.step(`${method} ${path}`, async () => {
        const raw = await expectError(await granted.call(method, path, body), 502, 'QUERY_FAILED')
        expect(raw.details).toMatchObject({ dbCode: '42P01' })
        const messages: string[] = []
        for (const api of [stranger, viewer]) {
          const res = await api.call(method, path, body)
          const error = await expectError(res, 502, 'QUERY_FAILED')
          expect(error.details ?? null).toBeNull()
          for (const leak of [table, 'sample', '42P01', 'relation', 'dbCode']) expect(await res.text()).not.toContain(leak)
          messages.push(error.message)
        }
        expect(messages[0]).toBe(messages[1])
        expect(messages[0]).not.toBe(raw.message)
      })
    }
  } finally {
    samplePgSql(`DROP TABLE IF EXISTS sample.${table}`)
    for (const api of apis) await api.dispose()
  }
})
