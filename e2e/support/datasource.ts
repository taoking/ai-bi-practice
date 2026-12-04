// Datasource helpers shared by specs.
import { expect } from '@playwright/test'
import type { Api } from './api'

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
