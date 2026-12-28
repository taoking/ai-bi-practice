// 报表 Sprint 1 验收：T1 分组明细带小计（#538，CR-008 §3.5 / R-09，PRD US-96 / US-97）。
// 编辑者在 UI 设计页（/reports/new）从零配置来源、固定筛选条件、分组/明细/取值/汇总/文字格与父格，
// 预览、保存、查看、刷新，覆盖 PostgreSQL / MySQL / MariaDB 三种示例库，核对每组明细、小计、总计
// 与 CR-008 §3.5（contract sample）及三库彼此逐行一致；核对未发布报表的可见性。
import { expect, test } from '@playwright/test'
import { Api, seedUser } from '../support/api'
import { createSyncedSampleDatasource, createTableDatasetApi } from '../support/chart'
import { ADMIN, type SampleDb, uniq } from '../support/env'
import {
  assertT1ReportTable,
  buildT1InDesigner,
  buildT1Template,
  createReportApi,
  readReportTable,
  type ReportDto,
  type ReportResultDto,
  type T1DetailRow,
} from '../support/report'
import { SEARCH, uiLogin } from '../support/ui'

const DBS: readonly { db: SampleDb; label: string }[] = [
  { db: 'pg', label: 'PostgreSQL' },
  { db: 'mysql', label: 'MySQL' },
  { db: 'mariadb', label: 'MariaDB' },
]

