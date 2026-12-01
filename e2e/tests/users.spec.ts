// US-05 用户管理，含禁用 / 重置密码后原会话失效（#36；后端 #31，前端 #32）。
import { expect, test, type Page } from '@playwright/test'
import { Api, expectError, PASSWORD, seedUser } from '../support/api'
import { ADMIN, uniq } from '../support/env'
import { SEARCH, uiLogin } from '../support/ui'

function row(page: Page, username: string) {
  // Exact username match: a search for "admin" also finds e.g. "e2e-owner-admin-…".
  return page.locator('[data-test="list-table"] .el-table__body tr', {
    has: page.locator('[data-test="username"]', { hasText: new RegExp(`^${username.replace(/[.*+?^${}()|[\]\\]/g, '\\$&')}$`) }),
  })
}

async function searchUser(page: Page, username: string): Promise<void> {
  await page.locator(SEARCH).fill(username)
  await expect(row(page, username)).toHaveCount(1)
}

test.describe('US-05 用户管理：界面 (#36)', () => {
  test('#36 US-05-2 管理员在界面新建用户，新用户能登录', async ({ page, browser }) => {
    const username = uniq('e2e-ui-')
    await uiLogin(page, ADMIN.username, ADMIN.password)
    await page.goto('/users')
    await page.locator('[data-test="user-create"]').click()
    const dialog = page.locator('[data-test="user-form-dialog"]')
    await dialog.locator('input[name="username"]').fill(username)
    await dialog.locator('input[name="displayName"]').fill('界面 新建')
    await dialog.locator('[data-test="role-EDITOR"]').click()
    await dialog.locator('input[name="password"]').fill(PASSWORD)
    await dialog.locator('[data-test="user-form-submit"]').click()
    await expect(page.getByText('已新建用户「界面 新建」')).toBeVisible()
    await searchUser(page, username)
    await expect(row(page, username)).toContainText('编辑者')
    await expect(row(page, username).locator('[data-test="status"]')).toHaveText('启用')

    const ctx = await browser.newContext()
    const p2 = await ctx.newPage()
    await uiLogin(p2, username, PASSWORD)
    await expect(p2.locator('[data-test="role"]')).toHaveText('编辑者')
    await ctx.close()
  })

  test('#36 US-05-4 修改显示名和角色；角色变更从下一个请求起生效', async ({ page }) => {
    const admin = await Api.admin()
    const u = await seedUser(admin, 'EDITOR')
    const userSession = await Api.login(u.username, u.password)
    expect((await (await userSession.get('/api/auth/me')).json()).role).toBe('EDITOR')

    await uiLogin(page, ADMIN.username, ADMIN.password)
    await page.goto('/users')
    await searchUser(page, u.username)
    await row(page, u.username).locator('[data-test="edit"]').click()
    const dialog = page.locator('[data-test="user-form-dialog"]')
    await expect(dialog.locator('input[name="username"]')).toBeDisabled()
    // The dialog loads the user first and then overwrites the form; wait for that (behind a mask).
    await expect(dialog.locator('input[name="displayName"]')).toHaveValue(u.displayName)
    await dialog.locator('input[name="displayName"]').fill('改过的显示名')
    await dialog.locator('[data-test="role-VIEWER"]').click()
    await dialog.locator('[data-test="user-form-submit"]').click()
    await expect(page.getByText('已保存「改过的显示名」')).toBeVisible()
    await expect(row(page, u.username)).toContainText('查看者')

    // Same session, next request: the new role applies (US-05, ADR-004 §7).
    const me = await (await userSession.get('/api/auth/me')).json()
    expect(me).toMatchObject({ role: 'VIEWER', displayName: '改过的显示名' })
    await userSession.dispose()
    await admin.dispose()
  })

  test('#36 US-05-6 界面禁用后，原会话下一个请求 401，再登录 403 ACCOUNT_DISABLED；启用后能登录', async ({ page }) => {
    const admin = await Api.admin()
    const u = await seedUser(admin, 'VIEWER')
    const userSession = await Api.login(u.username, u.password)

    await uiLogin(page, ADMIN.username, ADMIN.password)
    await page.goto('/users')
    await searchUser(page, u.username)
    await row(page, u.username).locator('[data-test="disable"]').click()
    await page.getByRole('dialog').getByRole('button', { name: '禁用' }).click()
    await expect(row(page, u.username).locator('[data-test="status"]')).toHaveText('禁用')

    await expectError(await userSession.get('/api/auth/me'), 401, 'UNAUTHENTICATED')
    const again = await Api.anonymous()
    const body = await expectError(await again.tryLogin(u.username, u.password), 403, 'ACCOUNT_DISABLED')
    expect(body.message).toContain('账号已禁用')

    await row(page, u.username).locator('[data-test="enable"]').click()
    await expect(row(page, u.username).locator('[data-test="status"]')).toHaveText('启用')
    expect((await again.tryLogin(u.username, u.password)).status()).toBe(200)
    await again.dispose()
    await userSession.dispose()
    await admin.dispose()
  })

  test('#36 US-05-6 被禁用的用户在浏览器里下一次操作被送回登录页', async ({ browser }) => {
    const admin = await Api.admin()
    const u = await seedUser(admin, 'EDITOR')
    const ctx = await browser.newContext()
    const page = await ctx.newPage()
    await uiLogin(page, u.username, u.password)
    expect((await admin.post(`/api/users/${u.id}/disable`)).status()).toBe(200)
    await page.reload()
    await expect(page).toHaveURL(/\/login/)
    await ctx.close()
    await admin.dispose()
  })

  test('#36 US-05-5 界面重置密码：原会话失效，旧密码不能登录，新密码能登录', async ({ page }) => {
    const admin = await Api.admin()
    const u = await seedUser(admin, 'EDITOR')
    const userSession = await Api.login(u.username, u.password)
    const newPassword = 'e2e-New-Passw0rd'

    await uiLogin(page, ADMIN.username, ADMIN.password)
    await page.goto('/users')
    await searchUser(page, u.username)
    await row(page, u.username).locator('[data-test="reset-password"]').click()
    const dialog = page.locator('[data-test="reset-password-dialog"]')
    await dialog.locator('input[name="newPassword"]').fill(newPassword)
    await dialog.locator('input[name="confirm"]').fill(newPassword)
    await dialog.locator('[data-test="reset-password-submit"]').click()
    await expect(page.getByText(`已重置「${u.displayName}」的密码`)).toBeVisible()

    await expectError(await userSession.get('/api/auth/me'), 401, 'UNAUTHENTICATED')
    const fresh = await Api.anonymous()
    await expectError(await fresh.tryLogin(u.username, u.password), 401, 'BAD_CREDENTIALS')
    expect((await fresh.tryLogin(u.username, newPassword)).status()).toBe(200)
    await fresh.dispose()
    await userSession.dispose()
    await admin.dispose()
  })

  test('#36 US-05-8 界面删除没有资源的用户', async ({ page }) => {
    const admin = await Api.admin()
    const u = await seedUser(admin, 'VIEWER')
    await uiLogin(page, ADMIN.username, ADMIN.password)
    await page.goto('/users')
    await searchUser(page, u.username)
    await row(page, u.username).locator('[data-test="delete"]').click()
    await page.getByRole('dialog').getByRole('button', { name: '删除' }).click()
    await expect(page.getByText(`已删除「${u.displayName}」`)).toBeVisible()
    await expect(row(page, u.username)).toHaveCount(0)
    expect((await admin.get(`/api/users/${u.id}`)).status()).toBe(404)
    await admin.dispose()
  })

  test('#36 US-05-9 管理员自己的行不能禁用、删除', async ({ page }) => {
    await uiLogin(page, ADMIN.username, ADMIN.password)
    await page.goto('/users')
    await searchUser(page, ADMIN.username)
    const self = page.locator(`[data-test="actions-${ADMIN.username}"]`)
    await expect(self.locator('[data-test="self-hint"]')).toHaveText('不能禁用或删除自己')
    await expect(self.locator('[data-test="disable"]')).toHaveCount(0)
    await expect(self.locator('[data-test="delete"]')).toHaveCount(0)
  })
})

