// US-70 列表页：搜索、翻页、排序保留搜索词、空列表引导（#36；前端 #32，后端 #31）。
// Runs on the user list (the only list with data in Sprint 1; the datasource list needs #34).
import { expect, test, type Page } from '@playwright/test'
import { Api, PASSWORD } from '../support/api'
import { ADMIN, uniq } from '../support/env'
import { uiLogin } from '../support/ui'

const COUNT = 23 // 10 per page → 3 pages, last one has 3 rows

function usernames(page: Page) {
  return page.locator('[data-test="list-table"] [data-test="username"]')
}

let prefix: string

test.beforeAll(async () => {
  prefix = uniq('e2e-list-')
  const admin = await Api.admin()
  for (let i = 0; i < COUNT; i++) {
    await admin.createUser({
      username: `${prefix}-${String(i).padStart(2, '0')}`,
      displayName: `列表 ${i}`,
      role: 'VIEWER',
      password: PASSWORD,
    })
  }
  await admin.dispose()
})

test.describe('US-70 列表页 (#36)', () => {
  test('#36 US-70-1/2 搜索防抖后只发一次请求，结果与总数正确', async ({ page }) => {
    await uiLogin(page, ADMIN.username, ADMIN.password)
    await page.goto('/users')
    await expect(page.locator('[data-test="list-table"]')).toBeVisible()

    const searches: string[] = []
    page.on('request', (r) => {
      const url = new URL(r.url())
      if (url.pathname === '/api/users' && url.searchParams.has('q')) searches.push(url.searchParams.get('q')!)
    })
    await page.locator('[data-test="list-search"] input').pressSequentially(prefix, { delay: 20 })
    await expect(page.locator('[data-test="list-pagination"]')).toContainText(`共 ${COUNT} 条`)
    // Typed faster than 300 ms per key: one request with the whole term (US-70 防抖 300 毫秒).
    expect(searches).toEqual([prefix])
    // Search is case-insensitive (PRD §2.6).
    await page.locator('[data-test="list-search"] input').fill(prefix.toUpperCase())
    await expect(page.locator('[data-test="list-pagination"]')).toContainText(`共 ${COUNT} 条`)
  })

  test('#36 US-70-1/2 翻页与每页条数，切换页码、排序时保留搜索词', async ({ page }) => {
    await uiLogin(page, ADMIN.username, ADMIN.password)
    await page.goto('/users')
    await page.locator('[data-test="list-search"] input').fill(prefix)
    const pagination = page.locator('[data-test="list-pagination"]')
    await expect(pagination).toContainText(`共 ${COUNT} 条`)

    // 10 per page.
    await pagination.locator('.el-select').click()
    await page.locator('.el-select-dropdown__item', { hasText: '10条/页' }).click()
    await expect(usernames(page)).toHaveCount(10)

    // Sort by username ascending: page 1 = 00..09.
    await page.locator('[data-test="list-table"] th', { hasText: '用户名' }).locator('.sort-caret.ascending').click()
    await expect(usernames(page).first()).toHaveText(`${prefix}-00`)
    await expect(usernames(page).last()).toHaveText(`${prefix}-09`)

    const lastRequest = page.waitForRequest((r) => new URL(r.url()).searchParams.get('page') === '3')
    await pagination.locator('.el-pager li', { hasText: /^3$/ }).click()
    const url = new URL((await lastRequest).url())
    expect(url.searchParams.get('q')).toBe(prefix)
    expect(url.searchParams.get('size')).toBe('10')
    expect(url.searchParams.get('sort')).toBe('username,asc')
    await expect(usernames(page)).toHaveText([`${prefix}-20`, `${prefix}-21`, `${prefix}-22`])
    await expect(page.locator('[data-test="list-search"] input')).toHaveValue(prefix)

    // Descending keeps the term too.
    const sortRequest = page.waitForRequest((r) => new URL(r.url()).searchParams.get('sort') === 'username,desc')
    await page.locator('[data-test="list-table"] th', { hasText: '用户名' }).locator('.sort-caret.descending').click()
    expect(new URL((await sortRequest).url()).searchParams.get('q')).toBe(prefix)
    await expect(pagination).toContainText(`共 ${COUNT} 条`)
  })

  test('#36 US-70-3 没有匹配结果时显示空状态和"清除搜索"', async ({ page }) => {
    await uiLogin(page, ADMIN.username, ADMIN.password)
    await page.goto('/users')
    const term = `${prefix}-none`
    await page.locator('[data-test="list-search"] input').fill(term)
    await expect(page.locator('[data-test="list-empty"]')).toContainText(`没有与「${term}」匹配的用户`)
    await page.locator('[data-test="list-clear-search"]').click()
    await expect(page.locator('[data-test="list-search"] input')).toHaveValue('')
    await expect(usernames(page).first()).toBeVisible()
  })

  test('#36 PRD §2.6 接口：分页结构、越过末页、非法参数 400', async () => {
    const admin = await Api.admin()
    const q = encodeURIComponent(prefix)
    const page2 = await (await admin.get(`/api/users?q=${q}&page=2&size=10&sort=username,asc`)).json()
    expect(page2).toMatchObject({ page: 2, size: 10, total: COUNT })
    expect(page2.items.map((u: { username: string }) => u.username)).toEqual(
      Array.from({ length: 10 }, (_, i) => `${prefix}-${String(10 + i).padStart(2, '0')}`),
    )
    const beyond = await (await admin.get(`/api/users?q=${q}&page=9&size=10`)).json()
    expect(beyond).toMatchObject({ items: [], total: COUNT })
    for (const bad of ['page=0', 'size=101', 'sort=password,asc']) {
      expect((await admin.get(`/api/users?${bad}`)).status(), bad).toBe(400)
    }
    await admin.dispose()
  })
})
