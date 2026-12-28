// "可见范围" (#643, #644, PRD US-98): setting it as a test step, and the dialog that charts, dashboards and reports share.
import { expect, type Locator, type Page } from '@playwright/test'
import type { Api } from './api'

/** Whatever a new chart or dashboard starts with. */
export async function share(
  ownerApi: Api, kind: 'charts' | 'dashboards', id: number, visibility: 'ALL_USERS' | 'SPECIFIC_USERS', userIds: number[],
): Promise<void> {
  const path = `/api/${kind}/${id}/visibility`
  const { version } = (await (await ownerApi.get(path)).json()) as { version: number }
  const saved = await ownerApi.put(path, { visibility, userIds, version })
  expect(saved.status(), await saved.text()).toBe(200)
}

export interface VisibilityInUi {
  mode?: 'UNPUBLISHED' | 'SPECIFIC_USERS' | 'ALL_USERS'
  /** User names, found through the search. */
  add?: string[]
  /** IDs. */
  remove?: number[]
}

export const visibilityDialog = (page: Page): Locator => page.locator('[data-test="visibility-dialog"]:visible')

/** Opens the dialog from `scope` (a page or a row of a list) and makes the changes, without saving. */
export async function draftVisibility(page: Page, scope: Page | Locator, change: VisibilityInUi): Promise<Locator> {
  await scope.locator('[data-test="set-visibility"]').click()
  const dialog = visibilityDialog(page)
  await expect(dialog.locator('[data-test="visibility-mode"]')).toBeVisible()
  if (change.mode) await dialog.locator(`[data-test="mode-${change.mode}"]`).click()
  for (const username of change.add ?? []) {
    await dialog.locator('input[data-test="user-search"], [data-test="user-search"] input').fill(username)
    const option = dialog.locator('[data-test^="user-option-"]')
    await expect(option).toHaveCount(1)
    await expect(option).toContainText(username)
    await option.getByRole('button').click()
  }
  for (const id of change.remove ?? []) await dialog.locator(`[data-test="member-remove-${id}"]`).click()
  return dialog
}

export async function setVisibilityInUi(page: Page, scope: Page | Locator, change: VisibilityInUi): Promise<void> {
  const dialog = await draftVisibility(page, scope, change)
  await dialog.locator('[data-test="visibility-save"]').click()
  await expect(dialog).toHaveCount(0)
}
