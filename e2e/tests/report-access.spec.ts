// 报表 Sprint 1 权限与越权验收（#538，CR-008 §7.2，PRD US-95 / US-96 / US-97）：
// 覆盖报表全部 8 个接口（list / create / get / update / delete / template / preview / render）：
// 1. 未登录 401 UNAUTHENTICATED；
// 2. 缺 CSRF Token 403 CSRF_INVALID；
// 3. VIEWER 越权（角色 403 FORBIDDEN / 看不到的草稿 403 RESOURCE_NOT_VISIBLE）；
// 4. 非所有者 EDITOR 越权（看不到的草稿 403 RESOURCE_NOT_VISIBLE，有/无授权均一致）；
// 5. 无数据源授权的 EDITOR（陌生编辑者 & 撤销授权的所有者）403 DATASOURCE_NOT_GRANTED 与恢复；
// 6. 页面入口（VIEWER / 非所有者 / 无授权 EDITOR 访问新建、编辑、查看页的 403 页与原位说明）；
// 7. 所有无权限/未授权响应均不泄露模板、筛选密文、表名或 SQL 细节。
import { expect, test, type APIResponse } from '@playwright/test'
import { createUngranted, expectNotGranted, NOT_GRANTED } from '../support/access'
import { Api, expectError, seedUser } from '../support/api'
import { createSyncedSampleDatasource, createTableDatasetApi, type DatasetDto } from '../support/chart'
import { uniq } from '../support/env'
import { setAccess } from '../support/grants'
import {
  buildT1Template,
  createReportApi,
  type ReportDto,
  type ReportPageDto,
  type ReportTemplateDetailDto,
  type ReportTemplateDto,
} from '../support/report'
import { uiLogin } from '../support/ui'

interface ReportFixture {
  ds: { id: number; name: string; schema: string }
  dataset: DatasetDto
  owner: Awaited<ReturnType<typeof seedUser>>
  ownerApi: Api
  secretFilter: string
  secretText: string
  template: ReportTemplateDto
  report: ReportDto
  dispose: () => Promise<void>
}

async function setupReportFixture(admin: Api, prefix = 'e2e-rpt-acl-'): Promise<ReportFixture> {
  const ds = await createSyncedSampleDatasource(admin, 'pg', prefix)
  const owner = await seedUser(admin, 'EDITOR', prefix)
  const ownerApi = await Api.login(owner.username, owner.password)
  const dataset = await createTableDatasetApi(ownerApi, ds.id, ds.schema, 'sales_orders', uniq(`${prefix}dset-`))
  const secretFilter = uniq('secret-region-')
  const secretText = uniq('secret-cell-title-')
  const template = buildT1Template(dataset, { region: secretFilter })
  template.cells[0] = { id: 'c-a1', row: 1, column: 1, content: { type: 'TEXT', text: secretText } }
  const report = await createReportApi(ownerApi, template, uniq(`${prefix}rpt-`), '敏感说明-验收')
  return {
    ds,
    dataset,
    owner,
    ownerApi,
    secretFilter,
    secretText,
    template,
    report,
    dispose: async () => {
      try {
        await setAccess(admin, ds.id, 'GRANTED', [])
      } finally {
        await ownerApi.dispose()
      }
    },
  }
}

async function adminReportSnapshot(admin: Api, reportId: number): Promise<{
  detail: ReportDto
  templateDetail: ReportTemplateDetailDto
}> {
  const dRes = await admin.get(`/api/reports/${reportId}`)
  expect(dRes.status(), await dRes.text()).toBe(200)
  const tRes = await admin.get(`/api/reports/${reportId}/template`)
  expect(tRes.status(), await tRes.text()).toBe(200)
  return {
    detail: (await dRes.json()) as ReportDto,
    templateDetail: (await tRes.json()) as ReportTemplateDetailDto,
  }
}

async function expectNoReportCreated(admin: Api, names: string[]): Promise<void> {
  for (const name of names) {
    const res = await admin.get(`/api/reports?q=${encodeURIComponent(name)}`)
    expect(res.status(), await res.text()).toBe(200)
    expect(await res.json(), `rejected create "${name}" must not persist`).toMatchObject({ total: 0, items: [] })
  }
}

