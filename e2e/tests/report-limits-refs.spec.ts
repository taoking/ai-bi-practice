// 报表 Sprint 1 超限、错误定位与引用保护验收（#538，CR-008 §3.4 / §5.6 / §8.2，PRD US-72 / US-96 / US-97）：
// 1. 超限（QUERY_ROWS > 10,000 行、RESULT_CELLS > 100,000 格）时不出报表，设计页预览与查看页均有清晰原位提示；
// 2. 模板错误（REPORT_INVALID）与运行时数据异常（REPORT_DATA_INVALID / VALUE_NOT_UNIQUE）时不出报表，
//    设计页原位展示错误原因、改法建议、出错格高亮并支持点击定位；
// 3. 删除被报表引用的单表数据集、SQL 数据集移除被报表引用的字段、删除名下有报表的用户时，
//    引用保护弹窗列出「报表」并可跳转到报表查看页，原资源保持不变。
import { expect, test } from '@playwright/test'
import { Api, expectError, seedUser } from '../support/api'
import {
  createSqlDatasetApi,
  createSyncedSampleDatasource,
  createTableDatasetApi,
  sampleTableSqlRef,
  setSqlEditorValue,
  type ResourceRefDto,
} from '../support/chart'
import { ADMIN, uniq } from '../support/env'
import { fieldId } from '../support/pivot'
import {
  addReportSourceInUi,
  buildQueryRowsOverflowTemplate,
  buildResultCellsOverflowTemplate,
  buildT1Template,
  buildValueNotUniqueTemplate,
  createReportApi,
  selectGridCell,
  setCellAggregateInUi,
  setCellFieldInUi,
  setCellKindInUi,
  type ReportDto,
} from '../support/report'
import { SEARCH, uiLogin } from '../support/ui'

interface ResourceInUseBody {
  code: string
  requestId: string
  details: {
    references: ResourceRefDto[]
    total: number
    fields?: { fieldId: number; columnName: string }[]
  }
}

