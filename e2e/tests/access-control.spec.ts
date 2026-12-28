// PRD §2.3 末条：VIEWER 和 EDITOR 会话对本 Sprint 每个写接口各一条越权用例（#36）；
// 数据源写接口对 type = MYSQL 再各跑一遍（US-15，#103）；
// 元数据同步与表预览、单表数据集、图表的越权与所有权校验用例（#149）；
// SQL 数据集 3 接口与字段取值枚举的越权与未登录/CSRF 校验（#190）。
// Each request carries a valid CSRF token and a valid body, so only the role/owner is wrong (PRD §2.5),
// and afterwards the data is checked to be unchanged (§2.3 用例 5).
import { expect, test } from '@playwright/test'
import { Api, expectError, seedUser, type User } from '../support/api'
import {
  buildRegionAmountBarSpec,
  createRegionAmountBarChartApi,
  createSqlDatasetApi,
  createSyncedSampleDatasource,
  createTableDatasetApi,
  expectRegionAmountQueryResult,
  type ChartDto,
  type DatasetDto,
  type FieldValuesDto,
  type QueryResultDto,
} from '../support/chart'
import { getDatasource, waitForSyncSettled, type DatasourceDetail } from '../support/datasource'
import { grantDatasource } from '../support/grants'
import { EXPECTED, sampleMysql, samplePg, uniq } from '../support/env'
import { openToAll } from '../support/visibility'

const ROLES = ['VIEWER', 'EDITOR'] as const

/** Admin's view of a user, for before / after comparison. */
async function snapshot(admin: Api, id: number): Promise<User> {
  return admin.getUser(id)
}

function dsBody(name: string) {
  const { expected: _e, ...conn } = samplePg('reader')
  return { name, ...conn, timezone: 'UTC' }
}

async function createDatasource(admin: Api): Promise<DatasourceDetail> {
  const res = await admin.post('/api/datasources', dsBody(uniq('e2e-acl-ds-')))
  expect(res.status(), await res.text()).toBe(201)
  return (await res.json()) as DatasourceDetail
}

/** Admin's full view of a datasource (including `sync`), for before / after comparison. */
function datasourceSnapshot(admin: Api, id: number): Promise<DatasourceDetail> {
  return getDatasource(admin, id)
}

for (const role of ROLES) {
  test.describe(`PRD §2.3 越权：${role} 会话 (#36)`, () => {
    let admin: Api
    let caller: Api

    test.beforeEach(async () => {
      admin = await Api.admin()
      const u = await seedUser(admin, role, 'e2e-acl-')
      caller = await Api.login(u.username, u.password)
    })

    test.afterEach(async () => {
      await caller.dispose()
      await admin.dispose()
    })

    // ---------- users (#31) ----------

    test(`#36 §2.3 ${role} POST /api/users → 403，用户未创建`, async () => {
      const username = uniq('e2e-acl-new-')
      await expectError(
        await caller.post('/api/users', { username, displayName: 'x', role: 'VIEWER', password: 'e2e-Passw0rd-1' }),
        403,
        'FORBIDDEN',
      )
      const list = await (await admin.get(`/api/users?q=${encodeURIComponent(username)}`)).json()
      expect(list.total).toBe(0)
    })

    test(`#36 §2.3 ${role} PUT /api/users/{id} → 403，用户不变`, async () => {
      const target = await seedUser(admin, 'VIEWER', 'e2e-acl-t-')
      const before = await snapshot(admin, target.id)
      await expectError(
        await caller.put(`/api/users/${target.id}`, { displayName: '被改了', role: 'ADMIN', version: before.version }),
        403,
        'FORBIDDEN',
      )
      expect(await snapshot(admin, target.id)).toEqual(before)
    })

    test(`#36 §2.3 ${role} DELETE /api/users/{id} → 403，用户还在`, async () => {
      const target = await seedUser(admin, 'VIEWER', 'e2e-acl-t-')
      const before = await snapshot(admin, target.id)
      await expectError(await caller.delete(`/api/users/${target.id}`), 403, 'FORBIDDEN')
      expect(await snapshot(admin, target.id)).toEqual(before)
    })

    test(`#36 §2.3 ${role} POST /api/users/{id}/reset-password → 403，旧密码仍有效`, async () => {
      const target = await seedUser(admin, 'VIEWER', 'e2e-acl-t-')
      const targetSession = await Api.login(target.username, target.password)
      const before = await snapshot(admin, target.id)
      await expectError(
        await caller.post(`/api/users/${target.id}/reset-password`, { newPassword: 'e2e-Hijack-Passw0rd' }),
        403,
        'FORBIDDEN',
      )
      expect(await snapshot(admin, target.id)).toEqual(before)
      // Sessions were not revoked and the old password still works.
      expect((await targetSession.get('/api/auth/me')).status()).toBe(200)
      const fresh = await Api.anonymous()
      expect((await fresh.tryLogin(target.username, target.password)).status()).toBe(200)
      await fresh.dispose()
      await targetSession.dispose()
    })

    test(`#36 §2.3 ${role} POST /api/users/{id}/enable → 403，仍是禁用`, async () => {
      const target = await seedUser(admin, 'VIEWER', 'e2e-acl-t-')
      expect((await admin.post(`/api/users/${target.id}/disable`)).status()).toBe(200)
      const before = await snapshot(admin, target.id)
      expect(before.enabled).toBe(false)
      await expectError(await caller.post(`/api/users/${target.id}/enable`), 403, 'FORBIDDEN')
      expect(await snapshot(admin, target.id)).toEqual(before)
    })

    test(`#36 §2.3 ${role} POST /api/users/{id}/disable → 403，仍是启用`, async () => {
      const target = await seedUser(admin, 'VIEWER', 'e2e-acl-t-')
      const before = await snapshot(admin, target.id)
      expect(before.enabled).toBe(true)
      await expectError(await caller.post(`/api/users/${target.id}/disable`), 403, 'FORBIDDEN')
      expect(await snapshot(admin, target.id)).toEqual(before)
    })

    // ---------- datasources (#33 connection test; #34 CRUD) ----------

    test(`#36 §2.3 ${role} POST /api/datasources/connection-test → 403`, async () => {
      const { expected: _e, ...conn } = samplePg('reader')
      await expectError(await caller.post('/api/datasources/connection-test', conn), 403, 'FORBIDDEN')
    })

    test(`#36 §2.3 / US-84 ${role} POST /api/datasources → 403，数据源未创建`, async () => {
      const name = uniq('e2e-acl-ds-')
      await expectError(await caller.post('/api/datasources', dsBody(name)), 403, 'FORBIDDEN')
      const list = await (await admin.get(`/api/datasources?q=${encodeURIComponent(name)}`)).json()
      expect(list.total).toBe(0)
    })

    test(`#36 §2.3 ${role} PUT /api/datasources/{id} → 403，数据源不变`, async () => {
      const ds = await createDatasource(admin)
      // Wait for the automatic sync after create, so `sync` only changes if the request triggered one.
      const before = await waitForSyncSettled(admin, ds.id)
      const { expected: _e, password: _p, ...conn } = samplePg('reader')
      await expectError(
        await caller.put(`/api/datasources/${ds.id}`, { ...conn, name: '被改了', timezone: 'UTC', version: before.version }),
        403,
        'FORBIDDEN',
      )
      expect(await datasourceSnapshot(admin, ds.id)).toEqual(before)
    })

    test(`#36 §2.3 ${role} DELETE /api/datasources/{id} → 403，数据源还在`, async () => {
      const ds = await createDatasource(admin)
      // Wait for the automatic sync after create, so `sync` only changes if the request triggered one.
      const before = await waitForSyncSettled(admin, ds.id)
      await expectError(await caller.delete(`/api/datasources/${ds.id}`), 403, 'FORBIDDEN')
      expect(await datasourceSnapshot(admin, ds.id)).toEqual(before)
    })

    test(`#149 §2.3 ${role} POST /api/datasources/{id}/sync → 403，数据源与同步状态不变`, async () => {
      const ds = await createDatasource(admin)
      const before = await waitForSyncSettled(admin, ds.id)
      const tablesBefore = await (await admin.get(`/api/datasources/${ds.id}/tables`)).json()
      await expectError(await caller.post(`/api/datasources/${ds.id}/sync`), 403, 'FORBIDDEN')
      expect(await datasourceSnapshot(admin, ds.id)).toEqual(before)
      expect(await (await admin.get(`/api/datasources/${ds.id}/tables`)).json()).toEqual(tablesBefore)
    })
  })
}

