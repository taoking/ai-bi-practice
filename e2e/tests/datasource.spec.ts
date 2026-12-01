// US-84 基线用例 + US-11 连接测试 + US-12 写账号的风险确认（#36；后端 #33/#34，前端 #35）。
// Levels and finding counts come from sample-data/expected/expected.json (`accounts.pg`).
// Saving needs POST /api/datasources (#34, not on main yet): those steps are test.fixme.
import { expect, test, type Page } from '@playwright/test'
import { Api, expectError, seedUser } from '../support/api'
import { ADMIN, samplePg, uniq } from '../support/env'
import { uiLogin } from '../support/ui'

type Account = 'reader' | 'writer' | 'superuser'

async function fillNewDatasource(page: Page, account: Account, name: string, password?: string): Promise<void> {
  const ds = samplePg(account)
  await page.goto('/datasources/new')
  const form = page.locator('[data-test="datasource-form"]')
  await expect(form).toBeVisible()
  await form.locator('input[name="name"]').fill(name)
  await expect(form.locator('[data-test="type-POSTGRESQL"] input')).toBeChecked()
  await expect(form.locator('[data-test="port"] input')).toHaveValue(String(ds.port))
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

  test.fixme('#36 US-84 基线全流程：保存后列表显示"只读"（等 #34）', async ({ page }) => {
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

  test.fixme('#36 US-84 VIEWER 调数据源新建接口返回 403（等 #34）', async () => {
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

  test.fixme('#36 US-12-3/4 写账号勾选风险确认后保存，列表显示"有写权限，已确认风险"（等 #34）', async ({ page }) => {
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

  test.fixme('#36 US-12-3 接口：写账号未确认 → 422 WRITE_RISK_UNACKNOWLEDGED；超级用户 → 422 SUPERUSER_FORBIDDEN（等 #34）', async () => {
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
