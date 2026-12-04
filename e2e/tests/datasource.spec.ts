// US-84 基线用例 + US-10 增删改查与列表 + US-11 连接测试 + US-12 写账号的风险确认
// （#36；后端 #33/#34，前端 #35/#76）；US-15 MySQL 上同一矩阵再跑一遍（#103；后端 #93，前端 #98）。
// Levels and finding counts come from sample-data/expected/expected.json (`accounts.pg`, `accounts.mysql`).
import { expect, test, type Page } from '@playwright/test'
import { Api, expectError, seedUser } from '../support/api'
import { ADMIN, sampleDb, sampleMysql, samplePg, uniq, type SampleDb } from '../support/env'
import { PORT, SEARCH, uiLogin } from '../support/ui'

function dsRow(page: Page, name: string) {
  return page.locator('[data-test="list-table"] .el-table__body tr', { hasText: name })
}

/** Creates a read-only sample-pg datasource through the API. */
async function createReaderDatasource(api: Api, name = uniq('e2e-pg-')): Promise<{ id: number; name: string; version: number }> {
  const { expected: _e, ...conn } = samplePg('reader')
  const res = await api.post('/api/datasources', { name, ...conn, timezone: 'UTC' })
  expect(res.status(), await res.text()).toBe(201)
  return (await res.json()) as { id: number; name: string; version: number }
}

type Account = 'reader' | 'writer' | 'superuser'

async function fillNewDatasource(
  page: Page,
  account: Account,
  name: string,
  password?: string,
  db: SampleDb = 'pg',
): Promise<void> {
  const ds = sampleDb(db, account)
  await page.goto('/datasources/new')
  const form = page.locator('[data-test="datasource-form"]')
  await expect(form).toBeVisible()
  await form.locator('input[name="name"]').fill(name)
  await expect(form.locator('[data-test="type-POSTGRESQL"] input')).toBeChecked()
  if (ds.type !== 'POSTGRESQL') {
    // US-10: the default port follows the type (5432 → 3306).
    await form.locator(`[data-test="type-${ds.type}"]`).click()
    await expect(form.locator(`[data-test="type-${ds.type}"] input`)).toBeChecked()
  }
  await expect(form.locator(PORT)).toHaveValue(String(ds.port))
  await form.locator('input[name="host"]').fill(ds.host)
  await form.locator('input[name="database"]').fill(ds.database)
  await form.locator('input[name="username"]').fill(ds.username)
  await form.locator('input[name="password"]').fill(password ?? ds.password)
}

async function testConnection(page: Page): Promise<void> {
  await page.locator('[data-test="test-connection"]').click()
}

test.describe('US-84 基线：登录 → 新建示例 PG 数据源 → 连接测试"只读" → 保存 (#36)', () => {
  test('#36 US-84 / US-11-6 只读账号连接测试显示"连接成功，账号只读"', async ({ page }) => {
    const reader = samplePg('reader')
    await uiLogin(page, ADMIN.username, ADMIN.password)
    await fillNewDatasource(page, 'reader', uniq('e2e-pg-'))
    await testConnection(page)
    const result = page.locator(`[data-test="check-${reader.expected.level}"]`)
    await expect(result).toBeVisible()
    await expect(result).toContainText('连接成功，账号只读')
    await expect(result.locator('[data-test="check-version"]')).toContainText('PostgreSQL')
    await expect(result.locator('[data-test="check-finding"]')).toHaveCount(reader.expected.findingCount ?? 0)
    await expect(page.locator('[data-test="risk-ack"]')).toHaveCount(0)
    await expect(page.locator('[data-test="datasource-submit"]')).toBeEnabled()
  })

  test('#36 US-84 基线全流程：保存后列表显示"只读"', async ({ page }) => {
    const name = uniq('e2e-pg-')
    await uiLogin(page, ADMIN.username, ADMIN.password)
    await expect(page).toHaveURL(/\/datasources$/)
    await page.goto('/datasources/new')
    await fillNewDatasource(page, 'reader', name)
    await testConnection(page)
    await expect(page.locator('[data-test="check-READ_ONLY"]')).toContainText('连接成功，账号只读')
    await page.locator('[data-test="datasource-submit"]').click()
    await expect(page.getByText(`已新建数据源「${name}」`)).toBeVisible()
    await expect(page).toHaveURL(/\/datasources$/)
    const row = page.locator('[data-test="list-table"] .el-table__body tr', { hasText: name })
    await expect(row).toContainText('只读')
    await expect(row).toContainText('PostgreSQL')

    // Backend agrees, and never returns the password (US-10).
    const admin = await Api.admin()
    const list = await (await admin.get(`/api/datasources?q=${encodeURIComponent(name)}`)).json()
    expect(list.total).toBe(1)
    expect(list.items[0]).toMatchObject({ name, passwordSet: true, privilege: { level: 'READ_ONLY' } })
    expect(JSON.stringify(list)).not.toContain(samplePg('reader').password)
    await admin.dispose()
  })

  test('#36 US-84 VIEWER 调数据源新建接口返回 403', async () => {
    // Same check as access-control.spec.ts, kept here because US-84 names it as part of the baseline.
    const admin = await Api.admin()
    const viewer = await seedUser(admin, 'VIEWER')
    const s = await Api.login(viewer.username, viewer.password)
    const { expected: _e, ...conn } = samplePg('reader')
    await expectError(await s.post('/api/datasources', { name: uniq('e2e-v-'), ...conn, timezone: 'UTC' }), 403, 'FORBIDDEN')
    await s.dispose()
    await admin.dispose()
  })
})