test.describe('US-05 用户管理：会话撤销 (#36)', () => {
  test('#36 US-05-7 禁用后直接恢复：原会话期间不发请求，之后仍 401，重新登录成功', async () => {
    const admin = await Api.admin()
    const u = await seedUser(admin, 'EDITOR')
    const userSession = await Api.login(u.username, u.password)
    expect((await admin.post(`/api/users/${u.id}/disable`)).status()).toBe(200)
    expect((await admin.post(`/api/users/${u.id}/enable`)).status()).toBe(200)
    await expectError(await userSession.get('/api/auth/me'), 401, 'UNAUTHENTICATED')
    const again = await Api.anonymous()
    expect((await again.tryLogin(u.username, u.password)).status()).toBe(200)
    expect((await again.get('/api/auth/me')).status()).toBe(200)
    await again.dispose()
    await userSession.dispose()
    await admin.dispose()
  })

  test('#36 US-05-5 重置密码前的会话之后一律 401（多个会话）', async () => {
    const admin = await Api.admin()
    const u = await seedUser(admin, 'VIEWER')
    const s1 = await Api.login(u.username, u.password)
    const s2 = await Api.login(u.username, u.password)
    expect((await admin.post(`/api/users/${u.id}/reset-password`, { newPassword: 'e2e-Other-Passw0rd' })).status()).toBe(200)
    await expectError(await s1.get('/api/auth/me'), 401, 'UNAUTHENTICATED')
    await expectError(await s2.get('/api/auth/me'), 401, 'UNAUTHENTICATED')
    await s1.dispose()
    await s2.dispose()
    await admin.dispose()
  })
})
