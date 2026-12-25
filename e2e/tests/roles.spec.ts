// US-06 角色与菜单：按角色显示菜单、直接输入无权 URL 看到 403 页（#36；前端 #30）。
import { expect, test } from '@playwright/test'
import { Api, seedUser, type Role } from '../support/api'
import { ADMIN } from '../support/env'
import { menuItems, uiLogin } from '../support/ui'

const MENUS: Record<Role, string[]> = {
  ADMIN: ['数据源', '数据集', '图表', '仪表盘', '报表', '用户管理', '审计日志'],
  EDITOR: ['数据集', '图表', '仪表盘', '报表'],
  VIEWER: ['图表', '仪表盘', '报表'],
}

/** Pages a role may not open (PRD §1 / US-06). */
const FORBIDDEN: Record<Exclude<Role, 'ADMIN'>, string[]> = {
  EDITOR: ['/users', '/audit-logs', '/datasources', '/datasources/new', '/datasets/new-sql'],
  VIEWER: ['/users', '/audit-logs', '/datasources', '/datasources/new', '/datasets', '/charts/new'],
}

test.describe('US-06 角色与菜单 (#36)', () => {
  test('#36 US-06-2 ADMIN 菜单：数据源、数据集、图表、仪表盘、报表、用户管理、审计日志', async ({ page }) => {
    await uiLogin(page, ADMIN.username, ADMIN.password)
    expect(await menuItems(page)).toEqual(MENUS.ADMIN)
  })

  for (const role of ['EDITOR', 'VIEWER'] as const) {
    test(`#36 US-06-2 ${role} 菜单只显示有权的项`, async ({ page }) => {
      const admin = await Api.admin()
      const u = await seedUser(admin, role)
      await admin.dispose()
      await uiLogin(page, u.username, u.password)
      expect(await menuItems(page)).toEqual(MENUS[role])
    })

    test(`#36 PRD §2.3 / US-06 ${role} 直接输入无权页面的 URL 显示 403 页`, async ({ page }) => {
      const admin = await Api.admin()
      const u = await seedUser(admin, role)
      await admin.dispose()
      await uiLogin(page, u.username, u.password)
      for (const path of FORBIDDEN[role]) {
        await page.goto(path)
        // The 403 page is shown under the original URL (架构 §3.2), not a blank page or a redirect.
        await expect(page, path).toHaveURL(new RegExp(`${path.replace(/[/]/g, '\\/')}$`))
        await expect(page.getByText('没有权限访问此页面'), path).toBeVisible()
        await expect(page.locator('.el-result__title'), path).toHaveText('403')
      }
    })
  }

  test('#36 US-06-3 EDITOR、VIEWER 看不到用户管理和数据源的按钮（入口不可达）', async ({ browser }) => {
    const admin = await Api.admin()
    for (const role of ['EDITOR', 'VIEWER'] as const) {
      const u = await seedUser(admin, role)
      const ctx = await browser.newContext()
      const page = await ctx.newPage()
      await uiLogin(page, u.username, u.password)
      for (const [path, button] of [
        ['/users', 'user-create'],
        ['/datasources', 'datasource-create'],
      ] as const) {
        await page.goto(path)
        await expect(page.getByText('没有权限访问此页面'), `${role} ${path}`).toBeVisible()
        await expect(page.locator(`[data-test="${button}"]`), `${role} ${path}`).toHaveCount(0)
        await expect(page.locator('[data-test="list-table"]'), `${role} ${path}`).toHaveCount(0)
      }
      await ctx.close()
    }
    await admin.dispose()
  })
})