test.describe('US-11 连接测试 (#36)', () => {
  test('#36 US-11-7 错误的密码显示"认证失败"，说明里不含密码', async ({ page }) => {
    const wrong = 'e2e-Wrong-Passw0rd'
    await uiLogin(page, ADMIN.username, ADMIN.password)
    await fillNewDatasource(page, 'reader', uniq('e2e-pg-'), wrong)
    await testConnection(page)
    const result = page.locator('[data-test="check-failed"]')
    await expect(result).toContainText('连接失败：认证失败')
    await expect(result).not.toContainText(wrong)
  })

  test('#36 US-11-5 接口：连接测试本身返回 200，结果在响应体里', async () => {
    const admin = await Api.admin()
    const { expected, ...conn } = samplePg('reader')
    const ok = await admin.post('/api/datasources/connection-test', conn)
    expect(ok.status()).toBe(200)
    expect(await ok.json()).toMatchObject({ success: true, privilege: { level: expected.level, findings: [] } })
    const bad = await admin.post('/api/datasources/connection-test', { ...conn, password: 'e2e-Wrong-Passw0rd' })
    expect(bad.status()).toBe(200)
    expect(await bad.json()).toMatchObject({ success: false, failure: { reason: 'AUTH_FAILED' } })
    await admin.dispose()
  })
})

