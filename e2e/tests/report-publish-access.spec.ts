// 报表 Sprint 2 验收（#564，R-21）：CR-008 §7.2 每个出口的权限，发布前后各一遍；参数候选值的数据集同样要授权；
// 其他人只看到通用报错；409 引用列表里无权查看的报表遮名；管理员按数据源查得到全部涉及的报表（PRD US-95～97、US-72）。
// Sprint 1 的 8 个接口的未发布矩阵在 report-access.spec.ts。
import { expect, test, type APIResponse } from '@playwright/test'
import { createUngranted, expectNotGranted } from '../support/access'
import { Api, expectError, seedUser } from '../support/api'
import { createSqlDatasetApi, createSyncedSampleDatasource, createTableDatasetApi, sampleTableSqlRef } from '../support/chart'
import { EXPECTED, uniq } from '../support/env'
import { grantDatasource, setAccess } from '../support/grants'
import { fieldId } from '../support/pivot'
import {
  buildQueryRowsOverflowTemplate,
  buildT1Template,
  buildValueNotUniqueTemplate,
  createReportApi,
  type ReportPageDto,
  type ReportTemplateDto,
} from '../support/report'
import {
  createSampleDatasets,
  exportReport,
  onDatasets,
  publishReport,
  renderReport,
  reportDetail,
  reportSample,
  resultTable,
  unpublishReport,
  type SampleDatasets,
} from '../support/reportCases'
import { SEARCH, uiLogin } from '../support/ui'

const MASKED = '（无权查看的报表）'
const REGIONS = EXPECTED.sales_orders.by_region.map((r) => r.region).sort()

type User = Awaited<ReturnType<typeof seedUser>>

/**
 * T1 with parameters whose orders are in one datasource and whose regions to choose from are in another one, so that
 * the second is in use only as `optionSource`.
 */
async function fixture(admin: Api, prefix: string) {
  const orderDs = await createSyncedSampleDatasource(admin, 'pg', `${prefix}o-`)
  const regionDs = await createSyncedSampleDatasource(admin, 'mysql', `${prefix}r-`)
  const owner = await seedUser(admin, 'EDITOR', prefix)
  const ownerApi = await Api.login(owner.username, owner.password)
  const datasets = await createSampleDatasets(ownerApi, orderDs, regionDs)
  const template = onDatasets(reportSample('valid/t1-with-parameter').template, datasets)
  const report = await createReportApi(ownerApi, template, uniq(`${prefix}rpt-`), '内部说明')
  return { orderDs, regionDs, owner, ownerApi, datasets, template, report }
}

/** Nothing of a refused answer tells about the report, its template or its data. */
async function expectNothingTold(res: APIResponse, secrets: string[]): Promise<void> {
  const text = await res.text()
  for (const secret of ['sales_orders', 'SELECT', 'templateVersion', 'c-a3', 'optionSource', '103974.7', ...secrets]) {
    expect(text, `must not tell "${secret}"`).not.toContain(secret)
  }
}

type Exit = 'detail' | 'template' | 'update' | 'publish' | 'unpublish' | 'delete' | 'render' | 'export' | 'values'
const READING: readonly Exit[] = ['detail', 'render', 'export', 'values']
const WRITING: readonly Exit[] = ['template', 'update', 'publish', 'unpublish', 'delete']

function exitCalls(id: number, version: number, template: ReportTemplateDto): Record<Exit, (api: Api) => Promise<APIResponse>> {
  const path = `/api/reports/${id}`
  return {
    detail: (api) => api.get(path),
    template: (api) => api.get(`${path}/template`),
    update: (api) => api.put(path, { name: uniq('越权修改-'), description: null, template, version }),
    publish: (api) => api.post(`${path}/publish`, { version }),
    unpublish: (api) => api.post(`${path}/unpublish`, { version }),
    delete: (api) => api.delete(path),
    render: (api) => api.post(`${path}/render`, {}),
    export: (api) => api.post(`${path}/export`, {}),
    values: (api) => api.get(`${path}/parameters/p-region/values`),
  }
}

