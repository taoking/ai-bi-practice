// US-02 登录、US-03 登出与会话（#36；后端 #29，前端 #30）。
import { expect, request, test } from '@playwright/test'
import { Api, expectError, seedUser } from '../support/api'
import { ADMIN, BASE_URL } from '../support/env'
import { uiLogin } from '../support/ui'

test.describe('US-02 登录 (#36)', () => {
  test('#36 US-02-1 管理员登录后进入数据源列表，右上角显示显示名和角色', async ({ page }) => {
    await uiLogin(page, ADMIN.username, ADMIN.password)
    await expect(page).toHaveURL(/\/datasources$/)
    await expect(page.locator('[data-test="display-name"]')).toHaveText(ADMIN.username)
    await expect(page.locator('[data-test="role"]')).toHaveText('管理员')
  })

  test('#36 US-02-1 EDITOR 进入图表列表、VIEWER 进入仪表盘列表', async ({ browser }) => {
    const admin = await Api.admin()
    for (const [role, path, label] of [
      ['EDITOR', '/charts', '编辑者'],
      ['VIEWER', '/dashboards', '查看者'],
    ] as const) {
      const u = await seedUser(admin, role)
      const ctx = await browser.newContext()
      const page = await ctx.newPage()
      await uiLogin(page, u.username, u.password)
      await expect(page).toHaveURL(new RegExp(`${path}$`))
      await expect(page.locator('[data-test="display-name"]')).toHaveText(u.displayName)
      await expect(page.locator('[data-test="role"]')).toHaveText(label)
      await ctx.close()
    }
    await admin.dispose()
  })

  test('#36 US-02-3 用户名或密码错误提示"用户名或密码错误"', async ({ page }) => {
    await page.goto('/login')
    await page.locator('input[name="username"]').fill(ADMIN.username)
    await page.locator('input[name="password"]').fill('wrong-Passw0rd')
    await page.getByRole('button', { name: '登录' }).click()
    await expect(page.getByText('用户名或密码错误')).toBeVisible()
    await expect(page).toHaveURL(/\/login/)
  })

  test('#36 US-02-5/6 登录后更换会话 ID；Cookie 带 HttpOnly、SameSite=Lax、Path=/', async () => {
    const api = await Api.anonymous()
    await api.refreshCsrf()
    // Make the server create a pre-login session, if it does so at all.
    await api.get('/api/auth/me')
    const before = await api.cookie('BI_SESSION')
    const token = await api.refreshCsrf()
    const res = await api.ctx.post('/api/auth/login', {
      data: { username: ADMIN.username, password: ADMIN.password },
      headers: { 'X-XSRF-TOKEN': token },
    })
    expect(res.status()).toBe(200)
    const setCookie = res
      .headersArray()
      .filter((h) => h.name.toLowerCase() === 'set-cookie' && h.value.startsWith('BI_SESSION='))
      .map((h) => h.value)
    expect(setCookie, 'login sets BI_SESSION').toHaveLength(1)
    expect(setCookie[0]).toMatch(/;\s*HttpOnly/i)
    expect(setCookie[0]).toMatch(/;\s*SameSite=Lax/i)
    expect(setCookie[0]).toMatch(/;\s*Path=\/(;|$)/i)
    expect(setCookie[0]).not.toMatch(/;\s*Secure/i) // BI_COOKIE_SECURE=false in .env.e2e
    const after = await api.cookie('BI_SESSION')
    expect(after).toBeTruthy()
    expect(after).not.toBe(before)
    await api.dispose()
  })

  test('#36 US-02-7 已登录访问 /login 直接跳到首页', async ({ page }) => {
    await uiLogin(page, ADMIN.username, ADMIN.password)
    await page.goto('/login')
    await expect(page).toHaveURL(/\/datasources$/)
  })
})

test.describe('US-03 登出与会话 (#36)', () => {
  test('#36 US-03-1 点"退出登录"后回到登录页，旧 Cookie 调接口返回 401', async ({ page, context }) => {
    await uiLogin(page, ADMIN.username, ADMIN.password)
    const oldCookies = await context.cookies()
    expect(oldCookies.some((c) => c.name === 'BI_SESSION')).toBe(true)

    await page.locator('[data-test="logout"]').click()
    await expect(page).toHaveURL(/\/login/)

    // Replay the pre-logout cookies in a fresh client: the session itself must be dead.
    const replay = await request.newContext({ baseURL: BASE_URL, storageState: { cookies: oldCookies, origins: [] } })
    await expectError(await replay.get('/api/auth/me'), 401, 'UNAUTHENTICATED')
    await expectError(await replay.get('/api/users'), 401, 'UNAUTHENTICATED')
    await replay.dispose()
  })

  test('#36 US-03-3 刷新页面后靠 /api/auth/me 恢复登录状态', async ({ page }) => {
    await uiLogin(page, ADMIN.username, ADMIN.password)
    await page.reload()
    await expect(page.locator('[data-test="display-name"]')).toHaveText(ADMIN.username)
    const me = await page.request.get('/api/auth/me')
    expect(me.status()).toBe(200)
    expect(await me.json()).toMatchObject({ username: ADMIN.username, role: 'ADMIN' })
  })

  test('#36 PRD §2.1 未登录访问受保护页面跳到 /login?redirect=，登录后回到原路径', async ({ page }) => {
    await page.goto('/users?page=1')
    await expect(page).toHaveURL(/\/login\?redirect=/)
    await page.locator('input[name="username"]').fill(ADMIN.username)
    await page.locator('input[name="password"]').fill(ADMIN.password)
    await page.getByRole('button', { name: '登录' }).click()
    await expect(page).toHaveURL(/\/users\?page=1$/)
  })
})