// ---------- US-15: the same write endpoints with type = MYSQL (#103) ----------

function mysqlBody(name: string) {
  const { expected: _e, ...conn } = sampleMysql('reader')
  return { name, ...conn, timezone: 'Asia/Shanghai' }
}

async function createMysqlDatasource(admin: Api): Promise<DatasourceDetail> {
  const res = await admin.post('/api/datasources', mysqlBody(uniq('e2e-acl-my-')))
  expect(res.status(), await res.text()).toBe(201)
  return (await res.json()) as DatasourceDetail
}

for (const role of ROLES) {
  test.describe(`PRD §2.3 越权：${role} 会话，MySQL 数据源 (#103)`, () => {
    let admin: Api
    let caller: Api

    test.beforeEach(async () => {
      admin = await Api.admin()
      const u = await seedUser(admin, role, 'e2e-acl-')
      caller = await Api.login(u.username, u.password)
    })

    test.afterEach(async () => {
      await caller.dispose()
      await admin.dispose()
    })

    test(`#103 §2.3 ${role} POST /api/datasources/connection-test（type=MYSQL）→ 403`, async () => {
      const { expected: _e, ...conn } = sampleMysql('reader')
      await expectError(await caller.post('/api/datasources/connection-test', conn), 403, 'FORBIDDEN')
    })

    test(`#103 §2.3 ${role} POST /api/datasources（type=MYSQL）→ 403，数据源未创建`, async () => {
      const name = uniq('e2e-acl-my-')
      await expectError(await caller.post('/api/datasources', mysqlBody(name)), 403, 'FORBIDDEN')
      const list = await (await admin.get(`/api/datasources?q=${encodeURIComponent(name)}`)).json()
      expect(list.total).toBe(0)
    })

    test(`#103 §2.3 ${role} PUT /api/datasources/{id}（MySQL 数据源）→ 403，数据源不变`, async () => {
      const ds = await createMysqlDatasource(admin)
      // Wait for the automatic sync after create, so `sync` only changes if the request triggered one.
      const before = await waitForSyncSettled(admin, ds.id)
      const { expected: _e, password: _p, ...conn } = sampleMysql('reader')
      await expectError(
        await caller.put(`/api/datasources/${ds.id}`, { ...conn, name: '被改了', timezone: 'UTC', version: before.version }),
        403,
        'FORBIDDEN',
      )
      expect(await datasourceSnapshot(admin, ds.id)).toEqual(before)
    })

    test(`#103 §2.3 ${role} DELETE /api/datasources/{id}（MySQL 数据源）→ 403，数据源还在`, async () => {
      const ds = await createMysqlDatasource(admin)
      // Wait for the automatic sync after create, so `sync` only changes if the request triggered one.
      const before = await waitForSyncSettled(admin, ds.id)
      await expectError(await caller.delete(`/api/datasources/${ds.id}`), 403, 'FORBIDDEN')
      expect(await datasourceSnapshot(admin, ds.id)).toEqual(before)
    })

    test(`#149 §2.3 ${role} POST /api/datasources/{id}/sync（MySQL 数据源）→ 403，数据源与同步状态不变`, async () => {
      const ds = await createMysqlDatasource(admin)
      const before = await waitForSyncSettled(admin, ds.id)
      const tablesBefore = await (await admin.get(`/api/datasources/${ds.id}/tables`)).json()
      await expectError(await caller.post(`/api/datasources/${ds.id}/sync`), 403, 'FORBIDDEN')
      expect(await datasourceSnapshot(admin, ds.id)).toEqual(before)
      expect(await (await admin.get(`/api/datasources/${ds.id}/tables`)).json()).toEqual(tablesBefore)
    })
  })
}

