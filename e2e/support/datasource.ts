// Datasource helpers shared by specs.
import { expect, type Page } from '@playwright/test'
import type { Api } from './api'
import { sampleDb, type SampleDb } from './env'
import { PORT } from './ui'

export type SyncStatus = 'NEVER' | 'RUNNING' | 'SUCCEEDED' | 'FAILED'

/** Subset of the `Datasource` schema the specs look at; the full body is kept for comparisons. */
export interface DatasourceDetail {
  id: number
  name: string
  host: string
  version: number
  updatedAt: string
  sync: { status: SyncStatus; [k: string]: unknown }
  [k: string]: unknown
}

/** Upper bound for the automatic sync after create (sample databases sync in well under a second). */
export const SYNC_SETTLE_TIMEOUT_MS = 60_000

export async function fillNewDatasource(
  page: Page,
  account: 'reader' | 'writer' | 'superuser',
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

/** GET /api/datasources/{id} as the given session; fails the test unless 200. */
export async function getDatasource(api: Api, id: number): Promise<DatasourceDetail> {
  const res = await api.get(`/api/datasources/${id}`)
  expect(res.status(), await res.text()).toBe(200)
  return (await res.json()) as DatasourceDetail
}

/**
 * Since Sprint 3 a new datasource triggers one asynchronous metadata sync (openapi
 * createDatasource step 7): `sync.status` goes NEVER → RUNNING → SUCCEEDED / FAILED.
 * Polls the detail until that sync has finished and returns the settled detail, so a
 * before / after snapshot taken from it is stable and still shows any sync a request triggered.
 */
export async function waitForSyncSettled(admin: Api, id: number): Promise<DatasourceDetail> {
  let detail: DatasourceDetail | undefined
  await expect
    .poll(
      async () => {
        detail = await getDatasource(admin, id)
        return detail.sync.status
      },
      {
        message: `datasource ${id}: automatic sync after create did not finish`,
        timeout: SYNC_SETTLE_TIMEOUT_MS,
        intervals: [100, 250, 500, 1_000],
      },
    )
    .toMatch(/^(SUCCEEDED|FAILED)$/)
  return detail!
}