async function listTotal(api: Api, name: string): Promise<number> {
  const res = await api.get(`/api/reports?q=${encodeURIComponent(name)}`)
  expect(res.status(), await res.text()).toBe(200)
  const page = (await res.json()) as ReportPageDto
  expect(page.items).toHaveLength(page.total)
  return page.total
}

test.describe('报表 Sprint 2：发布与每个出口的权限 (#564)', () => {
  test('#564 US-97 §7.2 每个出口：未发布时查看者、其他编辑者、授权被撤销的所有者、被改成查看者的所有者都拿不到；发布后都能看、导出、查候选值，但不能改；取消发布后立即失效', async () => {
    const admin = await Api.admin()
    const viewer = await seedUser(admin, 'VIEWER', 'e2e-pa1-')
    const other = await seedUser(admin, 'EDITOR', 'e2e-pa1-')
    const stranger = await createUngranted(admin)
    const apis = await Promise.all([viewer, other, stranger].map((u) => Api.login(u.username, u.password)))
    const [viewerApi, otherApi, strangerApi] = apis
    const f = await fixture(admin, 'e2e-pa1-')
    const { report } = f
    const secrets = [f.orderDs.name, f.regionDs.name, f.datasets.orders.name, f.datasets.regions.name, '内部说明']
    let calls = exitCalls(report.id, report.version, f.template)
    const refused = async (who: string, api: Api, exits: readonly Exit[], code: string): Promise<void> => {
      for (const exit of exits) {
        await test.step(`${who}：${exit} → 403 ${code}`, async () => {
          const res = await calls[exit](api)
          await expectError(res, 403, code)
          await expectNothingTold(res, [...secrets, report.name])
        })
      }
    }
    const allowed = async (who: string, api: Api): Promise<void> => {
      await test.step(`${who}：能看、导出、查候选值`, async () => {
        const detail = await calls.detail(api)
        expect(detail.status(), who).toBe(200)
        const text = await detail.text()
        for (const hidden of ['template', 'sources', 'filters', 'optionSource', 'datasetId', 'fieldId', ...secrets.slice(0, 4)]) {
          expect(text, `detail does not tell "${hidden}"`).not.toContain(`"${hidden}`)
        }
        expect((JSON.parse(text) as { parameters: unknown }).parameters).toEqual([
          expect.objectContaining({ id: 'p-month', name: '月份', type: 'MONTH', required: true, hasOptions: false }),
          expect.objectContaining({ id: 'p-region', name: '区域', type: 'SINGLE_SELECT', required: true, hasOptions: true }),
        ])
        expect(resultTable(await renderReport(api, report.id)).matrix.at(-1)!.at(-1)).toBe('103974.7')
        expect((await exportReport(api, report.id, undefined, [1, 2])).table.matrix.at(-1)!.at(-1)).toBe('103974.7')
        const values = await calls.values(api)
        expect(values.status(), await values.text()).toBe(200)
        const body = (await values.json()) as { values: string[]; truncated: boolean }
        // All regions, not only those the filters of the report would leave.
        expect({ ...body, values: [...body.values].sort() }).toEqual({ values: REGIONS, truncated: false })
      })
    }
    /** Without this, "has a grant and is refused all the same" could be a refusal for want of the grant. */
    const expectGranted = async (who: string, api: Api): Promise<void> => {
      const res = await api.post('/api/reports/preview', { template: f.template })
      expect(res.status(), `${who} may use both datasources: ${await res.text()}`).toBe(200)
    }
    try {
      // ---- not published ----
      const spare = await createReportApi(f.ownerApi, f.template, uniq('e2e-pa1-spare-'))
      const before = await reportDetail(admin, report.id)
      for (const api of [viewerApi, otherApi, strangerApi]) expect(await listTotal(api, report.name)).toBe(0)
      expect(await listTotal(admin, report.name)).toBe(1)
      await allowed('管理员', admin)
      await allowed('所有者', f.ownerApi)
      await refused('查看者', viewerApi, READING, 'RESOURCE_NOT_VISIBLE')
      await refused('查看者', viewerApi, WRITING, 'FORBIDDEN')
      await expectGranted('有授权的其他编辑者', otherApi)
      await refused('有授权的其他编辑者', otherApi, [...READING, ...WRITING], 'RESOURCE_NOT_VISIBLE')
      await refused('没有授权的编辑者', strangerApi, [...READING, ...WRITING], 'RESOURCE_NOT_VISIBLE')

      // Losing only the datasource of the values to choose from is enough to lose the results.
      await setAccess(admin, f.regionDs.id, 'GRANTED', [])
      for (const exit of ['template', 'update', 'publish', 'render', 'export', 'values'] as const) {
        await test.step(`授权被撤销的所有者：${exit} → 403 DATASOURCE_NOT_GRANTED`, async () => {
          await expectNotGranted(await calls[exit](f.ownerApi), secrets)
        })
      }
      expect((await calls.detail(f.ownerApi)).status()).toBe(200)
      expect(await listTotal(f.ownerApi, report.name)).toBe(1)
      // Taking back needs no grant, also when there is nothing to take back.
      expect(await unpublishReport(f.ownerApi, spare.id)).toMatchObject({ visibility: 'UNPUBLISHED', version: spare.version + 1 })
      expect(await reportDetail(admin, report.id), 'nothing has changed').toEqual(before)

      // ---- published ----
      await setAccess(admin, f.regionDs.id, 'GRANTED', [f.owner.id, other.id])
      const published = await publishReport(f.ownerApi, report.id)
      await publishReport(f.ownerApi, spare.id)
      calls = exitCalls(report.id, published.version, f.template)
      await expectGranted('有授权的其他编辑者', otherApi)
      expect(await listTotal(otherApi, report.name)).toBe(1)
      await allowed('有授权的其他编辑者', otherApi)
      await refused('有授权的其他编辑者', otherApi, WRITING, 'FORBIDDEN')
      await setAccess(admin, f.regionDs.id, 'GRANTED', [])
      await setAccess(admin, f.orderDs.id, 'GRANTED', [])
      for (const [who, api] of [
        ['查看者', viewerApi], ['没有授权的编辑者', strangerApi], ['授权被撤销的所有者', f.ownerApi],
      ] as const) {
        expect(await listTotal(api, report.name), who).toBe(1)
        await allowed(who, api)
      }
      await refused('查看者', viewerApi, WRITING, 'FORBIDDEN')
      await refused('没有授权的编辑者', strangerApi, WRITING, 'FORBIDDEN')
      for (const exit of ['template', 'update', 'publish'] as const) await expectNotGranted(await calls[exit](f.ownerApi), secrets)
      expect(await reportDetail(admin, report.id), 'nothing has changed').toEqual(published)

      // ---- taken back or deleted, which needs no grant ----
      expect((await f.ownerApi.delete(`/api/reports/${spare.id}`)).status(), '授权被撤销的所有者：delete').toBe(204)
      const takenBack = await unpublishReport(f.ownerApi, report.id)
      calls = exitCalls(report.id, takenBack.version, f.template)
      for (const [who, api] of [['查看者', viewerApi], ['没有授权的编辑者', strangerApi]] as const) {
        expect(await listTotal(api, report.name), who).toBe(0)
        await refused(who, api, READING, 'RESOURCE_NOT_VISIBLE')
      }
      for (const exit of ['render', 'export', 'values'] as const) await expectNotGranted(await calls[exit](f.ownerApi), secrets)

      // An owner who is a viewer by now is like any other viewer, whatever the grants were.
      for (const ds of [f.orderDs, f.regionDs]) await setAccess(admin, ds.id, 'GRANTED', [f.owner.id])
      await expectGranted('所有者', f.ownerApi)
      const user = await admin.getUser(f.owner.id)
      const demoted = await admin.put(`/api/users/${user.id}`, { displayName: user.displayName, role: 'VIEWER', version: user.version })
      expect(demoted.status(), await demoted.text()).toBe(200)
      const formerOwner = await Api.login(f.owner.username, f.owner.password)
      apis.push(formerOwner)
      expect(await listTotal(formerOwner, report.name)).toBe(0)
      await refused('被改成查看者的所有者', formerOwner, READING, 'RESOURCE_NOT_VISIBLE')
      await refused('被改成查看者的所有者', formerOwner, WRITING, 'FORBIDDEN')
      expect(await reportDetail(admin, report.id), 'nothing has changed').toEqual(takenBack)

      const again = await publishReport(admin, report.id)
      calls = exitCalls(report.id, again.version, f.template)
      expect(await listTotal(formerOwner, report.name)).toBe(1)
      await allowed('被改成查看者的所有者', formerOwner)
      await refused('被改成查看者的所有者', formerOwner, WRITING, 'FORBIDDEN')
      expect(await reportDetail(admin, report.id), 'nothing has changed').toEqual(again)
    } finally {
      await Promise.all([...apis, f.ownerApi, admin].map((a) => a.dispose()))
    }
  })

  test('#641 指定的人：名单上的人能看、导出、查候选值，名单外的不能；草稿、名单外、移出名单三种被拒的响应完全相同', async () => {
    const admin = await Api.admin()
    const f = await fixture(admin, 'e2e-pa4-')
    const listed = await seedUser(admin, 'VIEWER', 'e2e-pa4-')
    const unlisted = await seedUser(admin, 'VIEWER', 'e2e-pa4-')
    const listedApi = await Api.login(listed.username, listed.password)
    const unlistedApi = await Api.login(unlisted.username, unlisted.password)
    const { report } = f
    const calls = exitCalls(report.id, report.version, f.template)
    const share = async (userIds: number[]): Promise<void> => {
      const { version } = await reportDetail(admin, report.id)
      const res = await f.ownerApi.put(`/api/reports/${report.id}/visibility`, { visibility: 'SPECIFIC_USERS', userIds, version })
      expect(res.status(), await res.text()).toBe(200)
    }
    /** Status and body of each refused exit, all but the request ID. */
    const refusals = async (api: Api) => {
      expect(await listTotal(api, report.name)).toBe(0)
      const seen: unknown[] = []
      for (const exit of READING) {
        const { requestId: _, ...body } = await expectError(await calls[exit](api), 403, 'RESOURCE_NOT_VISIBLE')
        seen.push({ exit, ...body })
      }
      return seen
    }
    try {
      const draft = await refusals(listedApi)
      expect(JSON.stringify(draft)).not.toContain('发布')

      await share([listed.id])
      expect(await listTotal(listedApi, report.name)).toBe(1)
      for (const exit of READING) expect((await calls[exit](listedApi)).status(), exit).toBe(200)
      expect(await refusals(unlistedApi)).toEqual(draft)

      await share([])
      expect(await refusals(listedApi)).toEqual(draft)
    } finally {
      await Promise.all([listedApi, unlistedApi, f.ownerApi, admin].map((a) => a.dispose()))
    }
  })

  test('#564 US-96 候选值越权：来源有授权、候选值指向没有授权的数据源时，预览、新建、修改、发布都是 403，报表不变；新接口未登录 401、缺 CSRF 403', async () => {
    const admin = await Api.admin()
    const f = await fixture(admin, 'e2e-pa2-')
    const partly = await createUngranted(admin)
    const partlyApi = await Api.login(partly.username, partly.password)
    const anonymous = await Api.anonymous()
    try {
      await grantDatasource(admin, f.orderDs.id, [partly.id])
      const secrets = [f.regionDs.name, f.datasets.regions.name]
      const own: SampleDatasets = {
        orders: await createTableDatasetApi(partlyApi, f.orderDs.id, f.orderDs.schema, 'sales_orders'),
        regions: f.datasets.regions,
      }
      const sneaky = onDatasets(reportSample('valid/t1-with-parameter').template, own)
      const harmless = buildT1Template(own.orders)
      // The same request is fine without the parameter: only the values to choose from are the problem.
      expect((await partlyApi.post('/api/reports/preview', { template: harmless })).status()).toBe(200)
      const mine = await createReportApi(partlyApi, harmless)

      const name = uniq('候选值越权-')
      await expectNotGranted(await partlyApi.post('/api/reports/preview', { template: sneaky }), secrets)
      await expectNotGranted(await partlyApi.post('/api/reports', { name, template: sneaky }), secrets)
      expect(await listTotal(admin, name)).toBe(0)
      await expectNotGranted(
        await partlyApi.put(`/api/reports/${mine.id}`, { name: mine.name, description: null, template: sneaky, version: mine.version }),
        secrets,
      )
      expect(await reportDetail(admin, mine.id)).toMatchObject({ version: mine.version, parameters: [] })

      // Publishing: saved while the grant was there, published after it was gone.
      await grantDatasource(admin, f.regionDs.id, [partly.id])
      const saved = await createReportApi(partlyApi, sneaky)
      await setAccess(admin, f.regionDs.id, 'GRANTED', [])
      await expectNotGranted(await partlyApi.post(`/api/reports/${saved.id}/publish`, { version: saved.version }), secrets)
      expect(await reportDetail(admin, saved.id)).toMatchObject({ visibility: 'UNPUBLISHED', version: saved.version })

      const calls = exitCalls(f.report.id, f.report.version, f.template)
      await anonymous.refreshCsrf()
      for (const exit of ['publish', 'unpublish', 'export', 'values'] as const) {
        const res = await calls[exit](anonymous)
        await expectError(res, 401, 'UNAUTHENTICATED')
        await expectNothingTold(res, [f.report.name])
      }
      for (const [action, data] of [
        ['publish', { version: f.report.version }], ['unpublish', { version: f.report.version }], ['export', {}],
      ] as const) {
        const res = await f.ownerApi.ctx.post(`/api/reports/${f.report.id}/${action}`, { data })
        await expectError(res, 403, 'CSRF_INVALID')
      }
      expect(await reportDetail(admin, f.report.id)).toMatchObject({ visibility: 'UNPUBLISHED', version: f.report.version })
    } finally {
      await Promise.all([partlyApi, anonymous, f.ownerApi, admin].map((a) => a.dispose()))
    }
  })

  test('#564 US-97 报错脱敏：取值不唯一、超限、数据库报错，查看、导出、候选值都只给查看者和授权被撤销的所有者通用提示，管理员和有授权的所有者看得到细节', async ({
    page,
  }) => {
    const admin = await Api.admin()
    const viewer = await seedUser(admin, 'VIEWER', 'e2e-pa3-')
    const owner = await seedUser(admin, 'EDITOR', 'e2e-pa3-')
    const [viewerApi, ownerApi] = await Promise.all([viewer, owner].map((u) => Api.login(u.username, u.password)))
    try {
      const ds = await createSyncedSampleDatasource(admin, 'pg', 'e2e-pa3-')
      const orders = await createTableDatasetApi(ownerApi, ds.id, ds.schema, 'sales_orders')
      const ref = sampleTableSqlRef('pg', 'regions')
      const failing = await createSqlDatasetApi(
        admin, ds.id, `SELECT region_name, 1 / (length(region_name) - length(region_name)) AS broken_column FROM ${ref}`,
      )
      const broken = fieldId(failing, 'broken_column')
      const publish = async (template: ReportTemplateDto): Promise<number> => {
        const report = await createReportApi(ownerApi, template)
        await publishReport(ownerApi, report.id)
        return report.id
      }
      const notUnique = await publish(buildValueNotUniqueTemplate(orders))
      const tooLarge = await publish(buildQueryRowsOverflowTemplate(orders))
      const dbError = await publish({
        templateVersion: 1,
        rowCount: 1,
        columnCount: 1,
        parameters: [{
          id: 'p-broken', name: '值', type: 'SINGLE_SELECT', valueType: 'INTEGER', optionSource: { datasetId: failing.id, fieldId: broken },
        }],
        sources: [{ id: 's1', name: '来源一', datasetId: failing.id }],
        cells: [{ id: 'c-secret', row: 1, column: 1, content: { type: 'AGGREGATE', sourceId: 's1', fieldId: broken, aggregation: 'SUM' } }],
      })

      const secrets = ['c-b2', 'c-a2', 'c-secret', 's1', '来源一', '全量订单', 'city', 'region', 'order_id', 'broken_column', 'sales_orders',
        'regions', 'division', '22012', 'SELECT', '10000', '10,000', orders.name, failing.name]
      const queries: { what: string; status: number; code: string; generic: string; call: (api: Api) => Promise<APIResponse> }[] = []
      for (const [what, id, status, code, generic] of [
        ['取值不唯一', notUnique, 422, 'REPORT_DATA_INVALID', '报表需要所有者处理'],
        ['超限', tooLarge, 422, 'REPORT_TOO_LARGE', '数据太多，请缩小参数范围'],
        ['数据库报错', dbError, 502, 'QUERY_FAILED', '报表取数失败，请联系报表所有者'],
      ] as const) {
        for (const action of ['render', 'export']) {
          queries.push({ what: `${what} ${action}`, status, code, generic, call: (api) => api.post(`/api/reports/${id}/${action}`, {}) })
        }
      }
      queries.push({
        what: '数据库报错 候选值', status: 502, code: 'QUERY_FAILED', generic: '报表取数失败，请联系报表所有者',
        call: (api) => api.get(`/api/reports/${dbError}/parameters/p-broken/values`),
      })
      const expectGeneric = async (who: string, api: Api): Promise<void> => {
        for (const { what, status, code, generic, call } of queries) {
          const res = await call(api)
          const error = await expectError(res, status, code)
          expect(error.message, `${who}：${what}`).toBe(generic)
          expect(error.details ?? null, `${who}：${what}`).toBeNull()
          const text = (await res.text()).replace(error.requestId, '')
          for (const secret of secrets) expect(text, `${who}：${what} tells "${secret}"`).not.toContain(secret)
        }
      }
      await expectGeneric('查看者', viewerApi)
      for (const [who, api] of [['管理员', admin], ['所有者', ownerApi]] as const) {
        for (const { what, status, code, generic, call } of queries) {
          const error = await expectError(await call(api), status, code)
          expect(error.message, `${who}：${what}`).not.toBe(generic)
          expect(error.details, `${who}：${what}`).toBeTruthy()
        }
      }
      await setAccess(admin, ds.id, 'GRANTED', [])
      await expectGeneric('授权被撤销的所有者', ownerApi)

      // The same on the page.
      await uiLogin(page, viewer.username, viewer.password)
      await page.goto(`/reports/${notUnique}`)
      const shown = page.locator('[data-test="render-error"]')
      await expect(shown).toContainText('报表需要所有者处理')
      await page.locator('[data-test="export"]').click()
      await expect(page.locator('[data-test="export-error"]')).toContainText('报表需要所有者处理')
      const body = await page.locator('[data-test="report-view"]').innerText()
      for (const secret of ['B2', 'city', orders.name]) expect(body).not.toContain(secret)
    } finally {
      await Promise.all([viewerApi, ownerApi, admin].map((a) => a.dispose()))
    }
  })

  test('#564 US-72 引用遮名：删除单表、SQL 数据集时，别人未发布的报表照常计数但名称写成“（无权查看的报表）”、不能点；发布后显示名称；管理员始终看得到', async ({
    page,
  }) => {
    const admin = await Api.admin()
    const datasetOwner = await seedUser(admin, 'EDITOR', 'e2e-pa4-')
    const reportOwner = await seedUser(admin, 'EDITOR', 'e2e-pa4-')
    // Only an ADMIN creates SQL datasets; this one is an EDITOR later on.
    const formerAdmin = await seedUser(admin, 'ADMIN', 'e2e-pa4-')
    const formerAdminApi = await Api.login(formerAdmin.username, formerAdmin.password)
    const [ownerApi, reportApi] = await Promise.all([datasetOwner, reportOwner].map((u) => Api.login(u.username, u.password)))
    let sqlOwnerApi: Api | undefined
    try {
      const ds = await createSyncedSampleDatasource(admin, 'pg', 'e2e-pa4-')
      const target = await createSampleDatasets(ownerApi, ds)
      const sqlDataset = await createSqlDatasetApi(
        formerAdminApi, ds.id, `SELECT region_code, region_name, manager FROM ${sampleTableSqlRef('pg', 'regions')}`,
      )
      const demoted = await admin.put(`/api/users/${formerAdmin.id}`, {
        displayName: formerAdmin.displayName, role: 'EDITOR', version: formerAdmin.version,
      })
      expect(demoted.status(), await demoted.text()).toBe(200)
      await grantDatasource(admin, ds.id, [formerAdmin.id])
      sqlOwnerApi = await Api.login(formerAdmin.username, formerAdmin.password)

      // Both datasets are only used for the values of a parameter in these reports.
      const orders = await createTableDatasetApi(reportApi, ds.id, ds.schema, 'sales_orders')
      const template = (regions: SampleDatasets['regions']) =>
        onDatasets(reportSample('valid/t1-with-parameter').template, { orders, regions })
      const hiddenName = uniq('裁员计划-')
      const hidden = await createReportApi(reportApi, template(target.regions), hiddenName, '绝密说明')
      const visible = await createReportApi(reportApi, template(target.regions), uniq('公开报表-'))
      await publishReport(reportApi, visible.id)
      const hiddenSql = await createReportApi(reportApi, template(sqlDataset), uniq('裁员计划-'))
      const reportRef = (report: { id: number; name: string }, accessible: boolean) => ({
        type: 'REPORT', id: report.id, name: accessible ? report.name : MASKED,
        ownerId: reportOwner.id, ownerName: reportOwner.displayName, accessible,
      })
      const inUse = async (api: Api, datasetId: number) => {
        const res = await api.delete(`/api/datasets/${datasetId}`)
        const error = await expectError(res, 409, 'RESOURCE_IN_USE')
        return { details: error.details, text: await res.text() }
      }
      const byId = (refs: { id: number }[]) => [...refs].sort((a, b) => a.id - b.id)

      const refused = await inUse(ownerApi, target.regions.id)
      const { references, total } = refused.details as { references: { id: number }[]; total: number }
      expect(total).toBe(2)
      // Exactly these properties: nothing else about the hidden report.
      expect(byId(references)).toEqual([reportRef(hidden, false), reportRef(visible, true)])
      for (const secret of [hiddenName, '裁员', '绝密']) expect(refused.text).not.toContain(secret)
      const refusedSql = await inUse(sqlOwnerApi, sqlDataset.id)
      expect(refusedSql.details).toMatchObject({ total: 1, references: [reportRef(hiddenSql, false)] })
      expect(refusedSql.text).not.toContain('裁员')

      // Removing a field of a SQL dataset (422) is for ADMINs only, and they see every report.
      const removed = await admin.put(`/api/datasets/${sqlDataset.id}/sql`, {
        sql: `SELECT region_code, manager FROM ${sampleTableSqlRef('pg', 'regions')}`, version: sqlDataset.version,
      })
      expect((await expectError(removed, 422, 'DATASET_FIELD_IN_USE')).details).toMatchObject({
        references: [reportRef(hiddenSql, true)],
      })
      expect((await inUse(admin, target.regions.id)).details).toMatchObject({ total: 2 })

      // In the dialog the hidden one is plain text.
      await uiLogin(page, datasetOwner.username, datasetOwner.password)
      await page.goto('/datasets')
      await page.locator(SEARCH).fill(target.regions.name)
      await page.locator(`[data-test="actions-${target.regions.id}"] [data-test="delete"]`).click()
      await page.getByRole('dialog').getByRole('button', { name: '删除' }).click()
      const dialog = page.locator('[data-test="references-dialog"]')
      await expect(dialog.locator('[data-test="references-total"]')).toContainText('共 2 项引用')
      await expect(dialog.locator('[data-test="reference-masked"]')).toHaveText([MASKED])
      await expect(dialog.locator('[data-test="reference-link"]')).toHaveText([visible.name])
      const masked = dialog.locator('[data-test="reference-item"]').filter({ hasText: MASKED })
      await expect(masked.locator('[data-test="reference-owner"]')).toHaveText(reportOwner.displayName)
      await expect(masked.getByRole('button')).toHaveCount(0)
      await expect(masked.getByRole('link')).toHaveCount(0)

      await publishReport(reportApi, hidden.id)
      expect(byId(((await inUse(ownerApi, target.regions.id)).details as { references: { id: number }[] }).references))
        .toEqual([reportRef(hidden, true), reportRef(visible, true)])
    } finally {
      await Promise.all([formerAdminApi, ownerApi, reportApi, admin, sqlOwnerApi].map((a) => a?.dispose()))
    }
  })

  test('#564 US-95 管理员按数据源查报表：含未发布的和只在候选值里用到的，数据源详情页列出状态；其他角色带 datasourceId 是 403', async ({
    page,
  }) => {
    const admin = await Api.admin()
    const viewer: User = await seedUser(admin, 'VIEWER', 'e2e-pa5-')
    const viewerApi = await Api.login(viewer.username, viewer.password)
    const f = await fixture(admin, 'e2e-pa5-')
    try {
      const plain = await createReportApi(f.ownerApi, buildT1Template(f.datasets.orders), uniq('e2e-pa5-plain-'))
      await publishReport(f.ownerApi, plain.id)
      const idsOf = async (datasourceId: number): Promise<number[]> => {
        const res = await admin.get(`/api/reports?datasourceId=${datasourceId}&size=100`)
        expect(res.status(), await res.text()).toBe(200)
        const { items, total } = (await res.json()) as ReportPageDto
        expect(items).toHaveLength(total)
        return items.map((r) => r.id).sort((a, b) => a - b)
      }
      expect(await idsOf(f.orderDs.id)).toEqual([f.report.id, plain.id])
      expect(await idsOf(f.regionDs.id), 'only used for the values of a parameter').toEqual([f.report.id])
      for (const api of [viewerApi, f.ownerApi]) {
        await expectError(await api.get(`/api/reports?datasourceId=${f.orderDs.id}`), 403, 'FORBIDDEN')
      }

      const login = await seedUser(admin, 'ADMIN', 'e2e-pa5-')
      await uiLogin(page, login.username, login.password)
      await page.goto(`/datasources/${f.orderDs.id}`)
      await page.getByRole('tab', { name: '使用授权' }).click()
      const section = page.locator('[data-test="published-reports"]')
      await expect(section.locator(`[data-test="published-report-${f.report.id}"]`)).toHaveText(f.report.name)
      await expect(section.locator(`[data-test="report-visibility-${f.report.id}"]`)).toHaveText('未发布')
      await expect(section.locator(`[data-test="report-visibility-${plain.id}"]`)).toHaveText('已发布')
      await section.locator(`[data-test="published-report-${plain.id}"]`).click()
      await expect(page).toHaveURL(new RegExp(`/reports/${plain.id}$`))
    } finally {
      await Promise.all([viewerApi, f.ownerApi, admin].map((a) => a.dispose()))
    }
  })
})