test.describe('PRD §2.3 通用 (#36)', () => {
  test('#36 §2.3 未登录且不带 CSRF Token 的 POST → 403 CSRF_INVALID', async () => {
    const anon = await Api.anonymous()
    const res = await anon.ctx.post('/api/users', {
      data: { username: 'nobody', displayName: 'x', role: 'VIEWER', password: 'e2e-Passw0rd-1' },
    })
    await expectError(res, 403, 'CSRF_INVALID')
    await anon.dispose()
  })

  test('#36 §2.3 未登录（带有效 CSRF Token）调写接口 → 401 UNAUTHENTICATED', async () => {
    const anon = await Api.anonymous()
    await anon.refreshCsrf()
    await expectError(
      await anon.post('/api/users', { username: uniq('e2e-anon-'), displayName: 'x', role: 'VIEWER', password: 'e2e-Passw0rd-1' }),
      401,
      'UNAUTHENTICATED',
    )
    const { expected: _e, ...conn } = samplePg('reader')
    await expectError(await anon.post('/api/datasources/connection-test', conn), 401, 'UNAUTHENTICATED')
    await anon.dispose()
  })

  test('#36 §2.3 角色受限的读接口：VIEWER 读用户列表 403，EDITOR 读用户列表 403', async () => {
    const admin = await Api.admin()
    for (const role of ROLES) {
      const u = await seedUser(admin, role, 'e2e-acl-')
      const s = await Api.login(u.username, u.password)
      await expectError(await s.get('/api/users'), 403, 'FORBIDDEN')
      await s.dispose()
    }
    await admin.dispose()
  })

  test('#36 §2.3 VIEWER 读数据源列表、详情 403；EDITOR 可读（只读）', async () => {
    const admin = await Api.admin()
    const ds = await createDatasource(admin)
    const viewer = await seedUser(admin, 'VIEWER', 'e2e-acl-')
    const v = await Api.login(viewer.username, viewer.password)
    await expectError(await v.get('/api/datasources'), 403, 'FORBIDDEN')
    await expectError(await v.get(`/api/datasources/${ds.id}`), 403, 'FORBIDDEN')
    await v.dispose()

    const editor = await seedUser(admin, 'EDITOR', 'e2e-acl-')
    await grantDatasource(admin, ds.id, [editor.id])
    const e = await Api.login(editor.username, editor.password)
    expect((await e.get('/api/datasources')).status()).toBe(200)
    const detail = await e.get(`/api/datasources/${ds.id}`)
    expect(detail.status()).toBe(200)
    expect(await detail.json()).toMatchObject({ id: ds.id, passwordSet: true })
    await e.dispose()
    await admin.dispose()
  })
})

