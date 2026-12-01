// Browser helpers: log in through the real login page.
import { expect, type Page } from '@playwright/test'

// Element Plus puts extra attributes either on the <input> itself (el-input) or on the wrapper
// (el-input-number); these selectors match both.
export const SEARCH = 'input[data-test="list-search"], [data-test="list-search"] input'
export const PORT = 'input[data-test="port"], [data-test="port"] input'

/** Fills the login page and waits until the app layout shows the user (US-02). */
export async function uiLogin(page: Page, username: string, password: string, path = '/login'): Promise<void> {
  await page.goto(path)
  await page.locator('input[name="username"]').fill(username)
  await page.locator('input[name="password"]').fill(password)
  await page.getByRole('button', { name: '登录' }).click()
  await expect(page.locator('[data-test="logout"]')).toBeVisible()
}

/** Texts of the side menu items, in order (US-06). */
export async function menuItems(page: Page): Promise<string[]> {
  const items = page.locator('[data-test="menu"] .el-menu-item')
  await expect(items.first()).toBeVisible()
  return (await items.allInnerTexts()).map((t) => t.trim())
}