test.describe('报表 Sprint 1：T1 分组明细带小计与三库一致性 (#538)', () => {
  test('#538 UI 设计页做出 T1 并预览、保存、查看、刷新：PostgreSQL / MySQL / MariaDB 三库数字、「小计」文字与明细行完全一致', async ({
    page,
  }) => {
    test.setTimeout(180_000)
    const admin = await Api.admin()
    const editor = await seedUser(admin, 'EDITOR', 'e2e-rpt-t1-')
    const editorApi = await Api.login(editor.username, editor.password)

    try {
      await uiLogin(page, editor.username, editor.password)
      const detailsByDb = new Map<SampleDb, Map<string, T1DetailRow[]>>()

      for (const { db, label } of DBS) {
        await test.step(`${label}：UI 搭建 T1 → 预览 → 保存 → 列表进入查看页 → 刷新`, async () => {
          const ds = await createSyncedSampleDatasource(admin, db, `e2e-rpt-${db}-`)
          const dataset = await createTableDatasetApi(
            editorApi,
            ds.id,
            ds.schema,
            'sales_orders',
            uniq(`e2e-rpt-t1-${db}-`),
          )

          await page.goto('/reports/new')
          await expect(page.locator('[data-test="report-editor"]')).toBeVisible()
          await buildT1InDesigner(page, dataset)

          // 1. Preview inside designer.
          const previewRes = page.waitForResponse(
            (res) =>
              res.request().method() === 'POST' &&
              res.url().endsWith('/api/reports/preview') &&
              res.status() === 200,
          )
          await page.locator('[data-test="preview"]').click()
          const previewBody = (await (await previewRes).json()) as ReportResultDto
          expect(previewBody.generatedAt).toBeTruthy()
          const previewPanel = page.locator('[data-test="report-preview-panel"]')
          await expect(previewPanel).toBeVisible()
          await expect(previewPanel.locator('[data-test="preview-generated-at"]')).toContainText('取数时间：')
          const previewDetails = assertT1ReportTable(await readReportTable(previewPanel), `${label} 设计页预览`)

          // 2. Save report.
          const reportName = uniq(`华东6月订单明细-${db}-`)
          const reportDesc = `${label} T1 验收报表`
          await page
            .locator('[data-test="report-name-input"] input, input[data-test="report-name-input"]')
            .fill(reportName)
          await page
            .locator('[data-test="report-description-input"] input, input[data-test="report-description-input"]')
            .fill(reportDesc)
          const createRes = page.waitForResponse(
            (res) =>
              res.request().method() === 'POST' &&
              new URL(res.url()).pathname === '/api/reports' &&
              res.status() === 201,
          )
          await page.locator('[data-test="save"]').click()
          const saved = (await (await createRes).json()) as ReportDto
          expect(saved.name).toBe(reportName)
          expect(saved.visibility).toBe('UNPUBLISHED')
          await expect(page).toHaveURL(new RegExp(`/reports/${saved.id}/edit$`))

          // 3. Locate in /reports list (check "未发布" badge) and open view page /reports/:id.
          await page.goto('/reports')
          await page.locator(SEARCH).fill(reportName)
          const row = page.locator('[data-test="list-table"] .el-table__body tr')
          await expect(row).toHaveCount(1)
          await expect(row.locator('[data-test="name"]')).toHaveText(reportName)
          await expect(row.locator('[data-test="visibility"]')).toHaveText('未发布')

          const renderRes = page.waitForResponse(
            (res) =>
              res.request().method() === 'POST' &&
              res.url().endsWith(`/api/reports/${saved.id}/render`) &&
              res.status() === 200,
          )
          await row.locator('[data-test="open-view"]').click()
          await expect(page).toHaveURL(new RegExp(`/reports/${saved.id}$`))
          const firstRender = (await (await renderRes).json()) as ReportResultDto
          expect(firstRender.generatedAt).toBeTruthy()
          await expect(page.locator('[data-test="report-view"]')).toHaveAttribute('data-render-state', 'ready')
          await expect(page.locator('[data-test="title"]')).toHaveText(reportName)
          await expect(page.locator('[data-test="visibility"]')).toHaveText('未发布')
          await expect(page.locator('[data-test="description"]')).toHaveText(reportDesc)
          await expect(page.locator('[data-test="generated-at"]')).not.toHaveText('')

          const viewDetails = assertT1ReportTable(
            await readReportTable(page.locator('[data-test="report-body"]')),
            `${label} 查看页`,
          )
          const byCity = ([a]: [string, T1DetailRow[]], [b]: [string, T1DetailRow[]]) => a.localeCompare(b)
          expect([...viewDetails.entries()].sort(byCity)).toEqual([...previewDetails.entries()].sort(byCity))

          // 4. Refresh button triggers a new render and keeps exact T1 numbers.
          const refreshRes = page.waitForResponse(
            (res) =>
              res.request().method() === 'POST' &&
              res.url().endsWith(`/api/reports/${saved.id}/render`) &&
              res.status() === 200,
          )
          await page.locator('[data-test="refresh"]').click()
          const refreshed = (await (await refreshRes).json()) as ReportResultDto
          expect(refreshed.generatedAt).toBeTruthy()
          await expect(page.locator('[data-test="report-view"]')).toHaveAttribute('data-render-state', 'ready')
          assertT1ReportTable(await readReportTable(page.locator('[data-test="report-body"]')), `${label} 刷新后查看页`)

          detailsByDb.set(db, viewDetails)
        })
      }

      // Cross-DB consistency: every city's detail rows are identical across PG, MySQL and MariaDB.
      const pgDetails = detailsByDb.get('pg')!
      for (const db of ['mysql', 'mariadb'] as const) {
        const other = detailsByDb.get(db)!
        expect(new Set(other.keys()), `${db} vs pg city set`).toEqual(new Set(pgDetails.keys()))
        for (const [city, rows] of pgDetails) {
          expect(other.get(city), `${db} vs pg detail rows for city "${city}"`).toEqual(rows)
        }
      }
    } finally {
      await editorApi.dispose()
      await admin.dispose()
    }
  })

  test('#538 未发布报表可见性：所有者与管理员在列表和查看页都能看，查看者与其他编辑者列表看不到、直访查看页被拒', async ({
    browser,
  }) => {
    const admin = await Api.admin()
    const owner = await seedUser(admin, 'EDITOR', 'e2e-rv1-')
    const otherEditor = await seedUser(admin, 'EDITOR', 'e2e-rv2-')
    const viewer = await seedUser(admin, 'VIEWER', 'e2e-rv3-')
    const ownerApi = await Api.login(owner.username, owner.password)

    try {
      const ds = await createSyncedSampleDatasource(admin, 'pg', 'e2e-rpt-vis-')
      const dataset = await createTableDatasetApi(ownerApi, ds.id, ds.schema, 'sales_orders')
      const reportName = uniq('未发布可见性报表-')
      const report = await createReportApi(ownerApi, buildT1Template(dataset), reportName)
      expect(report.visibility).toBe('UNPUBLISHED')

      // 1. Owner and ADMIN can see the unpublished report in list and render T1 in view page.
      for (const [who, username, password] of [
        ['所有者 EDITOR', owner.username, owner.password],
        ['管理员 ADMIN', ADMIN.username, ADMIN.password],
      ] as const) {
        const ctx = await browser.newContext()
        const p = await ctx.newPage()
        try {
          await uiLogin(p, username, password)
          await p.goto('/reports')
          await p.locator(SEARCH).fill(reportName)
          const row = p.locator('[data-test="list-table"] .el-table__body tr')
          await expect(row, `${who} 列表可见`).toHaveCount(1)
          await expect(row.locator('[data-test="visibility"]')).toHaveText('未发布')

          await row.locator('[data-test="open-view"]').click()
          await expect(p).toHaveURL(new RegExp(`/reports/${report.id}$`))
          await expect(p.locator('[data-test="report-view"]')).toHaveAttribute('data-render-state', 'ready')
          await expect(p.locator('[data-test="visibility"]')).toHaveText('未发布')
          assertT1ReportTable(await readReportTable(p.locator('[data-test="report-body"]')), `${who} 查看页`)
        } finally {
          await ctx.close()
        }
      }

      // 2. VIEWER and non-owner EDITOR cannot see it in list and get in-place refusal on /reports/:id.
      for (const [who, user, expectCreateBtn] of [
        ['查看者 VIEWER', viewer, false],
        ['非所有者 EDITOR', otherEditor, true],
      ] as const) {
        const ctx = await browser.newContext()
        const p = await ctx.newPage()
        try {
          await uiLogin(p, user.username, user.password)
          await p.goto('/reports')
          await expect(p.locator('[data-test="report-create"]')).toHaveCount(expectCreateBtn ? 1 : 0)
          await p.locator(SEARCH).fill(reportName)
          await expect(p.locator('[data-test="list-table"] .el-table__body tr'), `${who} 列表不可见`).toHaveCount(0)

          await p.goto(`/reports/${report.id}`)
          const metaError = p.locator('[data-test="meta-error"]')
          await expect(metaError, `${who} 直访查看页被拒`).toBeVisible()
          await expect(metaError).toHaveAttribute('data-error-kind', 'not-visible')
          await expect(metaError).toContainText('无权查看此报表')
          await expect(metaError).not.toContainText('发布')
          await expect(p.getByTestId('report-table')).toHaveCount(0)
        } finally {
          await ctx.close()
        }
      }
    } finally {
      await ownerApi.dispose()
      await admin.dispose()
    }
  })
})