test.describe('PRD §2.3 元数据同步与表预览越权 (#149)', () => {
  test('#149 §2.3 VIEWER 调表结构树和表预览 → 403；EDITOR 可读（PG、MySQL）', async () => {
    const admin = await Api.admin()
    const pg = await createDatasource(admin)
    const my = await createMysqlDatasource(admin)
    await waitForSyncSettled(admin, pg.id)
    await waitForSyncSettled(admin, my.id)

    const viewer = await seedUser(admin, 'VIEWER', 'e2e-acl-')
    const v = await Api.login(viewer.username, viewer.password)
    const editor = await seedUser(admin, 'EDITOR', 'e2e-acl-')
    for (const id of [pg.id, my.id]) await grantDatasource(admin, id, [editor.id])
    const e = await Api.login(editor.username, editor.password)

    for (const [id, schema] of [
      [pg.id, EXPECTED.schema.pg],
      [my.id, EXPECTED.schema.mysql],
    ] as const) {
      const q = `schema=${encodeURIComponent(schema)}&table=regions`
      await expectError(await v.get(`/api/datasources/${id}/tables`), 403, 'FORBIDDEN')
      await expectError(await v.get(`/api/datasources/${id}/columns?${q}`), 403, 'FORBIDDEN')
      await expectError(await v.get(`/api/datasources/${id}/table-preview?${q}`), 403, 'FORBIDDEN')

      const tables = await e.get(`/api/datasources/${id}/tables`)
      expect(tables.status(), await tables.text()).toBe(200)
      expect(((await tables.json()) as { total: number }).total).toBe(Object.keys(EXPECTED.tables).length)

      const cols = await e.get(`/api/datasources/${id}/columns?${q}`)
      expect(cols.status(), await cols.text()).toBe(200)
      expect((await cols.json()) as unknown[]).toHaveLength(EXPECTED.tables.regions.columns.length)

      const preview = await e.get(`/api/datasources/${id}/table-preview?${q}`)
      expect(preview.status(), await preview.text()).toBe(200)
      expect(((await preview.json()) as { rowCount: number }).rowCount).toBe(EXPECTED.tables.regions.rows)
    }

    await v.dispose()
    await e.dispose()
    await admin.dispose()
  })

  test('#149 §2.3 未登录调元数据同步（带 CSRF）、表结构树和表预览 → 401 UNAUTHENTICATED，数据不变', async () => {
    const admin = await Api.admin()
    const ds = await createDatasource(admin)
    const before = await waitForSyncSettled(admin, ds.id)
    const q = `schema=${encodeURIComponent(EXPECTED.schema.pg)}&table=regions`

    const anon = await Api.anonymous()
    await anon.refreshCsrf()
    await expectError(await anon.post(`/api/datasources/${ds.id}/sync`), 401, 'UNAUTHENTICATED')
    expect(await datasourceSnapshot(admin, ds.id)).toEqual(before)

    await expectError(await anon.get(`/api/datasources/${ds.id}/tables`), 401, 'UNAUTHENTICATED')
    await expectError(await anon.get(`/api/datasources/${ds.id}/columns?${q}`), 401, 'UNAUTHENTICATED')
    await expectError(await anon.get(`/api/datasources/${ds.id}/table-preview?${q}`), 401, 'UNAUTHENTICATED')

    await anon.dispose()
    await admin.dispose()
  })

  test('#149 §2.3 未登录且不带 CSRF 调 POST /api/datasources/{id}/sync → 403 CSRF_INVALID，数据不变', async () => {
    const admin = await Api.admin()
    const ds = await createDatasource(admin)
    const before = await waitForSyncSettled(admin, ds.id)

    const anon = await Api.anonymous()
    await expectError(await anon.ctx.post(`/api/datasources/${ds.id}/sync`), 403, 'CSRF_INVALID')
    expect(await datasourceSnapshot(admin, ds.id)).toEqual(before)

    await anon.dispose()
    await admin.dispose()
  })
})

async function datasetSnapshot(api: Api, id: number): Promise<DatasetDto> {
  const res = await api.get(`/api/datasets/${id}`)
  expect(res.status(), await res.text()).toBe(200)
  return (await res.json()) as DatasetDto
}

async function chartSnapshot(api: Api, id: number): Promise<ChartDto> {
  const res = await api.get(`/api/charts/${id}`)
  expect(res.status(), await res.text()).toBe(200)
  return (await res.json()) as ChartDto
}

function datasetUpdateBody(before: DatasetDto) {
  return {
    name: '被改了',
    description: '越权修改',
    fields: before.fields.map((f) => ({
      id: f.id,
      displayName: f.displayName,
      role: f.role,
      defaultAggregation: f.role === 'MEASURE' ? f.defaultAggregation : null,
      hidden: f.hidden,
      description: f.description,
    })),
    version: before.version,
  }
}

function chartUpdateBody(before: ChartDto) {
  return {
    name: '被改了',
    description: '越权修改',
    spec: before.spec,
    version: before.version,
  }
}

test.describe('PRD §2.3 数据集与图表越权：VIEWER 会话 (#149)', () => {
  let admin: Api
  let viewer: Api
  let dsId: number
  let schema: string
  let dataset: DatasetDto
  let chart: ChartDto

  test.beforeEach(async () => {
    admin = await Api.admin()
    const v = await seedUser(admin, 'VIEWER', 'e2e-acl-v-')
    viewer = await Api.login(v.username, v.password)
    const ds = await createSyncedSampleDatasource(admin, 'pg', 'e2e-acl-v-')
    dsId = ds.id
    schema = ds.schema
    dataset = await createTableDatasetApi(admin, dsId, schema, 'sales_orders', uniq('e2e-acl-dset-'))
    chart = await createRegionAmountBarChartApi(admin, dataset, uniq('e2e-acl-chart-'))
  })

  test.afterEach(async () => {
    await viewer.dispose()
    await admin.dispose()
  })

  test('#149 §2.3 VIEWER POST /api/datasets → 403，数据集未创建', async () => {
    const name = uniq('e2e-acl-v-dset-')
    await expectError(
      await viewer.post('/api/datasets', { name, datasourceId: dsId, schema, table: 'regions' }),
      403,
      'FORBIDDEN',
    )
    const list = await (await admin.get(`/api/datasets?q=${encodeURIComponent(name)}`)).json()
    expect(list.total).toBe(0)
  })

  test('#149 §2.3 VIEWER PUT /api/datasets/{id} → 403，数据集不变', async () => {
    const before = await datasetSnapshot(admin, dataset.id)
    await expectError(await viewer.put(`/api/datasets/${dataset.id}`, datasetUpdateBody(before)), 403, 'FORBIDDEN')
    expect(await datasetSnapshot(admin, dataset.id)).toEqual(before)
  })

  test('#149 §2.3 VIEWER DELETE /api/datasets/{id} → 403，数据集还在', async () => {
    const unused = await createTableDatasetApi(admin, dsId, schema, 'regions', uniq('e2e-acl-del-dset-'))
    const before = await datasetSnapshot(admin, unused.id)
    await expectError(await viewer.delete(`/api/datasets/${unused.id}`), 403, 'FORBIDDEN')
    expect(await datasetSnapshot(admin, unused.id)).toEqual(before)
  })

  test('#149 §2.3 VIEWER 调数据集列表、详情、数据集预览 → 403', async () => {
    await expectError(await viewer.get('/api/datasets'), 403, 'FORBIDDEN')
    await expectError(await viewer.get(`/api/datasets/${dataset.id}`), 403, 'FORBIDDEN')
    await expectError(await viewer.get(`/api/datasets/${dataset.id}/preview`), 403, 'FORBIDDEN')
  })

  test('#149 §2.3 VIEWER POST /api/charts → 403，图表未创建', async () => {
    const name = uniq('e2e-acl-v-chart-')
    await expectError(
      await viewer.post('/api/charts', { name, spec: buildRegionAmountBarSpec(dataset) }),
      403,
      'FORBIDDEN',
    )
    const list = await (await admin.get(`/api/charts?q=${encodeURIComponent(name)}`)).json()
    expect(list.total).toBe(0)
  })

  test('#149 §2.3 VIEWER PUT /api/charts/{id} → 403，图表不变', async () => {
    const before = await chartSnapshot(admin, chart.id)
    await expectError(await viewer.put(`/api/charts/${chart.id}`, chartUpdateBody(before)), 403, 'FORBIDDEN')
    expect(await chartSnapshot(admin, chart.id)).toEqual(before)
  })

  test('#149 §2.3 VIEWER DELETE /api/charts/{id} → 403，图表还在', async () => {
    const before = await chartSnapshot(admin, chart.id)
    await expectError(await viewer.delete(`/api/charts/${chart.id}`), 403, 'FORBIDDEN')
    expect(await chartSnapshot(admin, chart.id)).toEqual(before)
  })

  test('#149 §2.3 VIEWER POST /api/charts/preview → 403', async () => {
    await expectError(
      await viewer.post('/api/charts/preview', { spec: buildRegionAmountBarSpec(dataset) }),
      403,
      'FORBIDDEN',
    )
  })

  test('#149 §2.3 VIEWER 调 GET /api/charts、/api/charts/{id} 与 /api/charts/{id}/data → 200', async () => {
    await openToAll(admin, 'charts', chart)
    const listRes = await viewer.get(`/api/charts?q=${encodeURIComponent(chart.name)}`)
    expect(listRes.status(), await listRes.text()).toBe(200)
    expect(((await listRes.json()) as { total: number }).total).toBe(1)

    const detailRes = await viewer.get(`/api/charts/${chart.id}`)
    expect(detailRes.status(), await detailRes.text()).toBe(200)
    expect(((await detailRes.json()) as ChartDto).id).toBe(chart.id)

    const dataRes = await viewer.get(`/api/charts/${chart.id}/data`)
    expect(dataRes.status(), await dataRes.text()).toBe(200)
    const data = (await dataRes.json()) as QueryResultDto
    expectRegionAmountQueryResult(data, 'VIEWER GET /api/charts/{id}/data')
  })
})

