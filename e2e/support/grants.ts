// Who may use the datasources of the specs (PRD US-95). A new datasource is for ADMINs only, so the shared steps
// grant it by name to the editors of the same test, like an administrator would; it is never opened to all editors.
import { expect } from '@playwright/test'
import type { Api } from './api'

/** What one admin session has set up through the shared steps. Every test has its own session, so nothing leaks. */
const setups = new WeakMap<Api, { editorIds: number[]; datasourceIds: number[] }>()

function setupOf(admin: Api) {
  let setup = setups.get(admin)
  if (!setup) setups.set(admin, (setup = { editorIds: [], datasourceIds: [] }))
  return setup
}

/** Adds the users to the grants of a datasource, which must be restricted (the default of a new one). */
export async function grantDatasource(admin: Api, datasourceId: number, userIds: number[]): Promise<void> {
  const path = `/api/datasources/${datasourceId}/access`
  const res = await admin.get(path)
  expect(res.status(), await res.text()).toBe(200)
  const access = (await res.json()) as { accessMode: string; grants: { userId: number }[]; version: number }
  expect(access.accessMode, `datasource ${datasourceId}: usable by all editors, a grant would have no effect`).toBe('GRANTED')
  const saved = await admin.put(path, {
    accessMode: 'GRANTED',
    userIds: [...new Set([...access.grants.map((g) => g.userId), ...userIds])],
    version: access.version,
  })
  expect(saved.status(), await saved.text()).toBe(200)
}

export type AccessMode = 'ALL_EDITORS' | 'GRANTED'

/** Replaces the mode and the whole list, as saving the access panel does. */
export async function setAccess(admin: Api, datasourceId: number, accessMode: AccessMode, userIds: number[]): Promise<void> {
  const path = `/api/datasources/${datasourceId}/access`
  const res = await admin.get(path)
  expect(res.status(), await res.text()).toBe(200)
  const { version } = (await res.json()) as { version: number }
  const saved = await admin.put(path, { accessMode, userIds, version })
  expect(saved.status(), await saved.text()).toBe(200)
}

/** Called by `seedUser`: the editor may use the sample datasources this session has created so far, and later ones. */
export async function editorSeeded(admin: Api, userId: number): Promise<void> {
  const setup = setupOf(admin)
  setup.editorIds.push(userId)
  for (const id of setup.datasourceIds) await grantDatasource(admin, id, [userId])
}

/** Called by `createSyncedSampleDatasource`: the editors this session has seeded so far, and later ones, may use it. */
export async function sampleDatasourceCreated(admin: Api, datasourceId: number): Promise<void> {
  const setup = setupOf(admin)
  setup.datasourceIds.push(datasourceId)
  if (setup.editorIds.length > 0) await grantDatasource(admin, datasourceId, setup.editorIds)
}