async function expectNoSecretLeak(res: APIResponse, secrets: string[]): Promise<void> {
  const text = await res.text()
  for (const leak of ['sales_orders', 'SELECT', 'templateVersion', 'c-a1', ...secrets]) {
    expect(text, `response must not leak "${leak}"`).not.toContain(leak)
  }
}

test.describe('报表 Sprint 1：接口与页面越权及权限矩阵 (#538)', () => {
  test('#538 报表全部 8 个接口未登录均返回 401 UNAUTHENTICATED，数据不变', async () => {
    const admin = await Api.admin()
    const f = await setupReportFixture(admin, 'e2e-ra-')
    const anon = await Api.anonymous()
    try {
      const before = await adminReportSnapshot(admin, f.report.id)
      // Fetch a valid CSRF token so non-GET endpoints fail on authentication (401), not CSRF (403).
      await anon.refreshCsrf()

      const anonNewName = uniq('anon-new-')
      const calls: ['GET' | 'POST' | 'PUT' | 'DELETE', string, unknown?][] = [
        ['GET', '/api/reports'],
        ['POST', '/api/reports', { name: anonNewName, template: f.template }],
        ['GET', `/api/reports/${f.report.id}`],
        ['PUT', `/api/reports/${f.report.id}`, { name: 'anon-edit', description: null, template: f.template, version: f.report.version }],
        ['DELETE', `/api/reports/${f.report.id}`],
        ['GET', `/api/reports/${f.report.id}/template`],
        ['POST', '/api/reports/preview', { template: f.template }],
        ['POST', `/api/reports/${f.report.id}/render`, {}],
      ]
      for (const [method, path, body] of calls) {
        await test.step(`匿名 ${method} ${path} → 401`, async () => {
          const res = await anon.call(method, path, body)
          await expectError(res, 401, 'UNAUTHENTICATED')
          await expectNoSecretLeak(res, [f.ds.name, f.dataset.name, f.secretFilter, f.secretText])
        })
      }

      expect(await adminReportSnapshot(admin, f.report.id)).toEqual(before)
      await expectNoReportCreated(admin, [anonNewName])
    } finally {
      await anon.dispose()
      await f.dispose()
      await admin.dispose()
    }
  })

  test('#538 报表 5 个 POST/PUT/DELETE 接口缺 CSRF Token 返回 403 CSRF_INVALID，数据不变', async () => {
    const admin = await Api.admin()
    const f = await setupReportFixture(admin, 'e2e-rc-')
    try {
      const before = await adminReportSnapshot(admin, f.report.id)
      const noCsrfNewName = uniq('nocsrf-new-')
      const calls: ['POST' | 'PUT' | 'DELETE', string, unknown?][] = [
        ['POST', '/api/reports', { name: noCsrfNewName, template: f.template }],
        ['PUT', `/api/reports/${f.report.id}`, { name: 'nocsrf-edit', description: null, template: f.template, version: f.report.version }],
        ['DELETE', `/api/reports/${f.report.id}`],
        ['POST', '/api/reports/preview', { template: f.template }],
        ['POST', `/api/reports/${f.report.id}/render`, {}],
      ]
      for (const [method, path, body] of calls) {
        await test.step(`缺 CSRF ${method} ${path} → 403 CSRF_INVALID`, async () => {
          // Call underlying Playwright context directly without X-XSRF-TOKEN header.
          const res = await f.ownerApi.ctx.fetch(path, {
            method,
            data: body === undefined ? undefined : body,
          })
          await expectError(res, 403, 'CSRF_INVALID')
        })
      }

      expect(await adminReportSnapshot(admin, f.report.id)).toEqual(before)
      await expectNoReportCreated(admin, [noCsrfNewName])
    } finally {
      await f.dispose()
      await admin.dispose()
    }
  })

  test('#538 VIEWER 对报表全部 8 个接口越权：列表不可见，新建/预览/更新/删除/读模板 403 FORBIDDEN，详情/查看 403 RESOURCE_NOT_VISIBLE，不泄露模板与 SQL，数据不变', async () => {
    const admin = await Api.admin()
    const f = await setupReportFixture(admin, 'e2e-rv-')
    const viewer = await seedUser(admin, 'VIEWER', 'e2e-rv-')
    const viewerApi = await Api.login(viewer.username, viewer.password)
    try {
      const before = await adminReportSnapshot(admin, f.report.id)

      // 1. GET /api/reports -> 200, unpublished report hidden and excluded from total.
      const listRes = await viewerApi.get(`/api/reports?q=${encodeURIComponent(f.report.name)}`)
      expect(listRes.status(), await listRes.text()).toBe(200)
      const page = (await listRes.json()) as ReportPageDto
      expect(page.total).toBe(0)
      expect(page.items).toEqual([])

      // 2. Role-blocked endpoints -> 403 FORBIDDEN.
      const viewerNewName = uniq('viewer-new-')
      const forbiddenCalls: ['GET' | 'POST' | 'PUT' | 'DELETE', string, unknown?][] = [
        ['POST', '/api/reports', { name: viewerNewName, template: f.template }],
        ['POST', '/api/reports/preview', { template: f.template }],
        ['PUT', `/api/reports/${f.report.id}`, { name: 'viewer-edit', description: null, template: f.template, version: f.report.version }],
        ['DELETE', `/api/reports/${f.report.id}`],
        ['GET', `/api/reports/${f.report.id}/template`],
      ]
      for (const [method, path, body] of forbiddenCalls) {
        await test.step(`VIEWER ${method} ${path} → 403 FORBIDDEN`, async () => {
          const res = await viewerApi.call(method, path, body)
          await expectError(res, 403, 'FORBIDDEN')
          await expectNoSecretLeak(res, [f.ds.name, f.dataset.name, f.secretFilter, f.secretText])
        })
      }

      // 3. Unpublished view/render endpoints -> 403 RESOURCE_NOT_VISIBLE.
      for (const [method, path, body] of [
        ['GET', `/api/reports/${f.report.id}`],
        ['POST', `/api/reports/${f.report.id}/render`, {}],
      ] as const) {
        await test.step(`VIEWER ${method} ${path} → 403 RESOURCE_NOT_VISIBLE`, async () => {
          const res = await viewerApi.call(method, path, body)
          await expectError(res, 403, 'RESOURCE_NOT_VISIBLE')
          await expectNoSecretLeak(res, [f.ds.name, f.dataset.name, f.secretFilter, f.secretText, f.report.name])
        })
      }

      expect(await adminReportSnapshot(admin, f.report.id)).toEqual(before)
      await expectNoReportCreated(admin, [viewerNewName])
    } finally {
      await viewerApi.dispose()
      await f.dispose()
      await admin.dispose()
    }
  })

  test('#538 非所有者 EDITOR（有授权与无授权）对他人未发布报表越权：列表不可见，详情/模板/更新/删除/查看均 403 RESOURCE_NOT_VISIBLE，不泄露模板与 SQL，数据不变', async () => {
    const admin = await Api.admin()
    const f = await setupReportFixture(admin, 'e2e-ro-')
    const grantedOther = await seedUser(admin, 'EDITOR', 'e2e-ro1-')
    const ungrantedOther = await createUngranted(admin)
    const grantedApi = await Api.login(grantedOther.username, grantedOther.password)
    const ungrantedApi = await Api.login(ungrantedOther.username, ungrantedOther.password)
    try {
      const before = await adminReportSnapshot(admin, f.report.id)

      for (const [label, api] of [
        ['有授权的非所有者 EDITOR', grantedApi],
        ['无授权的非所有者 EDITOR', ungrantedApi],
      ] as const) {
        const listRes = await api.get(`/api/reports?q=${encodeURIComponent(f.report.name)}`)
        expect(listRes.status(), await listRes.text()).toBe(200)
        const page = (await listRes.json()) as ReportPageDto
        expect(page.total, `${label} 列表 total`).toBe(0)
        expect(page.items, `${label} 列表 items`).toEqual([])

        const calls: ['GET' | 'POST' | 'PUT' | 'DELETE', string, unknown?][] = [
          ['GET', `/api/reports/${f.report.id}`],
          ['GET', `/api/reports/${f.report.id}/template`],
          ['PUT', `/api/reports/${f.report.id}`, { name: 'other-edit', description: null, template: f.template, version: f.report.version }],
          ['DELETE', `/api/reports/${f.report.id}`],
          ['POST', `/api/reports/${f.report.id}/render`, {}],
        ]
        for (const [method, path, body] of calls) {
          await test.step(`${label} ${method} ${path} → 403 RESOURCE_NOT_VISIBLE`, async () => {
            const res = await api.call(method, path, body)
            await expectError(res, 403, 'RESOURCE_NOT_VISIBLE')
            await expectNoSecretLeak(res, [f.ds.name, f.dataset.name, f.secretFilter, f.secretText, f.report.name])
          })
        }
      }

      expect(await adminReportSnapshot(admin, f.report.id)).toEqual(before)
    } finally {
      await grantedApi.dispose()
      await ungrantedApi.dispose()
      await f.dispose()
      await admin.dispose()
    }
  })

  test('#538 无数据源授权的 EDITOR（陌生编辑者 & 被撤销授权的所有者）：需授权接口全 403 DATASOURCE_NOT_GRANTED 且不泄露详情，重新授权全成功；撤销后所有者仍能看详情和删除；换数据集新旧源均需授权', async () => {
    const admin = await Api.admin()
    const f = await setupReportFixture(admin, 'e2e-rg-')
    const stranger = await createUngranted(admin)
    const strangerApi = await Api.login(stranger.username, stranger.password)
    try {
      const secrets = [f.ds.name, f.dataset.name, f.secretFilter, f.secretText]

      // 1. Stranger EDITOR (no grant): create & preview refused with 403 DATASOURCE_NOT_GRANTED,
      //    even when referencing a non-existent fieldId (cannot probe fields without grant).
      const badFieldTemplate: ReportTemplateDto = {
        ...f.template,
        cells: [
          {
            id: 'c-bad',
            row: 1,
            column: 1,
            expand: 'DOWN',
            content: { type: 'GROUP', sourceId: 's1', fieldId: 999999999, direction: 'ASC' },
          },
        ],
      }
      const strangerNewName = uniq('stranger-new-')
      const strangerProbeName = uniq('stranger-probe-')
      for (const [label, method, path, body] of [
        ['陌生编辑者新建', 'POST', '/api/reports', { name: strangerNewName, template: f.template }],
        ['陌生编辑者预览', 'POST', '/api/reports/preview', { template: f.template }],
        ['陌生编辑者探测不存在字段(新建)', 'POST', '/api/reports', { name: strangerProbeName, template: badFieldTemplate }],
        ['陌生编辑者探测不存在字段(预览)', 'POST', '/api/reports/preview', { template: badFieldTemplate }],
      ] as const) {
        await test.step(label, async () => {
          await expectNotGranted(await strangerApi.call(method, path, body), secrets)
        })
      }
      await expectNoReportCreated(admin, [strangerNewName, strangerProbeName])

      // 2. Revoke owner's grant: owner keeps list + detail (without template/filters),
      //    while template / create / preview / update / render all return 403 DATASOURCE_NOT_GRANTED.
      const before = await adminReportSnapshot(admin, f.report.id)
      await setAccess(admin, f.ds.id, 'GRANTED', [])

      const ownList = await f.ownerApi.get(`/api/reports?q=${encodeURIComponent(f.report.name)}`)
      expect(ownList.status(), await ownList.text()).toBe(200)
      expect(((await ownList.json()) as ReportPageDto).total).toBe(1)

      const ownDetailRes = await f.ownerApi.get(`/api/reports/${f.report.id}`)
      expect(ownDetailRes.status()).toBe(200)
      const ownDetailText = await ownDetailRes.text()
      expect(JSON.parse(ownDetailText)).toMatchObject({ id: f.report.id, name: f.report.name, visibility: 'UNPUBLISHED' })
      // Detail endpoint must not expose template / sources / cells / filter values.
      for (const hidden of ['template', 'sources', 'cells', f.secretFilter, f.secretText]) {
        expect(ownDetailText, `GET /api/reports/{id} must not expose "${hidden}"`).not.toContain(hidden)
      }

      const revokedNewName = uniq('revoked-new-')
      const grantRequiredCalls: ['GET' | 'POST' | 'PUT', string, unknown, number][] = [
        ['GET', `/api/reports/${f.report.id}/template`, undefined, 200],
        ['POST', '/api/reports', { name: revokedNewName, template: f.template }, 201],
        ['POST', '/api/reports/preview', { template: f.template }, 200],
        ['PUT', `/api/reports/${f.report.id}`, { name: uniq('revoked-rename-'), description: null, template: f.template, version: f.report.version }, 200],
        ['POST', `/api/reports/${f.report.id}/render`, {}, 200],
      ]
      for (const [method, path, body] of grantRequiredCalls) {
        await test.step(`撤销授权后所有者 ${method} ${path} → 403 DATASOURCE_NOT_GRANTED`, async () => {
          await expectNotGranted(await f.ownerApi.call(method, path, body), secrets)
        })
      }
      expect(await adminReportSnapshot(admin, f.report.id)).toEqual(before)
      await expectNoReportCreated(admin, [revokedNewName])

      // 3. Re-grant owner: all 5 calls succeed (proving grant was the only reason for refusal).
      await setAccess(admin, f.ds.id, 'GRANTED', [f.owner.id])
      for (const [method, path, body, expectedStatus] of grantRequiredCalls) {
        await test.step(`恢复授权后所有者 ${method} ${path} → ${expectedStatus}`, async () => {
          const res = await f.ownerApi.call(method, path, body)
          expect(res.status(), await res.text()).toBe(expectedStatus)
        })
      }

      // 4. Changing dataset on PUT requires grants on BOTH old and new datasources.
      const otherDs = await createSyncedSampleDatasource(admin, 'mysql', 'e2e-rpt-otherds-')
      const otherDataset = await createTableDatasetApi(f.ownerApi, otherDs.id, otherDs.schema, 'sales_orders')
      const otherTemplate = buildT1Template(otherDataset)
      const latest = (await (await f.ownerApi.get(`/api/reports/${f.report.id}`)).json()) as ReportDto

      await setAccess(admin, otherDs.id, 'GRANTED', [])
      await expectNotGranted(
        await f.ownerApi.put(`/api/reports/${f.report.id}`, {
          name: latest.name,
          description: latest.description,
          template: otherTemplate,
          version: latest.version,
        }),
        [otherDs.name, otherDataset.name],
      )

      await setAccess(admin, otherDs.id, 'GRANTED', [f.owner.id])
      await setAccess(admin, f.ds.id, 'GRANTED', [])
      await expectNotGranted(
        await f.ownerApi.put(`/api/reports/${f.report.id}`, {
          name: latest.name,
          description: latest.description,
          template: otherTemplate,
          version: latest.version,
        }),
        [f.ds.name, f.dataset.name],
      )

      await setAccess(admin, f.ds.id, 'GRANTED', [f.owner.id])
      const movedRes = await f.ownerApi.put(`/api/reports/${f.report.id}`, {
        name: latest.name,
        description: latest.description,
        template: otherTemplate,
        version: latest.version,
      })
      expect(movedRes.status(), await movedRes.text()).toBe(200)

      // 5. Revoke all grants again: owner can still DELETE their own report (204).
      await setAccess(admin, f.ds.id, 'GRANTED', [])
      await setAccess(admin, otherDs.id, 'GRANTED', [])
      const delRes = await f.ownerApi.delete(`/api/reports/${f.report.id}`)
      expect(delRes.status(), await delRes.text()).toBe(204)
      await expectError(await admin.get(`/api/reports/${f.report.id}`), 404, 'NOT_FOUND')
    } finally {
      await strangerApi.dispose()
      await f.dispose()
      await admin.dispose()
    }
  })

  test('#538 页面入口越权与原位说明：VIEWER 访问 /reports/new 和 /reports/:id/edit 见 403 页；名单外的 EDITOR 访问编辑页原位提示无权查看、能返回列表（#664）；无授权 EDITOR 在编辑/查看/新建页见原位说明且不泄露模板', async ({
    browser,
  }) => {
    const admin = await Api.admin()
    const f = await setupReportFixture(admin, 'e2e-ru-')
    const viewer = await seedUser(admin, 'VIEWER', 'e2e-ru1-')
    const otherEditor = await seedUser(admin, 'EDITOR', 'e2e-ru2-')
    const ungranted = await createUngranted(admin)

    try {
      // 1. VIEWER opening /reports/new and /reports/:id/edit -> 403 ForbiddenView under original URL.
      {
        const ctx = await browser.newContext()
        const p = await ctx.newPage()
        try {
          await uiLogin(p, viewer.username, viewer.password)
          for (const path of ['/reports/new', `/reports/${f.report.id}/edit`]) {
            await p.goto(path)
            await expect(p, path).toHaveURL(new RegExp(`${path.replace(/[/]/g, '\\/')}$`))
            await expect(p.getByText('没有权限访问此页面'), path).toBeVisible()
            await expect(p.locator('.el-result__title'), path).toHaveText('403')
            await expect(p.locator('[data-test="report-design-grid"]'), path).toHaveCount(0)
          }
        } finally {
          await ctx.close()
        }
      }

      // 2. EDITOR who may not see the report opening /reports/:id/edit -> said in place, no grid / template / state leak.
      {
        const ctx = await browser.newContext()
        const p = await ctx.newPage()
        try {
          await uiLogin(p, otherEditor.username, otherEditor.password)
          await p.goto(`/reports/${f.report.id}/edit`)
          await expect(p.locator('[data-test="not-visible"]')).toContainText('无权查看此报表')
          await expect(p.locator('.el-result__title')).toHaveCount(0)
          await expect(p.locator('[data-test="report-design-grid"]')).toHaveCount(0)
          await expect(p.locator('.el-message')).toHaveCount(0)
          const bodyText = await p.locator('[data-test="report-editor"]').innerText()
          for (const hidden of [f.secretText, f.secretFilter, f.report.name, '发布', '返回首页']) {
            expect(bodyText, hidden).not.toContain(hidden)
          }
          await p.locator('[data-test="not-visible-back"]').click()
          await expect(p).toHaveURL(/\/reports$/)
        } finally {
          await ctx.close()
        }
      }

      // 3. Owner whose datasource grant is revoked: in-place NotGrantedNotice on both edit & view pages.
      await setAccess(admin, f.ds.id, 'GRANTED', [])
      {
        const ctx = await browser.newContext()
        const p = await ctx.newPage()
        try {
          await uiLogin(p, f.owner.username, f.owner.password)

          // Edit page -> open-not-granted notice, no grid or leaked template text.
          await p.goto(`/reports/${f.report.id}/edit`)
          const openNotice = p.locator('[data-test="open-not-granted"]')
          await expect(openNotice).toBeVisible()
          await expect(openNotice).toContainText(NOT_GRANTED)
          await expect(p.locator('[data-test="report-design-grid"]')).toHaveCount(0)
          const editBody = await p.locator('body').innerText()
          expect(editBody).not.toContain(f.secretText)
          expect(editBody).not.toContain(f.secretFilter)

          // View page -> metadata & delete button stay available; render area shows in-place NotGrantedNotice.
          await p.locator('[data-test="not-granted-open-view"]').click()
          await expect(p).toHaveURL(new RegExp(`/reports/${f.report.id}$`))
          await expect(p.locator('[data-test="title"]')).toHaveText(f.report.name)
          await expect(p.locator('[data-test="delete"]')).toBeVisible()
          const renderError = p.locator('[data-test="render-error"]')
          await expect(renderError).toBeVisible()
          await expect(renderError).toHaveAttribute('data-error-kind', 'not-granted')
          await expect(renderError).toContainText(NOT_GRANTED)
          await expect(renderError).toContainText('你仍可查看报表信息或删除自己的报表')
          await expect(p.getByTestId('report-table')).toHaveCount(0)
        } finally {
          await ctx.close()
        }
      }

      // 4. Ungranted stranger EDITOR on /reports/new: source dataset picker shows granted-only notice
      //    and does not list the ungranted dataset.
      {
        const ctx = await browser.newContext()
        const p = await ctx.newPage()
        try {
          await uiLogin(p, ungranted.username, ungranted.password)
          await p.goto('/reports/new')
          await p.locator('[data-test="add-source-btn"]').click()
          const dsSelect = p.locator('[data-test="new-source-dataset-select"]')
          await dsSelect.click()
          await expect(p.locator('[data-test="source-granted-only-notice"]')).toContainText(
            '这里只列出你有使用授权的数据源的内容，需要时请联系管理员。',
          )
          await expect(p.locator(`[data-test="dataset-option-${f.dataset.id}"]`)).toHaveCount(0)
        } finally {
          await ctx.close()
        }
      }
    } finally {
      await f.dispose()
      await admin.dispose()
    }
  })
})