test.describe('PRD §2.3 数据集与图表所有权越权：非所有者 EDITOR 会话 (#149)', () => {
  let admin: Api
  let owner: Api
  let otherEditor: Api
  let dsId: number
  let schema: string
  let ownerDataset: DatasetDto
  let ownerChart: ChartDto

  test.beforeEach(async () => {
    admin = await Api.admin()
    const u1 = await seedUser(admin, 'EDITOR', 'e2e-acl-own-')
    const u2 = await seedUser(admin, 'EDITOR', 'e2e-acl-oth-')
    owner = await Api.login(u1.username, u1.password)
    otherEditor = await Api.login(u2.username, u2.password)

    const ds = await createSyncedSampleDatasource(admin, 'pg', 'e2e-acl-e-')
    dsId = ds.id
    schema = ds.schema
    ownerDataset = await createTableDatasetApi(owner, dsId, schema, 'sales_orders', uniq('e2e-acl-own-dset-'))
    ownerChart = await createRegionAmountBarChartApi(owner, ownerDataset, uniq('e2e-acl-own-chart-'))
  })

  test.afterEach(async () => {
    await otherEditor.dispose()
    await owner.dispose()
    await admin.dispose()
  })

  test('#149 §2.3 非所有者 EDITOR PUT /api/datasets/{id} → 403，数据集不变', async () => {
    const before = await datasetSnapshot(admin, ownerDataset.id)
    await expectError(
      await otherEditor.put(`/api/datasets/${ownerDataset.id}`, datasetUpdateBody(before)),
      403,
      'FORBIDDEN',
    )
    expect(await datasetSnapshot(admin, ownerDataset.id)).toEqual(before)
  })

  test('#149 §2.3 非所有者 EDITOR DELETE /api/datasets/{id} → 403，数据集还在', async () => {
    const unused = await createTableDatasetApi(owner, dsId, schema, 'regions', uniq('e2e-acl-own-del-'))
    const before = await datasetSnapshot(admin, unused.id)
    await expectError(await otherEditor.delete(`/api/datasets/${unused.id}`), 403, 'FORBIDDEN')
    expect(await datasetSnapshot(admin, unused.id)).toEqual(before)
  })

  test('#149 §2.3 非所有者 EDITOR PUT /api/charts/{id} → 403，图表不变', async () => {
    await openToAll(owner, 'charts', ownerChart)
    const before = await chartSnapshot(admin, ownerChart.id)
    await expectError(
      await otherEditor.put(`/api/charts/${ownerChart.id}`, chartUpdateBody(before)),
      403,
      'FORBIDDEN',
    )
    expect(await chartSnapshot(admin, ownerChart.id)).toEqual(before)
  })

  test('#149 §2.3 非所有者 EDITOR DELETE /api/charts/{id} → 403，图表还在', async () => {
    await openToAll(owner, 'charts', ownerChart)
    const before = await chartSnapshot(admin, ownerChart.id)
    await expectError(await otherEditor.delete(`/api/charts/${ownerChart.id}`), 403, 'FORBIDDEN')
    expect(await chartSnapshot(admin, ownerChart.id)).toEqual(before)
  })

  test('#149 §2.3 非所有者 EDITOR 可读/预览他人数据集并预览图表 → 200', async () => {
    const dsPreview = await otherEditor.get(`/api/datasets/${ownerDataset.id}/preview`)
    expect(dsPreview.status(), await dsPreview.text()).toBe(200)
    expect(((await dsPreview.json()) as QueryResultDto).rowCount).toBe(100)

    const chartPreview = await otherEditor.post('/api/charts/preview', {
      spec: buildRegionAmountBarSpec(ownerDataset),
    })
    expect(chartPreview.status(), await chartPreview.text()).toBe(200)
    expectRegionAmountQueryResult((await chartPreview.json()) as QueryResultDto, '非所有者 EDITOR POST /api/charts/preview')
  })
})