test.describe('US-12 写账号的风险确认 (#36)', () => {
  test('#36 US-12-3 写账号：显示发现项和"我已了解风险"复选框，勾选前不能保存', async ({ page }) => {
    const writer = samplePg('writer')
    await uiLogin(page, ADMIN.username, ADMIN.password)
    await fillNewDatasource(page, 'writer', uniq('e2e-pgw-'))
    await testConnection(page)
    const result = page.locator(`[data-test="check-${writer.expected.level}"]`)
    await expect(result).toContainText('连接成功，但该账号有写权限')
    const findings = result.locator('[data-test="check-finding"]')
    await expect(findings).toHaveCount(writer.expected.findingCount!)
    for (const table of writer.expected.writableTables ?? []) {
      await expect(findings.filter({ hasText: table })).toHaveCount(1)
    }
    const submit = page.locator('[data-test="datasource-submit"]')
    await expect(submit).toBeDisabled()
    await expect(page.locator('[data-test="save-blocked-hint"]')).toHaveText('勾选「我已了解风险，仍然保存」后才能保存')
    await page.locator('[data-test="risk-ack"]').click()
    await expect(submit).toBeEnabled()
    await expect(page.locator('[data-test="save-blocked-hint"]')).toHaveCount(0)
  })

  test('#36 US-12-2 超级用户：提示改用只读账号，不能保存', async ({ page }) => {
    const su = samplePg('superuser')
    await uiLogin(page, ADMIN.username, ADMIN.password)
    await fillNewDatasource(page, 'superuser', uniq('e2e-pgsu-'))
    await testConnection(page)
    const result = page.locator(`[data-test="check-${su.expected.level}"]`)
    await expect(result).toContainText('该账号是超级用户或有同等危险的权限，不能接入')
    await expect(result.locator('[data-test="check-hint"]')).toHaveText('请改用只读账号。')
    await expect(page.locator('[data-test="risk-ack"]')).toHaveCount(0)
    await expect(page.locator('[data-test="datasource-submit"]')).toBeDisabled()
    await expect(page.locator('[data-test="save-blocked-hint"]')).toHaveText('请改用只读账号后再保存')
  })

  test('#36 US-12-3/4 写账号勾选风险确认后保存，列表显示"有写权限，已确认风险"', async ({ page }) => {
    const name = uniq('e2e-pgw-')
    await uiLogin(page, ADMIN.username, ADMIN.password)
    await fillNewDatasource(page, 'writer', name)
    await testConnection(page)
    await page.locator('[data-test="risk-ack"]').click()
    await page.locator('[data-test="datasource-submit"]').click()
    await expect(page.getByText(`已新建数据源「${name}」`)).toBeVisible()
    const row = page.locator('[data-test="list-table"] .el-table__body tr', { hasText: name })
    await expect(row).toContainText('有写权限，已确认风险')

    const admin = await Api.admin()
    const ds = (await (await admin.get(`/api/datasources?q=${encodeURIComponent(name)}`)).json()).items[0]
    expect(ds.privilege.level).toBe('WRITABLE')
    expect(ds.privilege.findings).toHaveLength(samplePg('writer').expected.findingCount!)
    expect(ds.writeRiskAcknowledgement).toMatchObject({ userName: ADMIN.username })
    await admin.dispose()
  })

  test('#36 US-12-3 接口：写账号未确认 → 422 WRITE_RISK_UNACKNOWLEDGED；超级用户 → 422 SUPERUSER_FORBIDDEN', async () => {
    const admin = await Api.admin()
    const { expected: we, ...writer } = samplePg('writer')
    const res = await admin.post('/api/datasources', { name: uniq('e2e-pgw-'), ...writer, timezone: 'UTC' })
    const body = await expectError(res, 422, 'DATASOURCE_WRITE_RISK_UNACKNOWLEDGED')
    expect((body.details as { findings: unknown[] }).findings).toHaveLength(we.findingCount!)
    const { expected: _s, ...su } = samplePg('superuser')
    await expectError(
      await admin.post('/api/datasources', { name: uniq('e2e-pgsu-'), ...su, timezone: 'UTC', acknowledgeWriteRisk: true }),
      422,
      'DATASOURCE_SUPERUSER_FORBIDDEN',
    )
    await admin.dispose()
  })
})

