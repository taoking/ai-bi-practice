// PRD §2.3 末条：VIEWER 和 EDITOR 会话对本 Sprint 每个写接口各一条越权用例（#36）；
// 数据源写接口对 type = MYSQL 再各跑一遍（US-15，#103）；
// 元数据同步与表预览的越权用例（US-16 / US-17，#149 第一部分）。
// Each request carries a valid CSRF token and a valid body, so only the role is wrong (PRD §2.5),
// and afterwards the data is checked to be unchanged (§2.3 用例 5).
import { expect, test } from '@playwright/test'
import { Api, expectError, seedUser, type User } from '../support/api'
import { getDatasource, waitForSyncSettled, type DatasourceDetail } from '../support/datasource'
import { EXPECTED, sampleMysql, samplePg, uniq } from '../support/env'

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