test.describe('PRD §2.3 数据集与图表未登录校验 (#149)', () => {
  test('#149 §2.3 未登录（带有效 CSRF）调数据集与图表全部读写接口 → 401 UNAUTHENTICATED，数据不变', async () => {
    const admin = await Api.admin()
    const ds = await createSyncedSampleDatasource(admin, 'pg', 'e2e-acl-anon-')
    const dataset = await createTableDatasetApi(admin, ds.id, ds.schema, 'sales_orders', uniq('e2e-acl-anon-dset-'))
    const unused = await createTableDatasetApi(admin, ds.id, ds.schema, 'regions', uniq('e2e-acl-anon-del-'))
    const chart = await createRegionAmountBarChartApi(admin, dataset, uniq('e2e-acl-anon-chart-'))

    const datasetBefore = await datasetSnapshot(admin, dataset.id)
    const unusedBefore = await datasetSnapshot(admin, unused.id)
    const chartBefore = await chartSnapshot(admin, chart.id)

    const anon = await Api.anonymous()
    await anon.refreshCsrf()

    // Datasets
    const newDatasetName = uniq('e2e-anon-new-dset-')
    await expectError(await anon.get('/api/datasets'), 401, 'UNAUTHENTICATED')
    await expectError(
      await anon.post('/api/datasets', { name: newDatasetName, datasourceId: ds.id, schema: ds.schema, table: 'regions' }),
      401,
      'UNAUTHENTICATED',
    )
    await expectError(await anon.get(`/api/datasets/${dataset.id}`), 401, 'UNAUTHENTICATED')
    await expectError(await anon.put(`/api/datasets/${dataset.id}`, datasetUpdateBody(datasetBefore)), 401, 'UNAUTHENTICATED')
    await expectError(await anon.delete(`/api/datasets/${unused.id}`), 401, 'UNAUTHENTICATED')
    await expectError(await anon.get(`/api/datasets/${dataset.id}/preview`), 401, 'UNAUTHENTICATED')

    // Charts
    const newChartName = uniq('e2e-anon-new-chart-')
    await expectError(await anon.get('/api/charts'), 401, 'UNAUTHENTICATED')
    await expectError(
      await anon.post('/api/charts', { name: newChartName, spec: buildRegionAmountBarSpec(dataset) }),
      401,
      'UNAUTHENTICATED',
    )
    await expectError(
      await anon.post('/api/charts/preview', { spec: buildRegionAmountBarSpec(dataset) }),
      401,
      'UNAUTHENTICATED',
    )
    await expectError(await anon.get(`/api/charts/${chart.id}`), 401, 'UNAUTHENTICATED')
    await expectError(await anon.put(`/api/charts/${chart.id}`, chartUpdateBody(chartBefore)), 401, 'UNAUTHENTICATED')
    await expectError(await anon.delete(`/api/charts/${chart.id}`), 401, 'UNAUTHENTICATED')
    await expectError(await anon.get(`/api/charts/${chart.id}/data`), 401, 'UNAUTHENTICATED')

    // Confirm nothing was created, modified, or deleted.
    expect(((await (await admin.get(`/api/datasets?q=${encodeURIComponent(newDatasetName)}`)).json()) as { total: number }).total).toBe(0)
    expect(((await (await admin.get(`/api/charts?q=${encodeURIComponent(newChartName)}`)).json()) as { total: number }).total).toBe(0)
    expect(await datasetSnapshot(admin, dataset.id)).toEqual(datasetBefore)
    expect(await datasetSnapshot(admin, unused.id)).toEqual(unusedBefore)
    expect(await chartSnapshot(admin, chart.id)).toEqual(chartBefore)

    await anon.dispose()
    await admin.dispose()
  })

  test('#149 §2.3 未登录且不带 CSRF 调数据集与图表写/POST 接口 → 403 CSRF_INVALID，数据不变', async () => {
    const admin = await Api.admin()
    const ds = await createSyncedSampleDatasource(admin, 'pg', 'e2e-acl-csrf-')
    const dataset = await createTableDatasetApi(admin, ds.id, ds.schema, 'sales_orders', uniq('e2e-acl-csrf-dset-'))
    const unused = await createTableDatasetApi(admin, ds.id, ds.schema, 'regions', uniq('e2e-acl-csrf-del-'))
    const chart = await createRegionAmountBarChartApi(admin, dataset, uniq('e2e-acl-csrf-chart-'))

    const datasetBefore = await datasetSnapshot(admin, dataset.id)
    const unusedBefore = await datasetSnapshot(admin, unused.id)
    const chartBefore = await chartSnapshot(admin, chart.id)

    const anon = await Api.anonymous()
    await expectError(
      await anon.ctx.post('/api/datasets', {
        data: { name: uniq('e2e-csrf-dset-'), datasourceId: ds.id, schema: ds.schema, table: 'regions' },
      }),
      403,
      'CSRF_INVALID',
    )
    await expectError(
      await anon.ctx.put(`/api/datasets/${dataset.id}`, { data: datasetUpdateBody(datasetBefore) }),
      403,
      'CSRF_INVALID',
    )
    await expectError(await anon.ctx.delete(`/api/datasets/${unused.id}`), 403, 'CSRF_INVALID')
    await expectError(
      await anon.ctx.post('/api/charts', { data: { name: uniq('e2e-csrf-chart-'), spec: buildRegionAmountBarSpec(dataset) } }),
      403,
      'CSRF_INVALID',
    )
    await expectError(
      await anon.ctx.post('/api/charts/preview', { data: { spec: buildRegionAmountBarSpec(dataset) } }),
      403,
      'CSRF_INVALID',
    )
    await expectError(
      await anon.ctx.put(`/api/charts/${chart.id}`, { data: chartUpdateBody(chartBefore) }),
      403,
      'CSRF_INVALID',
    )
    await expectError(await anon.ctx.delete(`/api/charts/${chart.id}`), 403, 'CSRF_INVALID')

    expect(await datasetSnapshot(admin, dataset.id)).toEqual(datasetBefore)
    expect(await datasetSnapshot(admin, unused.id)).toEqual(unusedBefore)
    expect(await chartSnapshot(admin, chart.id)).toEqual(chartBefore)

    await anon.dispose()
    await admin.dispose()
  })
})