test.describe('US-10 数据源增删改查与列表 (#36)', () => {
  test('#36 US-10 / US-70 列表显示名称、类型、主机、库名、权限检查、所有者；按名称搜索', async ({ page }) => {
    const admin = await Api.admin()
    const prefix = uniq('e2e-dslist-')
    await createReaderDatasource(admin, `${prefix}-a`)
    await createReaderDatasource(admin, `${prefix}-b`)
    await admin.dispose()
    const reader = samplePg('reader')

    await uiLogin(page, ADMIN.username, ADMIN.password)
    await page.goto('/datasources')
    await page.locator(SEARCH).fill(prefix.toUpperCase())
    await expect(page.locator('[data-test="list-pagination"]')).toContainText('共 2 条')
    const row = dsRow(page, `${prefix}-a`)
    await expect(row).toContainText('PostgreSQL')
    await expect(row).toContainText(reader.host)
    await expect(row).toContainText(reader.database)
    await expect(row.locator('[data-test="privilege"]')).toHaveText('只读')
    await expect(row).toContainText(ADMIN.username) // owner display name of the initial admin
  })

  test('#36 US-10 编辑：改了主机而密码留空 → 前端提示重新输入密码，不发请求', async ({ page }) => {
    const admin = await Api.admin()
    const ds = await createReaderDatasource(admin)
    await admin.dispose()

    await uiLogin(page, ADMIN.username, ADMIN.password)
    await page.goto(`/datasources/${ds.id}/edit`)
    const form = page.locator('[data-test="datasource-form"]')
    await expect(form.locator('input[name="name"]')).toHaveValue(ds.name)
    const password = form.locator('input[name="password"]')
    await expect(password).toHaveAttribute('placeholder', '已设置，留空则不修改')
    await form.locator('input[name="host"]').fill('sample-pg-moved')
    await expect(password).toHaveAttribute('placeholder', '连接目标已改变，请重新输入密码')

    const sent: string[] = []
    page.on('request', (r) => {
      if (r.method() !== 'GET' && r.url().includes('/api/datasources')) sent.push(`${r.method()} ${r.url()}`)
    })
    await page.locator('[data-test="test-connection"]').click()
    await expect(form.locator('.el-form-item__error', { hasText: '连接目标已改变，请重新输入密码' })).toBeVisible()
    await page.locator('[data-test="datasource-submit"]').click()
    await expect(form.locator('.el-form-item__error', { hasText: '连接目标已改变，请重新输入密码' })).toBeVisible()
    expect(sent).toEqual([])
  })

  test('#36 US-10 接口：改了主机而密码留空 → 400 REENTRY_REQUIRED；目标不变可沿用已存密码', async () => {
    const admin = await Api.admin()
    const ds = await createReaderDatasource(admin)
    const { expected: _e, password: _p, ...conn } = samplePg('reader')
    const moved = await admin.put(`/api/datasources/${ds.id}`, {
      ...conn,
      host: 'sample-pg-moved',
      name: ds.name,
      timezone: 'UTC',
      version: ds.version,
    })
    const body = await expectError(moved, 400, 'VALIDATION_FAILED')
    expect(body.fieldErrors).toContainEqual(expect.objectContaining({ field: 'password', code: 'REENTRY_REQUIRED' }))
    const movedTest = await admin.post('/api/datasources/connection-test', {
      ...conn,
      host: 'sample-pg-moved',
      datasourceId: ds.id,
    })
    const body2 = await expectError(movedTest, 400, 'VALIDATION_FAILED')
    expect(body2.fieldErrors).toContainEqual(expect.objectContaining({ field: 'password', code: 'REENTRY_REQUIRED' }))

    // Unchanged target: the stored password is used (US-11-1), and a rename needs no password.
    const same = await admin.post('/api/datasources/connection-test', { ...conn, datasourceId: ds.id })
    expect(same.status()).toBe(200)
    expect(await same.json()).toMatchObject({ success: true, privilege: { level: 'READ_ONLY' } })
    const renamed = await admin.put(`/api/datasources/${ds.id}`, {
      ...conn,
      name: `${ds.name}-renamed`,
      timezone: 'UTC',
      version: ds.version,
    })
    expect(renamed.status(), await renamed.text()).toBe(200)
    expect(await renamed.json()).toMatchObject({ name: `${ds.name}-renamed`, version: ds.version + 1, passwordSet: true })
    await admin.dispose()
  })

  test('#36 US-10 界面修改名称后保存，列表显示新名称', async ({ page }) => {
    const admin = await Api.admin()
    const ds = await createReaderDatasource(admin)
    await admin.dispose()
    const newName = `${ds.name}-x`

    await uiLogin(page, ADMIN.username, ADMIN.password)
    await page.goto(`/datasources/${ds.id}/edit`)
    const form = page.locator('[data-test="datasource-form"]')
    await expect(form.locator('input[name="name"]')).toHaveValue(ds.name)
    await form.locator('input[name="name"]').fill(newName)
    await page.locator('[data-test="datasource-submit"]').click()
    await expect(page.getByText(`已保存「${newName}」`)).toBeVisible()
    await expect(page).toHaveURL(/\/datasources$/)
    await page.locator(SEARCH).fill(newName)
    await expect(dsRow(page, newName)).toHaveCount(1)
  })

  test('#36 US-10 界面删除数据源', async ({ page }) => {
    const admin = await Api.admin()
    const ds = await createReaderDatasource(admin)

    await uiLogin(page, ADMIN.username, ADMIN.password)
    await page.goto('/datasources')
    await page.locator(SEARCH).fill(ds.name)
    await expect(dsRow(page, ds.name)).toHaveCount(1)
    await page.locator(`[data-test="actions-${ds.id}"] [data-test="delete"]`).click()
    await page.getByRole('dialog').getByRole('button', { name: '删除' }).click()
    await expect(page.getByText(`已删除「${ds.name}」`)).toBeVisible()
    await expect(dsRow(page, ds.name)).toHaveCount(0)
    expect((await admin.get(`/api/datasources/${ds.id}`)).status()).toBe(404)
    await admin.dispose()
  })

  test('#36 US-05-8 删除名下有数据源的用户 → 409 RESOURCE_IN_USE，列出该数据源', async () => {
    const admin = await Api.admin()
    const owner = await seedUser(admin, 'ADMIN', 'e2e-owner-')
    const ownerSession = await Api.login(owner.username, owner.password)
    const ds = await createReaderDatasource(ownerSession)
    await ownerSession.dispose()

    const body = await expectError(await admin.delete(`/api/users/${owner.id}`), 409, 'RESOURCE_IN_USE')
    expect(body.details).toMatchObject({ total: 1 })
    expect((body.details as { references: unknown[] }).references).toContainEqual(
      expect.objectContaining({ type: 'DATASOURCE', id: ds.id, name: ds.name }),
    )
    expect((await admin.get(`/api/users/${owner.id}`)).status()).toBe(200)
    await admin.dispose()
  })
})

