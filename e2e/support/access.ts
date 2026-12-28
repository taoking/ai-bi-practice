// One restricted datasource with published content on it, and the people around it (PRD US-95, CR-007 §4).
import { expect, type APIResponse } from '@playwright/test'
import { Api, expectError, PASSWORD, seedUser, type User } from './api'
import { createSyncedSampleDatasource, createTableDatasetApi, type DatasetDto } from './chart'
import { amountSpec } from './crossFilter'
import { createPublicDashboardApi, regionFilter, type DashboardFilter } from './dashboard'
import { uniq } from './env'
import { setAccess } from './grants'
import { createChartApi, createPublicChartApi, fieldId } from './pivot'

/** `message` of the error; the pages add a full stop. */
export const NOT_GRANTED = '你没有这个数据源的使用授权，请联系管理员'

/** An EDITOR that nobody gave a grant: `seedUser` would. */
export async function createUngranted(admin: Api): Promise<User & { password: string }> {
  const username = uniq('e2e-nogrant-')
  const user = await admin.createUser({ username, displayName: `显示 ${username}`, role: 'EDITOR', password: PASSWORD })
  return { ...user, password: PASSWORD }
}

/** 403 for want of a grant, and nothing in the answer tells about what was refused. */
export async function expectNotGranted(res: APIResponse, secrets: string[] = []): Promise<void> {
  const error = await expectError(res, 403, 'DATASOURCE_NOT_GRANTED')
  expect(error.message).toBe(NOT_GRANTED)
  expect(error.details ?? null).toBeNull()
  expect(error.fieldErrors ?? []).toEqual([])
  const text = await res.text()
  for (const secret of ['sales_orders', 'SELECT', ...secrets]) expect(text).not.toContain(secret)
}

/** Order date as a `DATE_RANGE` filter. */
export function dateFilter(dataset: DatasetDto, id = 'by-date'): DashboardFilter {
  return {
    ...regionFilter(dataset, id), name: '下单日期', type: 'DATE_RANGE',
    fieldId: fieldId(dataset, 'order_date'),
  }
}

/**
 * Everything belongs to `owner`, an EDITOR with a grant. The dashboard shows `source` (cross filter on region),
 * `total`, and `city`, which neither the region filter nor the cross filter reaches. They are open to every user;
 * `spare` is on no dashboard, only for the owner, and stays as it was created.
 */
export async function accessFixture(admin: Api) {
  const ds = await createSyncedSampleDatasource(admin, 'pg', 'e2e-access-')
  const owner = await seedUser(admin, 'EDITOR', 'e2e-access-')
  const stranger = await createUngranted(admin)
  const ownerApi = await Api.login(owner.username, owner.password)
  const strangerApi = await Api.login(stranger.username, stranger.password)
  const dataset = await createTableDatasetApi(ownerApi, ds.id, ds.schema, 'sales_orders')
  const chart = (prefix: string, type: string, columns: string[], extra = {}) =>
    createPublicChartApi(ownerApi, `e2e-access-${prefix}-`, amountSpec(dataset, type, columns, extra))
  const source = await chart('source', 'TABLE', ['region'])
  const total = await chart('total', 'KPI', [])
  const city = await chart('city', 'TABLE', ['city'])
  const spare = await createChartApi(ownerApi, 'e2e-access-spare-', amountSpec(dataset, 'TABLE', ['channel']))
  const region = { fieldId: fieldId(dataset, 'region') }
  const dashboard = await createPublicDashboardApi(
    ownerApi,
    [
      { chartId: source.id, x: 0, y: 0, w: 6, h: 4, crossFilter: { fields: [region], excludedChartIds: [city.id] } },
      { chartId: total.id, x: 6, y: 0, w: 6, h: 4 },
      { chartId: city.id, x: 0, y: 4, w: 6, h: 4 },
    ],
    [{ ...regionFilter(dataset), excludedChartIds: [city.id] }, dateFilter(dataset)],
  )
  return {
    ds, owner, stranger, ownerApi, strangerApi, dataset, charts: { source, total, city, spare }, region, dashboard,
    /** Also restricts the datasource again: a test that failed while it was open must not show it to the next ones. */
    dispose: async () => {
      try {
        await setAccess(admin, ds.id, 'GRANTED', [])
      } finally {
        await Promise.all([ownerApi.dispose(), strangerApi.dispose()])
      }
    },
  }
}
export type AccessFixture = Awaited<ReturnType<typeof accessFixture>>