// ---------- Sprint 4 Batch 1: SQL datasets & field values (#190) ----------

const VALID_PG_SQL = 'SELECT region, amount FROM "sample"."sales_orders"'
const UPDATED_PG_SQL = 'SELECT region, category, amount FROM "sample"."sales_orders"'

for (const role of ROLES) {
  test.describe(`PRD §2.3 SQL 数据集越权：${role} 会话 (#190)`, () => {
    let admin: Api
    let caller: Api
    let dsId: number
    let sqlDataset: DatasetDto

    test.beforeEach(async () => {
      admin = await Api.admin()
      const u = await seedUser(admin, role, 'e2e-acl-sql-')
      caller = await Api.login(u.username, u.password)
      const ds = await createSyncedSampleDatasource(admin, 'pg', 'e2e-acl-sql-')
      dsId = ds.id
      sqlDataset = await createSqlDatasetApi(admin, dsId, VALID_PG_SQL, uniq('e2e-acl-sql-dset-'))
    })

    test.afterEach(async () => {
      await caller.dispose()
      await admin.dispose()
    })

    test(`#190 §2.3 / US-33 ${role} POST /api/datasets/sql → 403，SQL 数据集未创建`, async () => {
      const name = uniq('e2e-acl-sql-new-')
      await expectError(
        await caller.post('/api/datasets/sql', { name, datasourceId: dsId, sql: VALID_PG_SQL }),
        403,
        'FORBIDDEN',
      )
      const list = (await (await admin.get(`/api/datasets?q=${encodeURIComponent(name)}`)).json()) as {
        total: number
      }
      expect(list.total).toBe(0)
    })

    test(`#190 §2.3 / US-33 ${role} POST /api/datasets/sql/dry-run → 403`, async () => {
      await expectError(
        await caller.post('/api/datasets/sql/dry-run', { datasourceId: dsId, sql: VALID_PG_SQL }),
        403,
        'FORBIDDEN',
      )
    })

    test(`#190 §2.3 / US-33 ${role} PUT /api/datasets/{id}/sql → 403，SQL 数据集不变`, async () => {
      const before = await datasetSnapshot(admin, sqlDataset.id)
      await expectError(
        await caller.put(`/api/datasets/${sqlDataset.id}/sql`, { sql: UPDATED_PG_SQL, version: before.version }),
        403,
        'FORBIDDEN',
      )
      expect(await datasetSnapshot(admin, sqlDataset.id)).toEqual(before)
    })
  })
}