// ---------- US-15: the US-10 ~ US-12 matrix on MySQL (#103) ----------

interface SavedDatasource {
  id: number
  name: string
  version: number
  timezone: string
}

/** Creates a read-only sample-mysql datasource through the API. */
async function createMysqlDatasource(api: Api, name = uniq('e2e-my-'), timezone = 'UTC'): Promise<SavedDatasource> {
  const { expected: _e, ...conn } = sampleMysql('reader')
  const res = await api.post('/api/datasources', { name, ...conn, timezone })
  expect(res.status(), await res.text()).toBe(201)
  return (await res.json()) as SavedDatasource
}

test.describe('US-15 MySQL：US-11 连接测试 (#103)', () => {
  test('#103 US-15 / US-11-6 MySQL 只读账号：类型可选、端口默认 3306，测试显示"连接成功，账号只读"', async ({ page }) => {
    const reader = sampleMysql('reader')
    await uiLogin(page, ADMIN.username, ADMIN.password)
    await fillNewDatasource(page, 'reader', uniq('e2e-my-'), undefined, 'mysql')
    await testConnection(page)
    const result = page.locator(`[data-test="check-${reader.expected.level}"]`)
    await expect(result).toBeVisible()
    await expect(result).toContainText('连接成功，账号只读')
    await expect(result.locator('[data-test="check-version"]')).toContainText('MySQL')
    await expect(result.locator('[data-test="check-finding"]')).toHaveCount(reader.expected.findingCount ?? 0)
    await expect(page.locator('[data-test="risk-ack"]')).toHaveCount(0)
    await expect(page.locator('[data-test="datasource-submit"]')).toBeEnabled()
  })

  test('#103 US-15 / US-11-7 MySQL 错误的密码显示"认证失败"，说明里不含密码', async ({ page }) => {
    const wrong = 'e2e-Wrong-Passw0rd'
    await uiLogin(page, ADMIN.username, ADMIN.password)
    await fillNewDatasource(page, 'reader', uniq('e2e-my-'), wrong, 'mysql')
    await testConnection(page)
    const result = page.locator('[data-test="check-failed"]')
    await expect(result).toContainText('连接失败：认证失败')
    await expect(result).not.toContainText(wrong)
  })

  test('#103 US-15 / US-11-5 接口：MySQL 连接测试返回 200，三个账号的等级与发现项符合期望值', async () => {
    const admin = await Api.admin()
    for (const account of ['reader', 'writer', 'superuser'] as const) {
      const { expected, ...conn } = sampleMysql(account)
      const res = await admin.post('/api/datasources/connection-test', conn)
      expect(res.status(), await res.text()).toBe(200)
      const body = await res.json()
      expect(body, account).toMatchObject({ success: true, privilege: { level: expected.level } })
      expect(body.serverVersion).toContain('MySQL')
      if (expected.findingCount !== undefined) expect(body.privilege.findings, account).toHaveLength(expected.findingCount)
      for (const table of expected.writableTables ?? []) {
        expect(JSON.stringify(body.privilege.findings), account).toContain(table)
      }
    }
    const { expected: _e, ...conn } = sampleMysql('reader')
    const bad = await admin.post('/api/datasources/connection-test', { ...conn, password: 'e2e-Wrong-Passw0rd' })
    expect(bad.status()).toBe(200)
    const badBody = await bad.json()
    expect(badBody).toMatchObject({ success: false, failure: { reason: 'AUTH_FAILED' } })
    expect(JSON.stringify(badBody)).not.toContain('e2e-Wrong-Passw0rd')
    await admin.dispose()
  })
})

