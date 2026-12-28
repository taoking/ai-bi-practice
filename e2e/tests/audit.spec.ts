// 审计日志（US-93 / AC-08，CR-005 §3，#377）：登录登出、用户操作、资源写操作、同步都能查到，
// EDITOR、VIEWER 越权被拒，审计里没有密码和 SQL 原文。
import { createHash } from 'node:crypto'
import { expect, test, type Locator, type Page } from '@playwright/test'
import { Api, expectError, PASSWORD, seedUser, type User } from '../support/api'
import {
  actionsOfRequest, AUDIT_LOGS, auditLogs, auditRowsContaining, requestIdOf, targetLogs, type AuditLogDto,
} from '../support/audit'
import {
  buildRegionAmountBarSpec, createSyncedSampleDatasource, sampleTableSqlRef, type ChartDto, type DatasetDto,
} from '../support/chart'
import { chartDataPath, DASHBOARDS, regionFilter, waitForResponse, type DashboardDto } from '../support/dashboard'
import { getDatasource, waitForSyncSettled, type DatasourceDetail } from '../support/datasource'
import { grantDatasource } from '../support/grants'
import { ADMIN, compose, ENV, metadbSql, samplePg, samplePgSql, uniq } from '../support/env'
import { SEARCH, uiLogin } from '../support/ui'
import { openToAll } from '../support/visibility'

const tag = (root: Page | Locator, id: string) => root.locator(`[data-test="${id}"]`)
const tableRows = (page: Page) => page.locator('[data-test="list-table"] .el-table__body tr.el-table__row')

/** Same fingerprint as the backend: first 16 hex digits of SHA-256. */
const fingerprint = (sql: string) => createHash('sha256').update(sql, 'utf8').digest('hex').slice(0, 16)

const actions = (rows: AuditLogDto[]) => rows.map((r) => r.action)
const events = (rows: AuditLogDto[]) => rows.map((r) => [r.action, r.details])

const asActor = (u: Pick<User, 'id' | 'username' | 'role'>) =>
  ({ type: 'USER', id: u.id, username: u.username, role: u.role }) as const

async function me(api: Api): Promise<User> {
  return (await (await api.get('/api/auth/me')).json()) as User
}

async function json<T>(res: Awaited<ReturnType<Api['get']>>, status = 200): Promise<T> {
  expect(res.status(), await res.text()).toBe(status)
  return (await res.json()) as T
}

/** Local time of the browser context (playwright.config.ts `timezoneId`), as the page prints it. */
function shanghai(iso: string): string {
  return new Date(iso).toLocaleString('sv-SE', { timeZone: 'Asia/Shanghai' })
}