test.describe('报表 Sprint 1：超限提示、错误定位与引用保护 (#538)', () => {
  test('#538 超限提示（QUERY_ROWS & RESULT_CELLS）：超限时不出报表，设计页预览与查看页均有清晰原位提示', async ({
    page,
  }) => {
    const admin = await Api.admin()
    const editor = await seedUser(admin, 'EDITOR', 'e2e-rpt-lim-')
    const editorApi = await Api.login(editor.username, editor.password)

    try {
      const ds = await createSyncedSampleDatasource(admin, 'pg', 'e2e-rpt-lim-')
      const dataset = await createTableDatasetApi(editorApi, ds.id, ds.schema, 'sales_orders')

      // 1. QUERY_ROWS overflow: unfiltered DETAIL on sales_orders (10,952 > 10,000 rows).
      const queryRowsTpl = buildQueryRowsOverflowTemplate(dataset)
      const queryRowsPreview = await expectError(
        await editorApi.post('/api/reports/preview', { template: queryRowsTpl }),
        422,
        'REPORT_TOO_LARGE',
      )
      expect(queryRowsPreview.details).toMatchObject({ limit: 'QUERY_ROWS', max: 10000, sourceId: 's1' })

      const queryRowsReport = await createReportApi(editorApi, queryRowsTpl, uniq('超行数上限报表-'))

      // 2. RESULT_CELLS overflow: 2026 DETAIL (2,732 rows < 10,000) × 50 columns = 136,650 > 100,000 cells.
      const resultCellsTpl = buildResultCellsOverflowTemplate(dataset)
      const resultCellsPreview = await expectError(
        await editorApi.post('/api/reports/preview', { template: resultCellsTpl }),
        422,
        'REPORT_TOO_LARGE',
      )
      expect(resultCellsPreview.details).toMatchObject({ limit: 'RESULT_CELLS', max: 100000 })

      const resultCellsReport = await createReportApi(editorApi, resultCellsTpl, uniq('超格子上限报表-'))

      await uiLogin(page, editor.username, editor.password)

      // 1a. QUERY_ROWS on designer preview.
      await page.goto(`/reports/${queryRowsReport.id}/edit`)
      await expect(page.locator('[data-test="report-design-grid"]')).toBeVisible()
      const previewWait = page.waitForResponse(
        (res) => res.request().method() === 'POST' && res.url().endsWith('/api/reports/preview') && res.status() === 422,
      )
      await page.locator('[data-test="preview"]').click()
      await previewWait

      const previewErr = page.locator('[data-test="preview-error"]')
      await expect(previewErr).toBeVisible()
      await expect(previewErr).toHaveAttribute('data-error-kind', 'too-large')
      await expect(previewErr).toContainText('报表结果或模板超过上限，未能生成预览')
      await expect(previewErr.locator('[data-test="preview-limit-detail"]')).toContainText(
        '单条查询结果超过上限（最多 10000 行）',
      )
      await expect(page.getByTestId('report-table')).toHaveCount(0)

      // 1b. QUERY_ROWS on report view page.
      await page.goto(`/reports/${queryRowsReport.id}`)
      await expect(page.locator('[data-test="report-view"]')).toHaveAttribute('data-render-state', 'error')
      const renderRowsErr = page.locator('[data-test="render-error"]')
      await expect(renderRowsErr).toBeVisible()
      await expect(renderRowsErr).toHaveAttribute('data-error-kind', 'too-large')
      await expect(renderRowsErr).toContainText('报表结果超过上限，未能生成')
      await expect(renderRowsErr.locator('[data-test="limit-detail"]')).toContainText(
        '单条查询结果超过上限（最多 10000 行）',
      )
      await expect(page.getByTestId('report-table')).toHaveCount(0)

      // 2a. RESULT_CELLS on report view page.
      await page.goto(`/reports/${resultCellsReport.id}`)
      await expect(page.locator('[data-test="report-view"]')).toHaveAttribute('data-render-state', 'error')
      const renderCellsErr = page.locator('[data-test="render-error"]')
      await expect(renderCellsErr).toBeVisible()
      await expect(renderCellsErr).toHaveAttribute('data-error-kind', 'too-large')
      await expect(renderCellsErr).toContainText('报表结果超过上限，未能生成')
      await expect(renderCellsErr.locator('[data-test="limit-detail"]')).toContainText(
        '报表结果格子数超过上限（最多 100000 格）',
      )
      await expect(page.getByTestId('report-table')).toHaveCount(0)
    } finally {
      await editorApi.dispose()
      await admin.dispose()
    }
  })

  test('#538 模板错误定位（REPORT_INVALID）与运行时数据异常（VALUE_NOT_UNIQUE）：不出报表，设计页高亮出错格并支持点击定位', async ({
    page,
  }) => {
    const admin = await Api.admin()
    const editor = await seedUser(admin, 'EDITOR', 'e2e-rpt-err-')
    const editorApi = await Api.login(editor.username, editor.password)

    try {
      const ds = await createSyncedSampleDatasource(admin, 'pg', 'e2e-rpt-err-')
      const dataset = await createTableDatasetApi(editorApi, ds.id, ds.schema, 'sales_orders')
      const orderId = fieldId(dataset, 'order_id')
      const amount = fieldId(dataset, 'amount')

      await uiLogin(page, editor.username, editor.password)
      await page.goto('/reports/new')
      await expect(page.locator('[data-test="report-design-grid"]')).toBeVisible()
      await addReportSourceInUi(page, dataset, '订单')

      // 1. Trigger REPORT_INVALID (UNDER_DETAIL): A3 = DETAIL(order_id), B3 = AGGREGATE(SUM, amount) under A3.
      await setCellKindInUi(page, 'A3', 'DETAIL')
      await setCellFieldInUi(page, orderId)
      await setCellKindInUi(page, 'B3', 'AGGREGATE')
      await setCellFieldInUi(page, amount)
      await setCellAggregateInUi(page, 'SUM')

      await page
        .locator('[data-test="report-name-input"] input, input[data-test="report-name-input"]')
        .fill(uniq('模板错误定位测试-'))
      const saveErrRes = page.waitForResponse(
        (res) => res.request().method() === 'POST' && new URL(res.url()).pathname === '/api/reports' && res.status() === 422,
      )
      await page.locator('[data-test="save"]').click()
      const invalidBody = (await (await saveErrRes).json()) as {
        code: string
        details: { problems: { reason: string; cellId?: string }[] }
      }
      expect(invalidBody.code).toBe('REPORT_INVALID')
      expect(invalidBody.details.problems[0]?.reason).toBe('UNDER_DETAIL')

      const saveError = page.locator('[data-test="save-error"]')
      await expect(saveError).toBeVisible()
      await expect(saveError.locator('[data-test="save-problem-item"]').first()).toBeVisible()
      await expect(saveError.locator('[data-test="save-problem-advice"]').first()).toContainText('改法建议')
      // B3 is highlighted as error cell; clicking locate button moves selection back to B3.
      await expect(page.locator('[data-testid="report-design-table"] td[data-coord="B3"]')).toHaveClass(
        /report-design-grid__cell--error/,
      )
      await selectGridCell(page, 'A1')
      await saveError.locator('[data-test="problem-locate"]').first().click()
      await expect(page.locator('[data-test="selected-coord"]')).toHaveText('B3')

      // 2. Runtime REPORT_DATA_INVALID (VALUE_NOT_UNIQUE): GROUP(region) + VALUE(city) saves fine,
      //    but fails preview & view with in-place guidance and cell location (no table rendered).
      const notUniqueReport = await createReportApi(
        editorApi,
        buildValueNotUniqueTemplate(dataset),
        uniq('取值不唯一报表-'),
      )
      await page.goto(`/reports/${notUniqueReport.id}/edit`)
      await expect(page.locator('[data-test="report-design-grid"]')).toBeVisible()

      const previewErrRes = page.waitForResponse(
        (res) => res.request().method() === 'POST' && res.url().endsWith('/api/reports/preview') && res.status() === 422,
      )
      await page.locator('[data-test="preview"]').click()
      const dataInvalidBody = (await (await previewErrRes).json()) as {
        code: string
        details: { reason: string; cellId?: string }
      }
      expect(dataInvalidBody.code).toBe('REPORT_DATA_INVALID')
      expect(dataInvalidBody.details.reason).toBe('VALUE_NOT_UNIQUE')

      const previewErr = page.locator('[data-test="preview-error"]')
      await expect(previewErr).toBeVisible()
      await expect(previewErr).toHaveAttribute('data-error-kind', 'data-invalid')
      await expect(previewErr.locator('[data-test="preview-data-invalid-advice"]')).toBeVisible()
      await expect(page.getByTestId('report-table')).toHaveCount(0)
      await expect(page.locator('[data-testid="report-design-table"] td[data-coord="B2"]')).toHaveClass(
        /report-design-grid__cell--error/,
      )
      await selectGridCell(page, 'A1')
      await previewErr.locator('[data-test="preview-data-locate"]').click()
      await expect(page.locator('[data-test="selected-coord"]')).toHaveText('B2')

      // Same report on /reports/:id view page shows data-invalid error and renders no table.
      await page.goto(`/reports/${notUniqueReport.id}`)
      await expect(page.locator('[data-test="report-view"]')).toHaveAttribute('data-render-state', 'error')
      const viewErr = page.locator('[data-test="render-error"]')
      await expect(viewErr).toBeVisible()
      await expect(viewErr).toHaveAttribute('data-error-kind', 'data-invalid')
      await expect(viewErr).toContainText('报表数据异常，无法生成结果')
      await expect(page.getByTestId('report-table')).toHaveCount(0)
    } finally {
      await editorApi.dispose()
      await admin.dispose()
    }
  })

  test('#538 引用保护：删除被报表引用的单表数据集、SQL 数据集移除被报表引用的字段、删除名下有报表的用户，提示均包含「报表」且原资源未删', async ({
    page,
  }) => {
    const admin = await Api.admin()
    const editor = await seedUser(admin, 'EDITOR', 'e2e-rpt-ref-')
    const editorApi = await Api.login(editor.username, editor.password)

    try {
      const ds = await createSyncedSampleDatasource(admin, 'pg', 'e2e-rpt-ref-')
      const tableDataset = await createTableDatasetApi(
        editorApi,
        ds.id,
        ds.schema,
        'sales_orders',
        uniq('报表引用单表数据集-'),
      )
      const tableReportName = uniq('引用单表数据集的报表-')
      const tableReport: ReportDto = await createReportApi(editorApi, buildT1Template(tableDataset), tableReportName)

      const salesRef = sampleTableSqlRef('pg', 'sales_orders')
      const fullSql = `SELECT order_id, order_date, region, city, customer_name, amount FROM ${salesRef}`
      const dropCitySql = `SELECT order_id, order_date, region, customer_name, amount FROM ${salesRef}`
      const sqlDataset = await createSqlDatasetApi(admin, ds.id, fullSql, uniq('报表引用SQL数据集-'))
      const sqlReportName = uniq('引用SQL数据集的报表-')
      const sqlReport: ReportDto = await createReportApi(admin, buildT1Template(sqlDataset), sqlReportName)

      // 1. Delete table dataset referenced by a report (as its owner EDITOR) -> 409 RESOURCE_IN_USE.
      await uiLogin(page, editor.username, editor.password)
      await page.goto('/datasets')
      await page.locator(SEARCH).fill(tableDataset.name)
      await expect(page.locator(`[data-test="actions-${tableDataset.id}"] [data-test="delete"]`)).toBeVisible()
      await page.locator(`[data-test="actions-${tableDataset.id}"] [data-test="delete"]`).click()

      const delDsRes = page.waitForResponse(
        (res) =>
          res.request().method() === 'DELETE' &&
          res.url().endsWith(`/api/datasets/${tableDataset.id}`) &&
          res.status() === 409,
      )
      await page.getByRole('dialog').getByRole('button', { name: '删除' }).click()
      const delDsErr = (await (await delDsRes).json()) as ResourceInUseBody
      expect(delDsErr.code).toBe('RESOURCE_IN_USE')
      expect(delDsErr.details.total).toBe(1)
      expect(delDsErr.details.references).toEqual([
        expect.objectContaining({ type: 'REPORT', id: tableReport.id, name: tableReportName }),
      ])

      const refDialog = page.locator('[data-test="references-dialog"]')
      await expect(refDialog).toBeVisible()
      await expect(refDialog).toContainText('报表')
      await expect(refDialog.locator('[data-test="reference-type"]')).toHaveText(['报表'])
      await expect(refDialog.locator('[data-test="reference-link"]')).toHaveText([tableReportName])
      await refDialog.locator('[data-test="reference-link"]').first().click()
      await expect(refDialog).toBeHidden()
      await expect(page).toHaveURL(new RegExp(`/reports/${tableReport.id}$`))
      expect((await admin.get(`/api/datasets/${tableDataset.id}`)).status()).toBe(200)

      // 2. Edit SQL dataset (as ADMIN) to drop `city` referenced by `sqlReport` -> 422 DATASET_FIELD_IN_USE.
      await page.locator('[data-test="logout"]').click()
      await expect(page.locator('input[name="username"]')).toBeVisible()
      await uiLogin(page, ADMIN.username, ADMIN.password)
      await page.goto(`/datasets/${sqlDataset.id}`)
      await page.getByRole('tab', { name: 'SQL' }).click()
      await expect(page.locator('[data-test="sql-tab-panel"]')).toBeVisible()
      await setSqlEditorValue(page, dropCitySql)

      const fieldInUseRes = page.waitForResponse(
        (res) =>
          res.request().method() === 'PUT' &&
          res.url().endsWith(`/api/datasets/${sqlDataset.id}/sql`) &&
          res.status() === 422,
      )
      await page.locator('[data-test="sql-save"]').click()
      const fieldErr = (await (await fieldInUseRes).json()) as ResourceInUseBody
      expect(fieldErr.code).toBe('DATASET_FIELD_IN_USE')
      expect(fieldErr.details.fields?.map((f) => f.columnName)).toEqual(['city'])
      expect(fieldErr.details.references).toEqual([
        expect.objectContaining({ type: 'REPORT', id: sqlReport.id, name: sqlReportName }),
      ])

      await expect(refDialog).toBeVisible()
      await expect(refDialog).toContainText('报表')
      await expect(refDialog.locator('[data-test="affected-field"]')).toHaveText(['city'])
      await expect(refDialog.locator('[data-test="reference-type"]')).toHaveText(['报表'])
      await expect(refDialog.locator('[data-test="reference-link"]')).toHaveText([sqlReportName])
      await refDialog.locator('[data-test="references-close"]').click()
      await expect(refDialog).toBeHidden()
      const sqlDsAfterRes = await admin.get(`/api/datasets/${sqlDataset.id}`)
      expect(sqlDsAfterRes.status(), await sqlDsAfterRes.text()).toBe(200)
      const sqlDsAfter = (await sqlDsAfterRes.json()) as {
        sql: string
        version: number
        fields: { columnName: string }[]
      }
      expect(sqlDsAfter.version).toBe(sqlDataset.version)
      expect(sqlDsAfter.sql).toBe(fullSql)
      expect(sqlDsAfter.fields.map((f) => f.columnName)).toContain('city')

      // 3. Delete user who owns a report (as ADMIN) -> 409 RESOURCE_IN_USE listing "报表".
      await page.goto('/users')
      await page.locator(SEARCH).fill(editor.username)
      const delUserBtn = page.locator(`[data-test="actions-${editor.username}"] [data-test="delete"]`)
      await expect(delUserBtn).toBeVisible()
      await delUserBtn.click()

      const delUserRes = page.waitForResponse(
        (res) =>
          res.request().method() === 'DELETE' &&
          res.url().endsWith(`/api/users/${editor.id}`) &&
          res.status() === 409,
      )
      await page.getByRole('dialog').getByRole('button', { name: '删除' }).click()
      const delUserErr = (await (await delUserRes).json()) as ResourceInUseBody
      expect(delUserErr.code).toBe('RESOURCE_IN_USE')
      expect(delUserErr.details.references).toEqual(
        expect.arrayContaining([
          expect.objectContaining({ type: 'REPORT', id: tableReport.id, name: tableReportName }),
        ]),
      )

      await expect(refDialog).toBeVisible()
      await expect(refDialog).toContainText('报表')
      const reportRefItem = refDialog.locator('[data-test="reference-item"]').filter({ hasText: tableReportName })
      await expect(reportRefItem).toHaveCount(1)
      await expect(reportRefItem.locator('[data-test="reference-type"]')).toHaveText('报表')
      await reportRefItem.locator('[data-test="reference-link"]').click()
      await expect(refDialog).toBeHidden()
      await expect(page).toHaveURL(new RegExp(`/reports/${tableReport.id}$`))
      expect((await admin.getUser(editor.id)).enabled).toBe(true)
    } finally {
      await editorApi.dispose()
      await admin.dispose()
    }
  })
})