test.describe('US-15 MySQL：US-12 只读检查矩阵 (#103)', () => {
  test('#103 US-15 / US-12-7 MySQL 只读账号保存成功，列表显示"只读"和"MySQL"，不返回密码', async ({ page }) => {
    const name = uniq('e2e-my-')
    const reader = sampleMysql('reader')
    await uiLogin(page, ADMIN.username, ADMIN.password)
    await fillNewDatasource(page, 'reader', name, undefined, 'mysql')
    await testConnection(page)
    await expect(page.locator('[data-test="check-READ_ONLY"]')).toContainText('连接成功，账号只读')
    await page.locator('[data-test="datasource-submit"]').click()
    await expect(page.getByText(`已新建数据源「${name}」`)).toBeVisible()
    await expect(page).toHaveURL(/\/datasources$/)
    await page.locator(SEARCH).fill(name)
    const row = dsRow(page, name)
    await expect(row.locator('[data-test="privilege"]')).toHaveText('只读')
    await expect(row).toContainText('MySQL')
    await expect(row).toContainText(reader.host)
    await expect(row).toContainText(reader.database)

    const admin = await Api.admin()
    const list = await (await admin.get(`/api/datasources?q=${encodeURIComponent(name)}`)).json()
    expect(list.total).toBe(1)
    expect(list.items[0]).toMatchObject({
      name,
      type: 'MYSQL',
      port: reader.port,
      username: reader.username,
      passwordSet: true,
      privilege: { level: reader.expected.level },
    })
    expect(JSON.stringify(list)).not.toContain(reader.password)
    await admin.dispose()
  })

  test('#103 US-15 / US-12-3 MySQL 写账号：显示发现项和"我已了解风险"复选框，勾选前不能保存', async ({ page }) => {
    const writer = sampleMysql('writer')
    await uiLogin(page, ADMIN.username, ADMIN.password)
    await fillNewDatasource(page, 'writer', uniq('e2e-myw-'), undefined, 'mysql')
    await testConnection(page)
    const result = page.locator(`[data-test="check-${writer.expected.level}"]`)
    await expect(result).toContainText('连接成功，但该账号有写权限')
    const findings = result.locator('[data-test="check-finding"]')
    await expect(findings).toHaveCount(writer.expected.findingCount!)
    for (const table of writer.expected.writableTables ?? []) {
      await expect(findings.filter({ hasText: table })).toHaveCount(1)
    }
    const submit = page.locator('[data-test="datasource-submit"]')
    await expect(submit).toBeDisabled()
    await expect(page.locator('[data-test="save-blocked-hint"]')).toHaveText('勾选「我已了解风险，仍然保存」后才能保存')
    await page.locator('[data-test="risk-ack"]').click()
    await expect(submit).toBeEnabled()
  })

  test('#103 US-15 / US-12-3/4 MySQL 写账号勾选风险确认后保存，列表显示"有写权限，已确认风险"', async ({ page }) => {
    const name = uniq('e2e-myw-')
    const writer = sampleMysql('writer')
    await uiLogin(page, ADMIN.username, ADMIN.password)
    await fillNewDatasource(page, 'writer', name, undefined, 'mysql')
    await testConnection(page)
    await page.locator('[data-test="risk-ack"]').click()
    await page.locator('[data-test="datasource-submit"]').click()
    await expect(page.getByText(`已新建数据源「${name}」`)).toBeVisible()
    await page.locator(SEARCH).fill(name)
    const row = dsRow(page, name)
    await expect(row).toContainText('有写权限，已确认风险')
    await expect(row).toContainText('MySQL')

    const admin = await Api.admin()
    const ds = (await (await admin.get(`/api/datasources?q=${encodeURIComponent(name)}`)).json()).items[0]
    expect(ds.type).toBe('MYSQL')
    expect(ds.privilege.level).toBe(writer.expected.level)
    expect(ds.privilege.findings).toHaveLength(writer.expected.findingCount!)
    expect(ds.writeRiskAcknowledgement).toMatchObject({ userName: ADMIN.username })
    await admin.dispose()
  })

  test('#103 US-15 / US-12-2 MySQL 超级用户（root）：提示改用只读账号，不能保存', async ({ page }) => {
    const su = sampleMysql('superuser')
    await uiLogin(page, ADMIN.username, ADMIN.password)
    await fillNewDatasource(page, 'superuser', uniq('e2e-mysu-'), undefined, 'mysql')
    await testConnection(page)
    const result = page.locator(`[data-test="check-${su.expected.level}"]`)
    await expect(result).toContainText('该账号是超级用户或有同等危险的权限，不能接入')
    await expect(result.locator('[data-test="check-hint"]')).toHaveText('请改用只读账号。')
    await expect(page.locator('[data-test="risk-ack"]')).toHaveCount(0)
    await expect(page.locator('[data-test="datasource-submit"]')).toBeDisabled()
    await expect(page.locator('[data-test="save-blocked-hint"]')).toHaveText('请改用只读账号后再保存')
  })

  test('#103 US-15 / US-12-3 接口：MySQL 写账号未确认 → 422 WRITE_RISK_UNACKNOWLEDGED；root → 422 SUPERUSER_FORBIDDEN；都未保存', async () => {
    const admin = await Api.admin()
    const { expected: we, ...writer } = sampleMysql('writer')
    const wName = uniq('e2e-myw-')
    const body = await expectError(
      await admin.post('/api/datasources', { name: wName, ...writer, timezone: 'UTC' }),
      422,
      'DATASOURCE_WRITE_RISK_UNACKNOWLEDGED',
    )
    expect((body.details as { findings: unknown[] }).findings).toHaveLength(we.findingCount!)
    const { expected: _s, ...su } = sampleMysql('superuser')
    const suName = uniq('e2e-mysu-')
    await expectError(
      await admin.post('/api/datasources', { name: suName, ...su, timezone: 'UTC', acknowledgeWriteRisk: true }),
      422,
      'DATASOURCE_SUPERUSER_FORBIDDEN',
    )
    for (const n of [wName, suName]) {
      expect((await (await admin.get(`/api/datasources?q=${encodeURIComponent(n)}`)).json()).total).toBe(0)
    }
    await admin.dispose()
  })
})