test.describe('PRD §2.3 SQL 数据集与字段取值枚举未登录及角色校验 (#190)', () => {
  test('#190 §2.3 / US-33 / US-35 未登录（带有效 CSRF）调 SQL 数据集写接口与字段取值枚举 → 401 UNAUTHENTICATED，数据不变', async () => {
    const admin = await Api.admin()
    const ds = await createSyncedSampleDatasource(admin, 'pg', 'e2e-acl-s4-anon-')
    const tableDataset = await createTableDatasetApi(admin, ds.id, ds.schema, 'sales_orders', uniq('e2e-acl-s4-tbl-'))
    const sqlDataset = await createSqlDatasetApi(admin, ds.id, VALID_PG_SQL, uniq('e2e-acl-s4-sql-'))
    const tableRegion = tableDataset.fields.find((f) => f.columnName === 'region')!
    const sqlRegion = sqlDataset.fields.find((f) => f.columnName === 'region')!

    const sqlBefore = await datasetSnapshot(admin, sqlDataset.id)
    const newSqlName = uniq('e2e-anon-new-sql-')

    const anon = await Api.anonymous()
    await anon.refreshCsrf()

    await expectError(
      await anon.post('/api/datasets/sql', { name: newSqlName, datasourceId: ds.id, sql: VALID_PG_SQL }),
      401,
      'UNAUTHENTICATED',
    )
    await expectError(
      await anon.post('/api/datasets/sql/dry-run', { datasourceId: ds.id, sql: VALID_PG_SQL }),
      401,
      'UNAUTHENTICATED',
    )
    await expectError(
      await anon.put(`/api/datasets/${sqlDataset.id}/sql`, { sql: UPDATED_PG_SQL, version: sqlBefore.version }),
      401,
      'UNAUTHENTICATED',
    )
    await expectError(
      await anon.get(`/api/datasets/${tableDataset.id}/fields/${tableRegion.id}/values`),
      401,
      'UNAUTHENTICATED',
    )
    await expectError(
      await anon.get(`/api/datasets/${sqlDataset.id}/fields/${sqlRegion.id}/values`),
      401,
      'UNAUTHENTICATED',
    )

    expect(
      ((await (await admin.get(`/api/datasets?q=${encodeURIComponent(newSqlName)}`)).json()) as { total: number })
        .total,
    ).toBe(0)
    expect(await datasetSnapshot(admin, sqlDataset.id)).toEqual(sqlBefore)

    await anon.dispose()
    await admin.dispose()
  })

  test('#190 §2.3 / US-33 未登录且不带 CSRF 调 SQL 数据集写接口 → 403 CSRF_INVALID，数据不变', async () => {
    const admin = await Api.admin()
    const ds = await createSyncedSampleDatasource(admin, 'pg', 'e2e-acl-s4-csrf-')
    const sqlDataset = await createSqlDatasetApi(admin, ds.id, VALID_PG_SQL, uniq('e2e-acl-s4-csrf-sql-'))
    const sqlBefore = await datasetSnapshot(admin, sqlDataset.id)
    const newSqlName = uniq('e2e-csrf-new-sql-')

    const anon = await Api.anonymous()
    await expectError(
      await anon.ctx.post('/api/datasets/sql', {
        data: { name: newSqlName, datasourceId: ds.id, sql: VALID_PG_SQL },
      }),
      403,
      'CSRF_INVALID',
    )
    await expectError(
      await anon.ctx.post('/api/datasets/sql/dry-run', {
        data: { datasourceId: ds.id, sql: VALID_PG_SQL },
      }),
      403,
      'CSRF_INVALID',
    )
    await expectError(
      await anon.ctx.put(`/api/datasets/${sqlDataset.id}/sql`, {
        data: { sql: UPDATED_PG_SQL, version: sqlBefore.version },
      }),
      403,
      'CSRF_INVALID',
    )

    expect(
      ((await (await admin.get(`/api/datasets?q=${encodeURIComponent(newSqlName)}`)).json()) as { total: number })
        .total,
    ).toBe(0)
    expect(await datasetSnapshot(admin, sqlDataset.id)).toEqual(sqlBefore)

    await anon.dispose()
    await admin.dispose()
  })

  test('#190 §2.3 / US-35 GET /api/datasets/{id}/fields/{fieldId}/values：VIEWER → 403，非所有者 EDITOR → 200（表数据集与 SQL 数据集）', async () => {
    const admin = await Api.admin()
    const ownerUser = await seedUser(admin, 'EDITOR', 'e2e-acl-fv-own-')
    const otherEditorUser = await seedUser(admin, 'EDITOR', 'e2e-acl-fv-oth-')
    const viewerUser = await seedUser(admin, 'VIEWER', 'e2e-acl-fv-v-')

    const ownerApi = await Api.login(ownerUser.username, ownerUser.password)
    const otherEditorApi = await Api.login(otherEditorUser.username, otherEditorUser.password)
    const viewerApi = await Api.login(viewerUser.username, viewerUser.password)

    const ds = await createSyncedSampleDatasource(admin, 'pg', 'e2e-acl-fv-')
    const ownerTableDataset = await createTableDatasetApi(
      ownerApi,
      ds.id,
      ds.schema,
      'sales_orders',
      uniq('e2e-acl-fv-tbl-'),
    )
    const adminSqlDataset = await createSqlDatasetApi(admin, ds.id, VALID_PG_SQL, uniq('e2e-acl-fv-sql-'))
    const tableRegion = ownerTableDataset.fields.find((f) => f.columnName === 'region')!
    const sqlRegion = adminSqlDataset.fields.find((f) => f.columnName === 'region')!

    // VIEWER is forbidden on both table and SQL datasets.
    await expectError(
      await viewerApi.get(`/api/datasets/${ownerTableDataset.id}/fields/${tableRegion.id}/values`),
      403,
      'FORBIDDEN',
    )
    await expectError(
      await viewerApi.get(`/api/datasets/${adminSqlDataset.id}/fields/${sqlRegion.id}/values`),
      403,
      'FORBIDDEN',
    )

    // Non-owner EDITOR can read distinct field values on another user's table dataset and ADMIN's SQL dataset.
    const expectedRegions = EXPECTED.sales_orders.by_region.map((r) => r.region)
    const tblRes = await otherEditorApi.get(`/api/datasets/${ownerTableDataset.id}/fields/${tableRegion.id}/values`)
    expect(tblRes.status(), await tblRes.text()).toBe(200)
    const tblValues = (await tblRes.json()) as FieldValuesDto
    expect(tblValues.truncated).toBe(false)
    expect(tblValues.values).toHaveLength(expectedRegions.length)
    expect(new Set(tblValues.values)).toEqual(new Set(expectedRegions))

    const sqlRes = await otherEditorApi.get(
      `/api/datasets/${adminSqlDataset.id}/fields/${sqlRegion.id}/values?q=${encodeURIComponent('华东')}`,
    )
    expect(sqlRes.status(), await sqlRes.text()).toBe(200)
    const sqlValues = (await sqlRes.json()) as FieldValuesDto
    expect(sqlValues.truncated).toBe(false)
    expect(sqlValues.values).toEqual(['华东'])

    await viewerApi.dispose()
    await otherEditorApi.dispose()
    await ownerApi.dispose()
    await admin.dispose()
  })
})