test.describe('审计日志 (#377, US-93)', () => {
  let admin: Api
  let adminUser: User
  test.beforeEach(async () => {
    admin = await Api.admin()
    adminUser = await me(admin)
  })
  test.afterEach(async () => { await admin.dispose() })

  test('#377 US-93 登录成功、登录失败、登出可查；不记匹配不到的用户名；IP 取真实地址', async ({ page }) => {
    const u = await seedUser(admin, 'EDITOR', 'e2e-audit-')
    const target = { type: 'USER', id: u.id, name: u.username }

    await uiLogin(page, u.username, u.password)
    const loggedOut = waitForResponse(page, 'POST', '/api/auth/logout')
    await tag(page, 'logout').click()
    expect((await loggedOut).ok()).toBe(true)
    await expect(page).toHaveURL(/\/login/)

    const forgedIp = '203.0.113.77'
    const anonymous = await Api.anonymous({ 'X-Forwarded-For': forgedIp, 'X-Real-IP': forgedIp })
    const wrongPassword = uniq('wrong-Passw0rd-')
    const badPassword = await anonymous.tryLogin(u.username, wrongPassword)
    await expectError(badPassword, 401, 'BAD_CREDENTIALS')
    // A password typed into the username box: no user has that name, so it must not be stored.
    const typedAsUsername = uniq('Secret-')
    const unknownUser = await anonymous.tryLogin(typedAsUsername, wrongPassword)
    await expectError(unknownUser, 401, 'BAD_CREDENTIALS')
    await json(await admin.post(`/api/users/${u.id}/disable`))
    // Right password, disabled account: one row per user and IP within the rate-limit window.
    const disabled = await anonymous.tryLogin(u.username, u.password)
    await expectError(disabled, 403, 'ACCOUNT_DISABLED')
    const disabledAgain = await anonymous.tryLogin(u.username, u.password)
    await expectError(disabledAgain, 403, 'ACCOUNT_DISABLED')
    await anonymous.dispose()

    const nobody = { type: 'ANONYMOUS', id: null, username: null, role: null }
    const rows = await auditLogs(admin, { q: u.username })
    expect(rows.map(({ action, actor, target: t, details }) => ({ action, actor, target: t, details }))).toEqual([
      { action: 'USER_CREATED', actor: asActor(adminUser), target, details: { role: 'EDITOR' } },
      { action: 'LOGIN_SUCCEEDED', actor: asActor(u), target: null, details: {} },
      { action: 'LOGOUT', actor: asActor(u), target: null, details: {} },
      { action: 'LOGIN_FAILED', actor: nobody, target, details: { reason: 'BAD_CREDENTIALS', userKnown: true } },
      { action: 'USER_DISABLED', actor: asActor(adminUser), target, details: {} },
      { action: 'LOGIN_FAILED', actor: nobody, target, details: { reason: 'ACCOUNT_DISABLED', userKnown: true } },
    ])
    expect(rows[3].requestId).toBe(requestIdOf(badPassword))
    expect(rows[5].requestId).toBe(requestIdOf(disabled))
    expect(actionsOfRequest(requestIdOf(disabledAgain))).toEqual([])

    const unknown = (await auditLogs(admin, { action: 'LOGIN_FAILED', sort: 'occurredAt,desc', size: 20 }))
      .find((r) => r.requestId === requestIdOf(unknownUser))
    expect(unknown).toMatchObject({
      actor: nobody, target: null, details: { reason: 'BAD_CREDENTIALS', userKnown: false },
    })

    // Browser and API client both come through Nginx from this host; a forged header changes nothing.
    for (const row of [...rows, unknown!]) {
      expect(row.clientIp).toMatch(/^[0-9a-f.:]+$/i)
      expect(row.clientIp).toBe(rows[0].clientIp)
    }
    for (const secret of [typedAsUsername, wrongPassword, u.password, forgedIp]) {
      expect(auditRowsContaining(secret), secret).toBe(0)
    }
  })

  test('#377 US-93 用户操作各记一行：操作者、对象、附加信息正确；用户删除后仍可查', async ({ page }) => {
    const u = await seedUser(admin, 'EDITOR', 'e2e-audit-')
    const path = `/api/users/${u.id}`
    const newPassword = uniq('New-Passw0rd-')
    const requests: string[] = []
    const run = async (res: Awaited<ReturnType<Api['get']>>, status = 200) => {
      expect(res.status(), await res.text()).toBe(status)
      requests.push(requestIdOf(res))
      return res
    }
    let version = u.version
    const update = async (displayName: string, role: string) => {
      const saved = (await (await run(await admin.put(path, { displayName, role, version }))).json()) as User
      version = saved.version
    }
    await update('审计 改名', 'EDITOR')
    await update('审计 改名', 'EDITOR')
    await update('审计 又改名', 'VIEWER')
    await run(await admin.post(`${path}/reset-password`, { newPassword }))
    await run(await admin.post(`${path}/disable`))
    await run(await admin.post(`${path}/enable`))
    // Rejected operations change nothing and leave no row.
    const stale = await admin.put(path, { displayName: '不会保存', role: 'ADMIN', version: u.version })
    await expectError(stale, 409, 'VERSION_CONFLICT')
    await run(await admin.delete(path), 204)

    const rows = await targetLogs(admin, 'USER', u.id)
    expect(events(rows)).toEqual([
      ['USER_CREATED', { role: 'EDITOR' }],
      ['USER_UPDATED', { changedFields: ['displayName'] }],
      ['USER_UPDATED', { changedFields: [] }],
      ['USER_ROLE_CHANGED', { changedFields: ['displayName', 'role'], roleFrom: 'EDITOR', roleTo: 'VIEWER' }],
      ['USER_PASSWORD_RESET', {}],
      ['USER_DISABLED', {}],
      ['USER_ENABLED', {}],
      ['USER_DELETED', {}],
    ])
    expect(rows.slice(1).map((r) => r.requestId)).toEqual(requests)
    for (const row of rows) {
      expect(row.actor).toEqual(asActor(adminUser))
      expect(row.target).toEqual({ type: 'USER', id: u.id, name: u.username })
    }
    expect(actionsOfRequest(requestIdOf(stale))).toEqual([])
    expect(auditRowsContaining(newPassword)).toBe(0)

    await test.step('页面上也能按已删除的用户名查到，对象只显示名称、不跳转', async () => {
      await uiLogin(page, ADMIN.username, ADMIN.password)
      await page.goto('/audit-logs')
      await page.locator(SEARCH).fill(u.username)
      await expect(tableRows(page)).toHaveCount(rows.length)
      await expect(tableRows(page).first()).toContainText('删除用户')
      await expect(tableRows(page).first()).toContainText(`用户「${u.username}」`)
      await expect(tag(page, 'list-table').locator('a')).toHaveCount(0)
    })
  })

  test('#377 US-93 首次启动创建管理员记为系统操作', async () => {
    const [first] = await auditLogs(admin, { action: 'USER_CREATED', targetType: 'USER', targetId: adminUser.id })
    expect(first).toMatchObject({
      actor: { type: 'SYSTEM', id: null, username: null, role: null },
      target: { type: 'USER', id: adminUser.id, name: ADMIN.username },
      clientIp: null,
      requestId: null,
      details: { role: 'ADMIN', bootstrap: true },
    })
  })

  test('#377 US-93 数据源、数据集、图表、仪表盘的写操作可查；被拒绝的操作和查看不记；没有密码和 SQL 原文', async () => {
    const editor = await seedUser(admin, 'EDITOR', 'e2e-audit-')
    const viewer = await seedUser(admin, 'VIEWER', 'e2e-audit-')
    const editorApi = await Api.login(editor.username, editor.password)
    const viewerApi = await Api.login(viewer.username, viewer.password)
    // Each marker is sent to the backend below and may not appear in any audit row.
    const secret = {
      description: uniq('desc-secret-'),
      sql: uniq('sql-secret-'),
      sqlAfter: uniq('sql-after-'),
      chartFilter: uniq('filter-secret-'),
      defaultValue: uniq('default-secret-'),
    }
    const unaudited: string[] = []
    const denied = async (res: Awaited<ReturnType<Api['get']>>, status: number, code: string) => {
      await expectError(res, status, code)
      unaudited.push(requestIdOf(res))
    }
    const viewed = async (res: Awaited<ReturnType<Api['get']>>) => {
      expect(res.status(), await res.text()).toBe(200)
      unaudited.push(requestIdOf(res))
    }

    // ---- datasource (ADMIN), saved with a writable account so that the risk is acknowledged ----
    const { expected: writerExpected, ...writer } = samplePg('writer')
    const { expected: _reader, ...reader } = samplePg('reader')
    const dsName = uniq('审计数据源-')
    const dsBody = { name: dsName, ...writer, timezone: 'UTC', description: secret.description }
    await viewed(await admin.post('/api/datasources/connection-test', writer))
    await denied(await admin.post('/api/datasources', dsBody), 422, 'DATASOURCE_WRITE_RISK_UNACKNOWLEDGED')
    await denied(await viewerApi.post('/api/datasources', dsBody), 403, 'FORBIDDEN')
    const created = await admin.post('/api/datasources', { ...dsBody, acknowledgeWriteRisk: true })
    const { id: dsId } = await json<DatasourceDetail>(created, 201)
    expect((await waitForSyncSettled(admin, dsId)).sync.status).toBe('SUCCEEDED')
    await grantDatasource(admin, dsId, [editor.id])
    const ds = await getDatasource(admin, dsId)
    const renamed = `${dsName}-改名`
    const dsUpdate = { ...reader, name: renamed, timezone: 'Asia/Shanghai', description: null }
    await json(await admin.put(`/api/datasources/${dsId}`, { ...dsUpdate, version: ds.version }))
    await denied(
      await admin.put(`/api/datasources/${dsId}`, { ...dsUpdate, version: ds.version }), 409, 'VERSION_CONFLICT',
    )

    // ---- single-table dataset, chart and dashboard (EDITOR) ----
    const schema = 'sample'
    const tableDataset = await json<DatasetDto>(
      await editorApi.post('/api/datasets', { name: uniq('审计单表-'), datasourceId: dsId, schema, table: 'sales_orders' }),
      201,
    )
    const datasetName = `${tableDataset.name}-改名`
    await json(await editorApi.put(`/api/datasets/${tableDataset.id}`, {
      name: datasetName,
      description: secret.description,
      version: tableDataset.version,
      fields: tableDataset.fields.map(({ id, displayName, role, defaultAggregation, hidden, columnName }) => ({
        id, displayName, role, defaultAggregation, hidden, description: columnName === 'region' ? secret.description : null,
      })),
    }))

    const region = tableDataset.fields.find((f) => f.columnName === 'region')!
    const spec = buildRegionAmountBarSpec(tableDataset)
    const createdChart = await json<ChartDto>(
      await editorApi.post('/api/charts', { name: uniq('审计图表-'), description: secret.description, spec }), 201,
    )
    const chart = await openToAll(editorApi, 'charts', createdChart)
    await json(await editorApi.put(`/api/charts/${chart.id}`, {
      name: chart.name,
      description: null,
      spec: { ...spec, filters: [{ fieldId: region.id, operator: 'EQ', values: [secret.chartFilter] }] },
      version: chart.version,
    }))
    await denied(
      await viewerApi.put(`/api/charts/${chart.id}`, { name: 'x', spec, version: chart.version + 1 }), 403, 'FORBIDDEN',
    )

    const layout = [{ chartId: chart.id, x: 0, y: 0, w: 6, h: 4 }]
    const createdBoard = await json<DashboardDto>(
      await editorApi.post(DASHBOARDS, { name: uniq('审计仪表盘-'), description: null, layout, filters: [] }), 201,
    )
    const board = await openToAll(editorApi, 'dashboards', createdBoard)
    await json(await editorApi.put(`${DASHBOARDS}/${board.id}`, {
      name: board.name,
      description: secret.description,
      layout: [{ ...layout[0], w: 12 }],
      filters: [{ ...regionFilter(tableDataset), defaultValues: [secret.defaultValue] }],
      version: board.version,
    }))

    // ---- SQL dataset (ADMIN) ----
    const table = sampleTableSqlRef('pg', 'sales_orders')
    const sqlBefore = `SELECT order_id, region, amount FROM ${table} WHERE region <> '${secret.sql}'`
    const sqlAfter = `SELECT order_id, channel FROM ${table} WHERE region <> '${secret.sqlAfter}'`
    await viewed(await admin.post('/api/datasets/sql/dry-run', { datasourceId: dsId, sql: sqlBefore }))
    const sqlDataset = await json<DatasetDto>(
      await admin.post('/api/datasets/sql', { name: uniq('审计SQL-'), datasourceId: dsId, sql: sqlBefore }), 201,
    )
    await json(await admin.put(`/api/datasets/${sqlDataset.id}/sql`, { sql: sqlAfter, version: sqlDataset.version }))
    await denied(
      await editorApi.put(`/api/datasets/${sqlDataset.id}/sql`, { sql: sqlAfter, version: sqlDataset.version + 1 }),
      403, 'FORBIDDEN',
    )

    // ---- reading and querying is not audited ----
    await viewed(await editorApi.post('/api/charts/preview', { spec }))
    await viewed(await viewerApi.get(`/api/charts/${chart.id}/data`))
    await viewed(await editorApi.get(`/api/charts/${chart.id}/sql`))
    await viewed(await viewerApi.post(chartDataPath(board.id, chart.id), { filterValues: [] }))
    await viewed(await admin.get(AUDIT_LOGS))

    // ---- everything is deleted again; a refused delete leaves no row ----
    await denied(await admin.delete(`/api/datasources/${dsId}`), 409, 'RESOURCE_IN_USE')
    const cipher = metadbSql(`SELECT password_ciphertext FROM datasource WHERE id = ${Number(dsId)}`)[0]
    for (const [api, path] of [
      [editorApi, `${DASHBOARDS}/${board.id}`],
      [editorApi, `/api/charts/${chart.id}`],
      [editorApi, `/api/datasets/${tableDataset.id}`],
      [admin, `/api/datasets/${sqlDataset.id}`],
      [admin, `/api/datasources/${dsId}`],
    ] as const) {
      expect((await api.delete(path)).status(), path).toBe(204)
    }

    const conn = { host: writer.host, port: writer.port, database: writer.database }
    const expectRows = async (
      type: 'DATASOURCE' | 'DATASET' | 'CHART' | 'DASHBOARD', id: number, actor: User, names: string[],
      expected: [string, Record<string, unknown>][],
    ) => {
      const rows = await targetLogs(admin, type, id)
      expect(events(rows), `${type} ${id}`).toEqual(expected)
      expect(rows.map((r) => r.target!.name)).toEqual(names)
      for (const row of rows) {
        expect(row.actor).toEqual(asActor(actor))
        expect(row.requestId).toBeTruthy()
      }
      return rows
    }

    const syncRows = { trigger: 'AUTO', runId: expect.anything() }
    const dsRows = await expectRows('DATASOURCE', dsId, adminUser, [...Array(5).fill(dsName), renamed, renamed], [
      ['DATASOURCE_CREATED', {
        type: writer.type, ...conn, username: writer.username, privilegeLevel: writerExpected.level,
      }],
      ['DATASOURCE_WRITE_RISK_ACKNOWLEDGED', {
        privilegeLevel: writerExpected.level, findingCount: writerExpected.findingCount,
      }],
      ['DATASOURCE_SYNC_STARTED', syncRows],
      ['DATASOURCE_SYNC_FINISHED', {
        ...syncRows, result: 'SUCCEEDED',
        tableCount: expect.any(Number), columnCount: expect.any(Number), truncated: false,
      }],
      ['DATASOURCE_ACCESS_CHANGED', {
        accessModeFrom: 'GRANTED', accessModeTo: 'GRANTED',
        addedUsers: [{ id: editor.id, username: editor.username }], removedUsers: [], addedCount: 1, removedCount: 0,
      }],
      ['DATASOURCE_UPDATED', {
        changedFields: ['name', 'description', 'username', 'password', 'timezone'],
        changes: {
          username: { from: writer.username, to: reader.username }, timezone: { from: 'UTC', to: 'Asia/Shanghai' },
        },
      }],
      ['DATASOURCE_DELETED', { type: writer.type }],
    ])
    // The first sync belongs to the request that created the datasource.
    expect(dsRows.slice(0, 4).map((r) => r.requestId)).toEqual(Array(4).fill(requestIdOf(created)))

    await expectRows('DATASET', tableDataset.id, editor, [tableDataset.name, datasetName, datasetName], [
      ['DATASET_CREATED', { kind: 'TABLE', datasourceId: dsId, schema, table: 'sales_orders' }],
      ['DATASET_UPDATED', { changedFields: ['name', 'description', 'fields'], changedFieldCount: 1 }],
      ['DATASET_DELETED', { kind: 'TABLE', datasourceId: dsId }],
    ])
    await expectRows('DATASET', sqlDataset.id, adminUser, Array(3).fill(sqlDataset.name), [
      ['DATASET_CREATED', {
        kind: 'SQL', datasourceId: dsId, sqlLength: sqlBefore.length, datasetSqlSha256: fingerprint(sqlBefore),
      }],
      ['DATASET_SQL_UPDATED', {
        sqlLengthFrom: sqlBefore.length, sqlLengthTo: sqlAfter.length,
        datasetSqlSha256From: fingerprint(sqlBefore), datasetSqlSha256To: fingerprint(sqlAfter),
        fieldsAdded: 1, fieldsRemoved: 2,
      }],
      ['DATASET_DELETED', { kind: 'SQL', datasourceId: dsId }],
    ])
    /** The one row that opening it to every user leaves, and none when it was created open. */
    const opened = (created: ChartDto | DashboardDto, action: string): [string, Record<string, unknown>][] =>
      created.visibility === 'ALL_USERS' ? [] : [[action, {
        visibilityFrom: 'SPECIFIC_USERS', visibilityTo: 'ALL_USERS', addedUsers: [], removedUsers: [], addedCount: 0, removedCount: 0,
      }]]
    const chartOpened = opened(createdChart, 'CHART_VISIBILITY_CHANGED')
    const boardOpened = opened(createdBoard, 'DASHBOARD_VISIBILITY_CHANGED')
    const chartInfo = { chartType: 'BAR', datasetId: tableDataset.id }
    await expectRows('CHART', chart.id, editor, Array(3 + chartOpened.length).fill(chart.name), [
      ['CHART_CREATED', chartInfo],
      ...chartOpened,
      ['CHART_UPDATED', { ...chartInfo, changedFields: ['description', 'spec'] }],
      ['CHART_DELETED', chartInfo],
    ])
    await expectRows('DASHBOARD', board.id, editor, Array(3 + boardOpened.length).fill(board.name), [
      ['DASHBOARD_CREATED', { chartCount: 1, filterCount: 0 }],
      ...boardOpened,
      ['DASHBOARD_UPDATED', { chartCount: 1, filterCount: 1, changedFields: ['description', 'layout', 'filters'] }],
      ['DASHBOARD_DELETED', { chartCount: 1, filterCount: 1 }],
    ])
    for (const requestId of unaudited) expect(actionsOfRequest(requestId), requestId).toEqual([])
    // The refused attempts of the VIEWER are nowhere: creation and login are all there is.
    expect(actions(await auditLogs(admin, { q: viewer.username }))).toEqual(['USER_CREATED', 'LOGIN_SUCCEEDED'])

    await test.step('整张审计表里搜不到密码、密文、哈希、会话、Token、密钥、SQL、筛选值和描述', async () => {
      // The search itself works: names are stored.
      expect(auditRowsContaining(renamed)).toBeGreaterThan(0)
      const [hash] = metadbSql(`SELECT password_hash FROM app_user WHERE id = ${Number(editor.id)}`)
      const forbidden = {
        ...secret,
        userPassword: PASSWORD,
        adminPassword: ADMIN.password,
        writerPassword: writer.password,
        readerPassword: reader.password,
        cipher,
        hash,
        session: await admin.cookie('BI_SESSION'),
        csrf: await admin.cookie('XSRF-TOKEN'),
        key: ENV.BI_ENCRYPTION_KEY,
        sqlText: 'SELECT',
        sqlTable: table,
      }
      for (const [what, text] of Object.entries(forbidden)) {
        expect(text, what).toBeTruthy()
        expect(auditRowsContaining(text!), `${what} in audit_log`).toBe(0)
      }
    })
    await editorApi.dispose()
    await viewerApi.dispose()
  })

  test('#377 US-93 手动同步的开始和结束各记一行；同步失败只记错误码，不记数据库报错原文', async ({ page }) => {
    // An account of its own, so that locking it does not disturb other specs.
    const { expected: _e, ...reader } = samplePg('reader')
    const account = uniq('e2e_audit_')
    const password = uniq('Sync-Passw0rd-')
    samplePgSql(`CREATE ROLE ${account} LOGIN PASSWORD '${password}' IN ROLE ${reader.username}`)
    const created = await json<DatasourceDetail>(
      await admin.post('/api/datasources', { ...reader, name: uniq('审计同步-'), username: account, password, timezone: 'UTC' }),
      201,
    )
    expect((await waitForSyncSettled(admin, created.id)).sync.status).toBe('SUCCEEDED')

    await uiLogin(page, ADMIN.username, ADMIN.password)
    await page.goto(`/datasources/${created.id}`)
    const syncFromPage = async (status: string) => {
      const response = waitForResponse(page, 'POST', `/api/datasources/${created.id}/sync`)
      await tag(page, 'sync').click()
      const res = await response
      const body = (await res.json()) as { status: string; tableCount?: number; errorMessage?: string }
      expect(body.status).toBe(status)
      return { requestId: res.headers()['x-request-id'], body }
    }
    const succeeded = await syncFromPage('SUCCEEDED')
    samplePgSql(`ALTER ROLE ${account} NOLOGIN`)
    samplePgSql(`SELECT pg_terminate_backend(pid) FROM pg_stat_activity WHERE usename = '${account}'`)
    const failed = await syncFromPage('FAILED')

    const rows = await targetLogs(admin, 'DATASOURCE', created.id)
    expect(actions(rows)).toEqual([
      'DATASOURCE_CREATED',
      ...Array(3).fill(['DATASOURCE_SYNC_STARTED', 'DATASOURCE_SYNC_FINISHED']).flat(),
    ])
    const [autoStart, autoEnd, okStart, okEnd, failedStart, failedEnd] = rows.slice(1)
    for (const [start, end, trigger] of [
      [autoStart, autoEnd, 'AUTO'], [okStart, okEnd, 'MANUAL'], [failedStart, failedEnd, 'MANUAL'],
    ] as const) {
      expect(start.details).toEqual({ trigger, runId: expect.anything() })
      expect(end.details).toMatchObject({ trigger, runId: start.details.runId })
      for (const row of [start, end]) expect(row.actor).toEqual(asActor(adminUser))
    }
    expect(new Set([autoStart, okStart, failedStart].map((r) => r.details.runId)).size).toBe(3)
    expect([okStart, okEnd].map((r) => r.requestId)).toEqual(Array(2).fill(succeeded.requestId))
    expect([failedStart, failedEnd].map((r) => r.requestId)).toEqual(Array(2).fill(failed.requestId))
    expect(okEnd.details).toMatchObject({ result: 'SUCCEEDED', tableCount: succeeded.body.tableCount, truncated: false })
    // Which of the two statements above the sync meets first depends on the connection pool: 57P01 when it
    // hands out the terminated connection, 28000 when it opens a new one. The log names the same cause.
    const cause = failedEnd.details.cause as string
    expect(cause).toMatch(/^SQLSTATE (57P01|28000)$/)
    expect(failedEnd.details).toEqual({ trigger: 'MANUAL', runId: failedStart.details.runId, result: 'FAILED', cause })
    const logged = compose(['logs', '--no-color', '--no-log-prefix', 'backend']).split('\n')
      .filter((line) => line.includes('metadata.sync failed') && line.includes(failed.requestId))
    expect(logged).toHaveLength(1)
    expect(logged[0]).toContain(`cause=${cause}`)
    const raw = ['permitted to log in', 'terminating connection']
    for (const text of [password, ...raw, failed.body.errorMessage!]) {
      expect(auditRowsContaining(text), text).toBe(0)
    }

    await test.step('页面按动作筛选后展开失败的那一行', async () => {
      await page.goto('/audit-logs')
      await page.locator(SEARCH).fill(created.name)
      await expect(tableRows(page)).toHaveCount(rows.length)
      const filtered = waitForResponse(page, 'GET', AUDIT_LOGS)
      await tag(page, 'filter-action').click()
      await page.locator('.el-select-dropdown__item:visible', { hasText: '同步元数据结束' }).click()
      await filtered
      await expect(tableRows(page)).toHaveCount(3)
      await tableRows(page).first().locator('.el-table__expand-icon').click()
      const details = tag(page, 'audit-details')
      await expect(tag(details, 'detail-trigger')).toHaveText('手动')
      await expect(tag(details, 'detail-result')).toHaveText('失败')
      await expect(tag(details, 'detail-cause')).toHaveText(cause)
      await expect(tag(details, 'request-id')).toHaveText(failed.requestId)
    })
  })

  test('#377 US-93 页面：从菜单进入，搜索，按日期、动作、对象类型筛选，展开看附加信息，复制请求 ID', async ({
    page, context,
  }) => {
    const ds = await createSyncedSampleDatasource(admin, 'pg', 'e2e-audit-page-')
    const rows = (await targetLogs(admin, 'DATASOURCE', ds.id)).reverse()
    expect(rows).toHaveLength(3)
    // A user whose name holds the same text, so that the target type filter has something to remove.
    const u = await admin.createUser({
      username: uniq('e2e-au-'), displayName: '审计页面', role: 'VIEWER', password: PASSWORD,
    })

    await uiLogin(page, ADMIN.username, ADMIN.password)
    await tag(page, 'menu').getByText('审计日志').click()
    await expect(page).toHaveURL(/\/audit-logs$/)

    await test.step('默认最新的在前，没有修改、删除入口', async () => {
      await expect(tableRows(page).first()).toBeVisible()
      const times = await tableRows(page).evaluateAll((trs) =>
        trs.map((tr) => tr.querySelectorAll('td')[1].textContent!.trim()),
      )
      expect(times).toEqual([...times].sort().reverse())
      await expect(page.locator('.audit-log-view').getByRole('button', { name: /删除|编辑|修改/ })).toHaveCount(0)
    })

    await test.step('按对象名称搜索，每列都是中文说明', async () => {
      await page.locator(SEARCH).fill(ds.name)
      await expect(tableRows(page)).toHaveCount(3)
      const cells = await tableRows(page).evaluateAll((trs) =>
        trs.map((tr) => [...tr.querySelectorAll('td')].slice(1).map((td) => td.textContent!.trim())),
      )
      const labels = ['同步元数据结束', '开始同步元数据', '新建数据源']
      expect(cells).toEqual(rows.map((r, i) => [
        shanghai(r.occurredAt), `${ADMIN.username}（管理员）`, labels[i], `数据源「${ds.name}」`, r.clientIp,
      ]))
    })

    await test.step('展开新建的一行：附加信息和可复制的请求 ID', async () => {
      await tableRows(page).last().locator('.el-table__expand-icon').click()
      const details = tag(page, 'audit-details')
      const conn = samplePg('reader')
      await expect(tag(details, 'detail-type')).toHaveText('PostgreSQL')
      await expect(tag(details, 'detail-host')).toHaveText(conn.host)
      await expect(tag(details, 'detail-username')).toHaveText(conn.username)
      await expect(tag(details, 'detail-privilegeLevel')).toHaveText('只读')
      await expect(details).not.toContainText(conn.password)
      await context.grantPermissions(['clipboard-read', 'clipboard-write'])
      await tag(details, 'copy-request-id').click()
      await expect(tag(details, 'copy-request-id')).toHaveText('已复制')
      expect(await page.evaluate(() => navigator.clipboard.readText())).toBe(rows[2].requestId)
    })

    const pickDays = async (from: string, to: string) => {
      const response = waitForResponse(page, 'GET', AUDIT_LOGS)
      await page.getByPlaceholder('开始日期').fill(from)
      await page.getByPlaceholder('结束日期').fill(to)
      await page.getByPlaceholder('结束日期').press('Enter')
      return new URL((await response).url()).searchParams
    }
    await test.step('按日期筛选：浏览器时区的整天，含最后一天', async () => {
      const none = await pickDays('2020-01-01', '2020-01-02')
      expect([none.get('from'), none.get('to')]).toEqual(['2019-12-31T16:00:00.000Z', '2020-01-02T16:00:00.000Z'])
      await expect(tag(page, 'list-empty')).toBeVisible()
      await tag(page, 'filter-reset').click()
      await expect(tableRows(page)).toHaveCount(3)
      await pickDays(shanghai(rows[2].occurredAt).slice(0, 10), shanghai(rows[0].occurredAt).slice(0, 10))
      await expect(tableRows(page)).toHaveCount(3)
    })

    await test.step('按对象类型、动作筛选，再清除', async () => {
      await page.locator(SEARCH).fill(u.username)
      await expect(tableRows(page)).toHaveCount(1)
      await expect(tableRows(page)).toContainText('新建用户')
      await tag(page, 'filter-target-type').click()
      await page.locator('.el-select-dropdown__item:visible', { hasText: '数据源' }).click()
      await expect(tag(page, 'list-empty')).toBeVisible()
      await page.locator(SEARCH).fill(ds.name)
      await expect(tableRows(page)).toHaveCount(3)
      await tag(page, 'filter-action').click()
      await page.locator('.el-select-dropdown__item:visible', { hasText: '新建数据源' }).click()
      await expect(tableRows(page)).toHaveCount(1)
      await expect(tableRows(page)).toContainText('新建数据源')
      await tag(page, 'filter-reset').click()
      await expect(tableRows(page)).toHaveCount(3)
    })
  })

  test('#377 US-93 接口：时间范围含开始、不含结束；条件组合；参数不合法 400；没有修改和删除的方法', async () => {
    const ds = await createSyncedSampleDatasource(admin, 'pg', 'e2e-audit-api-')
    const all = await targetLogs(admin, 'DATASOURCE', ds.id)
    expect(all).toHaveLength(3)
    const [first, , last] = all
    const base = { targetType: 'DATASOURCE', targetId: ds.id } as const
    expect((await auditLogs(admin, { ...base, from: first.occurredAt, to: last.occurredAt })).map((r) => r.id))
      .toEqual(all.filter((r) => r.occurredAt < last.occurredAt).map((r) => r.id))
    expect((await auditLogs(admin, { ...base, from: last.occurredAt })).map((r) => r.id))
      .toEqual(all.filter((r) => r.occurredAt >= last.occurredAt).map((r) => r.id))
    expect(actions(await auditLogs(admin, { ...base, action: 'DATASOURCE_CREATED', q: ds.name.toUpperCase() })))
      .toEqual(['DATASOURCE_CREATED'])

    for (const [query, code] of [
      ['action=NOPE', 'BAD_REQUEST'],
      ['targetType=NOPE', 'BAD_REQUEST'],
      ['targetId=1', 'VALIDATION_FAILED'],
      ['from=2026-01-02T00:00:00Z&to=2026-01-02T00:00:00Z', 'VALIDATION_FAILED'],
      ['from=2026-01-02', 'BAD_REQUEST'],
      ['sort=action,asc', 'VALIDATION_FAILED'],
    ]) {
      await test.step(`?${query} → 400 ${code}`, async () => {
        await expectError(await admin.get(`${AUDIT_LOGS}?${query}`), 400, code)
      })
    }
    const before = metadbSql(`SELECT a::text FROM audit_log a WHERE id = ${Number(first.id)}`)
    for (const method of ['POST', 'PUT', 'DELETE'] as const) {
      await expectError(await admin.call(method, AUDIT_LOGS, {}), 405, 'METHOD_NOT_ALLOWED')
      await expectError(await admin.call(method, `${AUDIT_LOGS}/${first.id}`, {}), 404, 'NOT_FOUND')
    }
    expect(metadbSql(`SELECT a::text FROM audit_log a WHERE id = ${Number(first.id)}`)).toEqual(before)
  })

  for (const role of ['EDITOR', 'VIEWER'] as const) {
    test(`#377 US-93 ${role} 越权：接口 403 且不返回审计内容，直接输入地址显示 403 页、不请求接口，菜单没有入口`, async ({
      page,
    }) => {
      const u = await seedUser(admin, role, 'e2e-audit-')
      const api = await Api.login(u.username, u.password)
      for (const query of [
        '', `?q=${u.username}`, `?targetType=USER&targetId=${u.id}`,
        // Combination errors come after the role check (PRD §2.5), so these are 403 too.
        '?targetId=1', '?from=2026-01-02T00:00:00Z&to=2026-01-01T00:00:00Z',
      ]) {
        await test.step(`GET ${AUDIT_LOGS}${query} → 403`, async () => {
          const res = await api.get(`${AUDIT_LOGS}${query}`)
          await expectError(res, 403, 'FORBIDDEN')
          const text = await res.text()
          for (const leak of ['items', 'USER_CREATED', u.username]) expect(text).not.toContain(leak)
        })
      }
      await api.dispose()

      const calls: string[] = []
      page.on('request', (request) => {
        if (new URL(request.url()).pathname.startsWith(AUDIT_LOGS)) calls.push(request.url())
      })
      await uiLogin(page, u.username, u.password)
      await expect(tag(page, 'menu')).not.toContainText('审计日志')
      await page.goto('/audit-logs')
      await expect(page.locator('.el-result__title')).toHaveText('403')
      await expect(page.getByText('没有权限访问此页面')).toBeVisible()
      await expect(tag(page, 'list-table')).toHaveCount(0)
      expect(calls).toEqual([])
    })
  }

  test('#377 US-93 未登录调用审计接口 → 401', async () => {
    const anonymous = await Api.anonymous()
    await expectError(await anonymous.get(AUDIT_LOGS), 401, 'UNAUTHENTICATED')
    await anonymous.dispose()
  })
})