test.describe('US-15 MySQL：US-10 增删改查与时区 (#103)', () => {
  test('#103 US-15 / US-10 界面新建 MySQL 数据源，时区设 Asia/Shanghai 能保存', async ({ page }) => {
    const name = uniq('e2e-mytz-')
    await uiLogin(page, ADMIN.username, ADMIN.password)
    await fillNewDatasource(page, 'reader', name, undefined, 'mysql')
    const tz = page.locator('[data-test="datasource-form"] input[name="timezone"]')
    await expect(tz).toHaveValue('UTC')
    await tz.fill('Asia/Shanghai')
    await testConnection(page)
    await expect(page.locator('[data-test="check-READ_ONLY"]')).toContainText('连接成功，账号只读')
    await page.locator('[data-test="datasource-submit"]').click()
    await expect(page.getByText(`已新建数据源「${name}」`)).toBeVisible()

    const admin = await Api.admin()
    const ds = (await (await admin.get(`/api/datasources?q=${encodeURIComponent(name)}`)).json()).items[0]
    expect(ds).toMatchObject({ name, type: 'MYSQL', timezone: 'Asia/Shanghai' })
    await admin.dispose()

    await page.goto(`/datasources/${ds.id}/edit`)
    const form = page.locator('[data-test="datasource-form"]')
    await expect(form.locator('input[name="timezone"]')).toHaveValue('Asia/Shanghai')
    await expect(form.locator('[data-test="type-MYSQL"] input')).toBeChecked()
  })

  test('#103 US-15 / US-10-4 接口：MySQL 数据源只改时区 UTC → Asia/Shanghai，不填密码也能保存', async () => {
    const admin = await Api.admin()
    const ds = await createMysqlDatasource(admin)
    expect(ds.timezone).toBe('UTC')
    const { expected: _e, password: _p, ...conn } = sampleMysql('reader')
    const res = await admin.put(`/api/datasources/${ds.id}`, {
      ...conn,
      name: ds.name,
      timezone: 'Asia/Shanghai',
      version: ds.version,
    })
    expect(res.status(), await res.text()).toBe(200)
    expect(await res.json()).toMatchObject({ timezone: 'Asia/Shanghai', version: ds.version + 1, passwordSet: true })
    const detail = await (await admin.get(`/api/datasources/${ds.id}`)).json()
    expect(detail).toMatchObject({ type: 'MYSQL', timezone: 'Asia/Shanghai', privilege: { level: 'READ_ONLY' } })
    await admin.dispose()
  })

  test('#103 US-15 / US-10 接口：MySQL 改了主机而密码留空 → 400 REENTRY_REQUIRED；改类型 → 400 IMMUTABLE；目标不变可沿用已存密码', async () => {
    const admin = await Api.admin()
    const ds = await createMysqlDatasource(admin)
    const { expected: _e, password: _p, ...conn } = sampleMysql('reader')
    const moved = await admin.put(`/api/datasources/${ds.id}`, {
      ...conn,
      host: 'sample-mysql-moved',
      name: ds.name,
      timezone: 'UTC',
      version: ds.version,
    })
    const body = await expectError(moved, 400, 'VALIDATION_FAILED')
    expect(body.fieldErrors).toContainEqual(expect.objectContaining({ field: 'password', code: 'REENTRY_REQUIRED' }))
    const movedTest = await admin.post('/api/datasources/connection-test', {
      ...conn,
      host: 'sample-mysql-moved',
      datasourceId: ds.id,
    })
    const body2 = await expectError(movedTest, 400, 'VALIDATION_FAILED')
    expect(body2.fieldErrors).toContainEqual(expect.objectContaining({ field: 'password', code: 'REENTRY_REQUIRED' }))

    // US-10: the type cannot change once created.
    const retyped = await admin.put(`/api/datasources/${ds.id}`, {
      ...conn,
      type: 'POSTGRESQL',
      name: ds.name,
      timezone: 'UTC',
      version: ds.version,
    })
    const body3 = await expectError(retyped, 400, 'VALIDATION_FAILED')
    expect(body3.fieldErrors).toContainEqual(expect.objectContaining({ field: 'type', code: 'IMMUTABLE' }))

    // Unchanged target: the stored password is used (US-11-1), and a rename needs no password.
    const same = await admin.post('/api/datasources/connection-test', { ...conn, datasourceId: ds.id })
    expect(same.status()).toBe(200)
    expect(await same.json()).toMatchObject({ success: true, privilege: { level: 'READ_ONLY' } })
    const renamed = await admin.put(`/api/datasources/${ds.id}`, {
      ...conn,
      name: `${ds.name}-renamed`,
      timezone: 'UTC',
      version: ds.version,
    })
    expect(renamed.status(), await renamed.text()).toBe(200)
    expect(await renamed.json()).toMatchObject({ name: `${ds.name}-renamed`, type: 'MYSQL', version: ds.version + 1 })
    await admin.dispose()
  })

  test('#103 US-15 / US-10 编辑页 MySQL 类型不可改；界面删除 MySQL 数据源', async ({ page }) => {
    const admin = await Api.admin()
    const ds = await createMysqlDatasource(admin)

    await uiLogin(page, ADMIN.username, ADMIN.password)
    await page.goto(`/datasources/${ds.id}/edit`)
    const form = page.locator('[data-test="datasource-form"]')
    await expect(form.locator('input[name="name"]')).toHaveValue(ds.name)
    await expect(form.locator('[data-test="type-MYSQL"] input')).toBeChecked()
    await expect(form.locator('[data-test="type-MYSQL"] input')).toBeDisabled()
    await expect(form.locator('[data-test="type-immutable-hint"]')).toHaveText('类型创建后不能修改')

    await page.goto('/datasources')
    await page.locator(SEARCH).fill(ds.name)
    await expect(dsRow(page, ds.name)).toHaveCount(1)
    await page.locator(`[data-test="actions-${ds.id}"] [data-test="delete"]`).click()
    await page.getByRole('dialog').getByRole('button', { name: '删除' }).click()
    await expect(page.getByText(`已删除「${ds.name}」`)).toBeVisible()
    await expect(dsRow(page, ds.name)).toHaveCount(0)
    expect((await admin.get(`/api/datasources/${ds.id}`)).status()).toBe(404)
    await admin.dispose()
  })

  test('#103 US-15 / US-10 列表里 PG 和 MySQL 数据源各显示自己的类型、主机', async ({ page }) => {
    const admin = await Api.admin()
    const prefix = uniq('e2e-mix-')
    const pg = await createReaderDatasource(admin, `${prefix}-pg`)
    const my = await createMysqlDatasource(admin, `${prefix}-my`)
    await admin.dispose()

    await uiLogin(page, ADMIN.username, ADMIN.password)
    await page.goto('/datasources')
    await page.locator(SEARCH).fill(prefix)
    await expect(page.locator('[data-test="list-pagination"]')).toContainText('共 2 条')
    await expect(dsRow(page, pg.name)).toContainText('PostgreSQL')
    await expect(dsRow(page, pg.name)).toContainText(samplePg('reader').host)
    await expect(dsRow(page, my.name)).toContainText('MySQL')
    await expect(dsRow(page, my.name)).toContainText(sampleMysql('reader').host)
  })
})
