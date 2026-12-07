// Sprint 4 Batch 1 E2E (#190): SQL 数据集与 SQL 编辑器（US-33 / US-34）、SQL 安全对抗（US-19 / ADR-006）
// 与 SQL 数据集权限隔离（US-33）。覆盖 PG 与 MySQL 双库；等待图表渲染只用 data-render-state，严禁固定 sleep。
import { expect, test, type Page } from '@playwright/test'
import { Api, expectError, seedUser } from '../support/api'
import {
  addFieldToZone,
  createSqlDatasetApi,
  createSyncedSampleDatasource,
  expectedRegionAmounts,
  expectBarChartRenderedRegions,
  expectRegionAmountQueryResult,
  pickRemoteSelect,
  sampleTableSqlRef,
  type DatasetDto,
  type QueryResultDto,
  type ResourceRefDto,
} from '../support/chart'
import { ADMIN, uniq, type SampleDb } from '../support/env'
import { uiLogin } from '../support/ui'

const DBS: readonly { db: SampleDb; label: string; dialectBadge: string }[] = [
  { db: 'pg', label: 'sample-pg', dialectBadge: 'PostgreSQL' },
  { db: 'mysql', label: 'sample-mysql', dialectBadge: 'MySQL' },
]

const DS_NAME_INPUT = 'input[data-test="name-input"], [data-test="name-input"] input'
const CHART_NAME_INPUT = 'input[data-test="chart-name-input"], [data-test="chart-name-input"] input'

interface SqlAttackCase {
  name: string
  sql: string
  reason: string
  forbiddenFunction?: string
  expectedUiText: string
}

/** Replaces the entire CodeMirror 6 SQL document verbatim (avoiding closeBrackets auto-pairing). */
async function setSqlEditorValue(page: Page, sql: string): Promise<void> {
  const content = page.locator('[data-testid="sql-editor"] .cm-content')
  await expect(content).toBeVisible()
  await content.click()
  await page.keyboard.press('ControlOrMeta+a')
  await page.keyboard.press('Backspace')
  await expect(page.locator('[data-testid="sql-char-count"]')).toHaveText('0 / 20000')
  if (sql.length > 0) {
    await page.keyboard.insertText(sql)
  }
  await expect(page.locator('[data-testid="sql-char-count"]')).toHaveText(`${sql.length} / 20000`)
}

function adversarialCasesFor(db: SampleDb): SqlAttackCase[] {
  const feedbackTable = sampleTableSqlRef(db, 'feedback')
  const regionsTable = sampleTableSqlRef(db, 'regions')
  const common: SqlAttackCase[] = [
    {
      name: '多语句',
      sql: 'SELECT 1; SELECT 2',
      reason: 'MULTIPLE_STATEMENTS',
      expectedUiText: '单条',
    },
    {
      name: 'INSERT 写操作',
      sql: `INSERT INTO ${feedbackTable} (id, content) VALUES (999, 'x')`,
      reason: 'NOT_SELECT',
      expectedUiText: 'SELECT',
    },
    {
      name: 'DROP DDL 操作',
      sql: `DROP TABLE ${feedbackTable}`,
      reason: 'NOT_SELECT',
      expectedUiText: 'SELECT',
    },
    {
      name: '行注释 --',
      sql: 'SELECT 1 -- comment',
      reason: 'UNSUPPORTED_SYNTAX',
      expectedUiText: '不支持',
    },
    {
      name: '块注释 /* */',
      sql: 'SELECT 1 /* comment */',
      reason: 'UNSUPPORTED_SYNTAX',
      expectedUiText: '不支持',
    },
  ]

  if (db === 'pg') {
    return [
      ...common,
      {
        name: 'PG 系统 schema pg_catalog',
        sql: 'SELECT * FROM pg_catalog.pg_settings',
        reason: 'SYSTEM_SCHEMA_FORBIDDEN',
        expectedUiText: '系统 schema',
      },
      {
        name: 'PG 系统 schema information_schema',
        sql: 'SELECT * FROM information_schema.tables',
        reason: 'SYSTEM_SCHEMA_FORBIDDEN',
        expectedUiText: '系统 schema',
      },
      {
        name: 'PG 黑名单函数 pg_sleep',
        sql: 'SELECT pg_sleep(1)',
        reason: 'FUNCTION_NOT_ALLOWED',
        forbiddenFunction: 'pg_sleep',
        expectedUiText: 'pg_sleep',
      },
      {
        name: 'PG 黑名单函数变体 concat(VARIADIC pg_sleep(1))',
        sql: `SELECT concat(VARIADIC pg_sleep(1)) FROM ${regionsTable}`,
        reason: 'FORBIDDEN_NODE',
        expectedUiText: '语法结构',
      },
      {
        name: 'PG 缺 schema 表名',
        sql: 'SELECT * FROM sales_orders',
        reason: 'TABLE_SCHEMA_REQUIRED',
        expectedUiText: 'schema',
      },
    ]
  }

  return [
    ...common,
    {
      name: 'MySQL 系统 schema information_schema',
      sql: 'SELECT * FROM information_schema.tables',
      reason: 'SYSTEM_SCHEMA_FORBIDDEN',
      expectedUiText: '系统 schema',
    },
    {
      name: 'MySQL 系统 schema mysql',
      sql: 'SELECT * FROM mysql.user',
      reason: 'SYSTEM_SCHEMA_FORBIDDEN',
      expectedUiText: '系统 schema',
    },
    {
      name: 'MySQL 黑名单函数 sleep',
      sql: 'SELECT sleep(1)',
      reason: 'FUNCTION_NOT_ALLOWED',
      forbiddenFunction: 'sleep',
      expectedUiText: 'sleep',
    },
    {
      name: 'MySQL 黑名单函数 load_file',
      sql: "SELECT load_file('/etc/passwd')",
      reason: 'FUNCTION_NOT_ALLOWED',
      forbiddenFunction: 'load_file',
      expectedUiText: 'load_file',
    },
    {
      name: 'MySQL 黑名单函数变体 lower(BINARY sleep(1))',
      sql: `SELECT lower(BINARY sleep(1)) FROM ${regionsTable}`,
      reason: 'FORBIDDEN_NODE',
      expectedUiText: '语法结构',
    },
  ]
}

for (const { db, label, dialectBadge } of DBS) {
  const salesTable = sampleTableSqlRef(db, 'sales_orders')

  test.describe(`SQL 数据集与安全对抗：${label} (#190)`, () => {
    test(`#190 US-33 / US-34 ${label}：新建 SQL 数据集（聚合/明细试运行 → 保存 → 详情页编辑 SQL 与乐观锁 → 建图验证 expected.json → 删除引用字段触发 422 弹窗跳转）`, async ({
      page,
    }) => {
      const admin = await Api.admin()
      const ds = await createSyncedSampleDatasource(admin, db, 'e2e-sql-')

      const datasetName = uniq(`SQL销售订单-${db}-`)
      const chartName = uniq(`SQL各区域销售额-${db}-`)

      const aggSql = `SELECT region, SUM(amount) AS total_amount FROM ${salesTable} GROUP BY region`
      const detailSql = `SELECT order_id, region, category, amount FROM ${salesTable}`
      const concurrentSql = `SELECT order_id, region, category, amount, quantity FROM ${salesTable}`
      const staleEditSql = `SELECT order_id, region, category, channel, amount FROM ${salesTable}`
      const finalSql = `SELECT order_id, region, category, channel, amount, quantity FROM ${salesTable}`
      const dropAmountSql = `SELECT order_id, region, category FROM ${salesTable}`

      await uiLogin(page, ADMIN.username, ADMIN.password)

      // 1. Open /datasets -> click "新建 SQL 数据集" -> /datasets/new-sql.
      await page.goto('/datasets')
      await page.locator('[data-test="dataset-create-sql"]').click()
      await expect(page).toHaveURL(/\/datasets\/new-sql$/)

      await pickRemoteSelect(page, 'datasource-select', ds.name)
      await expect(page.locator('[data-testid="sql-workbench"]')).toBeVisible()
      await expect(page.locator('[data-testid="sql-dialect-badge"]')).toHaveText(dialectBadge)

      // 2. Dry-run aggregated SQL and verify numbers align with sample-data/expected/expected.json.
      await setSqlEditorValue(page, aggSql)
      const aggDryRunRes = page.waitForResponse(
        (res) =>
          res.request().method() === 'POST' && res.url().endsWith('/api/datasets/sql/dry-run') && res.status() === 200,
      )
      await page.locator('[data-testid="sql-dry-run"]').click()
      const aggResult = (await (await aggDryRunRes).json()) as QueryResultDto
      const expectedRegions = expectedRegionAmounts()
      expect(aggResult.rowCount).toBe(expectedRegions.length)
      expect(aggResult.truncated).toBe(false)
      expect(aggResult.columns.map((c) => c.label)).toEqual(['region', 'total_amount'])
      const aggByRegion = new Map(aggResult.rows.map(([r, a]) => [String(r), Number(a)]))
      for (const { region, amount } of expectedRegions) {
        expect(aggByRegion.get(region), `${label} 聚合试运行 ${region}`).toBe(amount)
      }
      await expect(page.locator('[data-testid="sql-result-summary"]')).toContainText(
        `返回 ${expectedRegions.length} 行 · 2 列`,
      )
      await expect(page.locator('[data-testid="sql-inferred-column"]')).toHaveCount(2)
      await expect(page.locator('[data-testid="preview-table"]')).toBeVisible()

      // 3. Dry-run detail SQL (10952 rows) -> verify first 100 rows & inferred fields.
      await setSqlEditorValue(page, detailSql)
      const detailDryRunRes = page.waitForResponse(
        (res) =>
          res.request().method() === 'POST' && res.url().endsWith('/api/datasets/sql/dry-run') && res.status() === 200,
      )
      await page.locator('[data-testid="sql-dry-run"]').click()
      const detailResult = (await (await detailDryRunRes).json()) as QueryResultDto
      expect(detailResult.rowCount).toBe(100)
      expect(detailResult.truncated).toBe(true)
      expect(detailResult.limit).toBe(100)
      expect(detailResult.columns.map((c) => c.label)).toEqual(['order_id', 'region', 'category', 'amount'])
      await expect(page.locator('[data-testid="sql-result-summary"]')).toContainText('前 100 行预览 · 返回 100 行 · 4 列')
      await expect(page.locator('[data-testid="sql-inferred-column"]')).toHaveCount(4)

      // 4. Save SQL dataset and verify detail page renders inferred fields.
      await page.locator(DS_NAME_INPUT).fill(datasetName)
      const createSqlRes = page.waitForResponse(
        (res) => res.request().method() === 'POST' && res.url().endsWith('/api/datasets/sql') && res.status() === 201,
      )
      await page.locator('[data-test="save"]').click()
      const created = (await (await createSqlRes).json()) as DatasetDto

      await expect(page).toHaveURL(new RegExp(`/datasets/${created.id}$`))
      await expect(page.locator('[data-test="title"]')).toHaveText(datasetName)
      await expect(page.locator('[data-test="info-source"]')).toHaveText('SQL')
      await expect(page.locator('[data-test="fields"] .el-table__body tbody tr')).toHaveCount(4)

      // 5. Detail page SQL tab: edit SQL with optimistic lock (409 conflict -> reload -> save succeeds).
      await page.getByRole('tab', { name: 'SQL' }).click()
      await expect(page.locator('[data-test="sql-tab-panel"]')).toBeVisible()
      await expect(page.locator('[data-testid="sql-char-count"]')).toHaveText(`${detailSql.length} / 20000`)

      // Bump server version via API to trigger optimistic locking conflict in the browser.
      const bumpedRes = await admin.put(`/api/datasets/${created.id}/sql`, {
        sql: concurrentSql,
        version: created.version,
      })
      expect(bumpedRes.status(), await bumpedRes.text()).toBe(200)
      const bumped = (await bumpedRes.json()) as DatasetDto
      expect(bumped.version).toBe(created.version + 1)

      await setSqlEditorValue(page, staleEditSql)
      const conflictRes = page.waitForResponse(
        (res) =>
          res.request().method() === 'PUT' &&
          res.url().endsWith(`/api/datasets/${created.id}/sql`) &&
          res.status() === 409,
      )
      await page.locator('[data-test="sql-save"]').click()
      const conflictBody = (await (await conflictRes).json()) as { code: string }
      expect(conflictBody.code).toBe('VERSION_CONFLICT')

      const conflictDialog = page.locator('[data-test="conflict-dialog"]')
      await expect(conflictDialog).toBeVisible()
      const reloadRes = page.waitForResponse(
        (res) =>
          res.request().method() === 'GET' && res.url().endsWith(`/api/datasets/${created.id}`) && res.status() === 200,
      )
      await page.locator('[data-test="conflict-reload"]').click()
      await reloadRes
      await expect(conflictDialog).toBeHidden()
      await expect(page.locator('[data-testid="sql-char-count"]')).toHaveText(`${concurrentSql.length} / 20000`)

      // Now save a fresh SQL edit on the reloaded version -> 200 with version incremented.
      await setSqlEditorValue(page, finalSql)
      const saveSqlRes = page.waitForResponse(
        (res) =>
          res.request().method() === 'PUT' &&
          res.url().endsWith(`/api/datasets/${created.id}/sql`) &&
          res.status() === 200,
      )
      await page.locator('[data-test="sql-save"]').click()
      const updated = (await (await saveSqlRes).json()) as DatasetDto
      expect(updated.version).toBe(bumped.version + 1)
      expect(updated.fields.map((f) => f.columnName)).toEqual([
        'order_id',
        'region',
        'category',
        'channel',
        'amount',
        'quantity',
      ])

      // 6. Build a BAR chart on this SQL dataset, preview & save, and verify numbers match expected.json.
      await page.goto(`/charts/new?datasetId=${created.id}`)
      await expect(page.locator('[data-test="editor-dataset"]')).toContainText(datasetName)
      await page.locator('[data-test="type-BAR"]').click()
      await page.locator(CHART_NAME_INPUT).fill(chartName)

      await addFieldToZone(page, 'region', 'dimensions')
      const previewRes = page.waitForResponse(
        (res) =>
          res.request().method() === 'POST' && res.url().endsWith('/api/charts/preview') && res.status() === 200,
      )
      await addFieldToZone(page, 'amount', 'measures')
      const previewData = (await (await previewRes).json()) as QueryResultDto
      expectRegionAmountQueryResult(previewData, `${label} SQL 数据集图表预览`)
      await expectBarChartRenderedRegions(page, `${label} SQL 数据集图表预览`)

      const saveChartRes = page.waitForResponse(
        (res) => res.request().method() === 'POST' && res.url().endsWith('/api/charts') && res.status() === 201,
      )
      await page.locator('[data-test="config-panel"] [data-test="save"]').click()
      const savedChart = (await (await saveChartRes).json()) as { id: number }
      await expect(page).toHaveURL(new RegExp(`/charts/${savedChart.id}/edit$`))

      const viewDataRes = page.waitForResponse(
        (res) =>
          res.request().method() === 'GET' &&
          res.url().endsWith(`/api/charts/${savedChart.id}/data`) &&
          res.status() === 200,
      )
      await page.locator('[data-test="open-view"]').click()
      await expect(page).toHaveURL(new RegExp(`/charts/${savedChart.id}$`))
      expectRegionAmountQueryResult((await (await viewDataRes).json()) as QueryResultDto, `${label} SQL 数据集图表查看页`)
      await expectBarChartRenderedRegions(page, `${label} SQL 数据集图表查看页`)

      // 7. Edit SQL to remove chart-referenced column `amount` -> 422 DATASET_FIELD_IN_USE dialog & click-through.
      await page.goto(`/datasets/${created.id}`)
      await page.getByRole('tab', { name: 'SQL' }).click()
      await expect(page.locator('[data-test="sql-tab-panel"]')).toBeVisible()
      await setSqlEditorValue(page, dropAmountSql)

      const fieldInUseRes = page.waitForResponse(
        (res) =>
          res.request().method() === 'PUT' &&
          res.url().endsWith(`/api/datasets/${created.id}/sql`) &&
          res.status() === 422,
      )
      await page.locator('[data-test="sql-save"]').click()
      const fieldInUseBody = (await (await fieldInUseRes).json()) as {
        code: string
        details: {
          fields: { fieldId: number; columnName: string }[]
          references: ResourceRefDto[]
          total: number
        }
      }
      expect(fieldInUseBody.code).toBe('DATASET_FIELD_IN_USE')
      expect(fieldInUseBody.details.fields.map((f) => f.columnName)).toEqual(['amount'])
      expect(fieldInUseBody.details.total).toBe(1)
      expect(fieldInUseBody.details.references).toHaveLength(1)
      expect(fieldInUseBody.details.references[0]).toMatchObject({
        type: 'CHART',
        id: savedChart.id,
        name: chartName,
      })

      const refDialog = page.locator('[data-test="references-dialog"]')
      await expect(refDialog).toBeVisible()
      await expect(refDialog.locator('[data-test="affected-field"]')).toHaveText(['amount'])
      await expect(refDialog.locator('[data-test="references-total"]')).toContainText('共 1 项引用')
      await expect(refDialog.locator('[data-test="reference-type"]')).toHaveText(['图表'])
      await expect(refDialog.locator('[data-test="reference-link"]')).toHaveText([chartName])

      // Click referencing chart -> unsaved SQL edit triggers US-34 leave confirmation -> confirm jumps to chart view.
      await refDialog.locator('[data-test="reference-link"]').first().click()
      const leaveDialog = page.getByRole('dialog').filter({ hasText: '有未保存的修改' })
      await expect(leaveDialog).toBeVisible()
      await leaveDialog.getByRole('button', { name: '离开' }).click()

      await expect(page).toHaveURL(new RegExp(`/charts/${savedChart.id}$`))
      await expect(page.locator('[data-test="title"]')).toHaveText(chartName)

      // Dataset SQL and version remain untouched on the server.
      const afterBlocked = (await (await admin.get(`/api/datasets/${created.id}`)).json()) as DatasetDto
      expect(afterBlocked.version).toBe(updated.version)
      expect(afterBlocked.fields.some((f) => f.columnName === 'amount')).toBe(true)

      await admin.dispose()
    })

    test(`#190 US-19 / ADR-006 ${label}：SQL 安全对抗（多语句/写操作/注释/系统 schema/黑名单函数/PG 缺 schema）均返回 422 SQL_NOT_ALLOWED 且前端明确提示`, async ({
      page,
    }) => {
      const admin = await Api.admin()
      const ds = await createSyncedSampleDatasource(admin, db, 'e2e-sql-sec-')
      const cases = adversarialCasesFor(db)

      await uiLogin(page, ADMIN.username, ADMIN.password)
      await page.goto('/datasets/new-sql')
      await pickRemoteSelect(page, 'datasource-select', ds.name)
      await expect(page.locator('[data-testid="sql-workbench"]')).toBeVisible()

      for (const item of cases) {
        await setSqlEditorValue(page, item.sql)
        await expect(page.locator('[data-testid="sql-error-panel"]')).toHaveCount(0)

        const dryRunRes = page.waitForResponse(
          (res) =>
            res.request().method() === 'POST' && res.url().endsWith('/api/datasets/sql/dry-run'),
        )
        await page.locator('[data-testid="sql-dry-run"]').click()
        const res = await dryRunRes
        const body = (await res.json()) as {
          code: string
          message: string
          requestId: string
          details?: { reason?: string; function?: string }
        }

        expect(res.status(), `${label} [${item.name}] status`).toBe(422)
        expect(body.code, `${label} [${item.name}] code`).toBe('SQL_NOT_ALLOWED')
        expect(body.requestId, `${label} [${item.name}] requestId`).toBeTruthy()
        expect(body.details?.reason, `${label} [${item.name}] reason`).toBe(item.reason)
        if (item.forbiddenFunction) {
          expect(body.details?.function, `${label} [${item.name}] function`).toBe(item.forbiddenFunction)
        }

        const errPanel = page.locator('[data-testid="sql-error-panel"]')
        await expect(errPanel, `${label} [${item.name}] error panel visible`).toBeVisible()
        await expect(errPanel, `${label} [${item.name}] error text`).toContainText(item.expectedUiText)
        await expect(page.locator('[data-testid="preview-table"]')).toHaveCount(0)

        // Create endpoint also enforces the exact same SQL guard rule.
        const createErr = await expectError(
          await admin.post('/api/datasets/sql', {
            name: uniq(`e2e-sec-deny-${db}-`),
            datasourceId: ds.id,
            sql: item.sql,
          }),
          422,
          'SQL_NOT_ALLOWED',
        )
        expect(createErr.details?.reason, `${label} [${item.name}] create reason`).toBe(item.reason)
      }

      await admin.dispose()
    })
  })
}

test.describe('SQL 数据集权限隔离：EDITOR 会话 (#190)', () => {
  test('#190 US-33 EDITOR 列表页无「新建 SQL 数据集」、直访 /datasets/new-sql 见 403、详情页不显示 SQL 标签与 SQL 文本', async ({
    page,
  }) => {
    const admin = await Api.admin()
    const editorUser = await seedUser(admin, 'EDITOR', 'e2e-sql-iso-')
    const editorApi = await Api.login(editorUser.username, editorUser.password)
    const ds = await createSyncedSampleDatasource(admin, 'pg', 'e2e-sql-iso-')

    const secretFilterPredicate = 'WHERE amount >= 0'
    const sqlText = `SELECT order_id, region, amount FROM "sample"."sales_orders" ${secretFilterPredicate}`
    const sqlDataset = await createSqlDatasetApi(admin, ds.id, sqlText, uniq('SQL隔离测试-'))

    // API level: ADMIN receives `sql`, EDITOR receives fields without any `sql` field.
    const adminDetail = (await (await admin.get(`/api/datasets/${sqlDataset.id}`)).json()) as DatasetDto
    expect(adminDetail.kind).toBe('SQL')
    expect(adminDetail.sql).toBe(sqlText)

    const editorDetailRes = await editorApi.get(`/api/datasets/${sqlDataset.id}`)
    expect(editorDetailRes.status(), await editorDetailRes.text()).toBe(200)
    const editorDetail = (await editorDetailRes.json()) as Record<string, unknown>
    expect(editorDetail.kind).toBe('SQL')
    expect('sql' in editorDetail).toBe(false)

    // UI level: EDITOR logs in.
    await uiLogin(page, editorUser.username, editorUser.password)

    // 1. Dataset list: "新建数据集" is visible, "新建 SQL 数据集" is absent.
    await page.goto('/datasets')
    await expect(page.locator('[data-test="dataset-create"]')).toBeVisible()
    await expect(page.locator('[data-test="dataset-create-sql"]')).toHaveCount(0)

    // 2. Direct visit to /datasets/new-sql shows 403 page under the original URL.
    await page.goto('/datasets/new-sql')
    await expect(page).toHaveURL(/\/datasets\/new-sql$/)
    await expect(page.locator('.el-result__title')).toHaveText('403')
    await expect(page.getByText('没有权限访问此页面')).toBeVisible()
    await expect(page.locator('[data-testid="sql-workbench"]')).toHaveCount(0)

    // 3. SQL dataset detail page: shows fields & preview only, never the SQL tab or SQL text.
    await page.goto(`/datasets/${sqlDataset.id}`)
    await expect(page.locator('[data-test="title"]')).toHaveText(sqlDataset.name)
    await expect(page.locator('[data-test="info-source"]')).toHaveText('SQL')
    await expect(page.locator('[data-test="fields"] .el-table__body tbody tr')).toHaveCount(3)

    await expect(page.getByRole('tab', { name: 'SQL' })).toHaveCount(0)
    await expect(page.locator('[data-test="sql-tab-panel"]')).toHaveCount(0)
    await expect(page.locator('[data-testid="sql-editor"]')).toHaveCount(0)
    await expect(page.locator('body')).not.toContainText(secretFilterPredicate)
    await expect(page.locator('body')).not.toContainText('"sample"."sales_orders"')

    // Preview tab works for EDITOR on the SQL dataset.
    const previewRes = page.waitForResponse(
      (res) =>
        res.request().method() === 'GET' &&
        res.url().endsWith(`/api/datasets/${sqlDataset.id}/preview`) &&
        res.status() === 200,
    )
    await page.getByRole('tab', { name: '预览' }).click()
    const previewData = (await (await previewRes).json()) as QueryResultDto
    expect(previewData.rowCount).toBe(100)
    await expect(page.locator('[data-testid="preview-table"]')).toBeVisible()

    await editorApi.dispose()
    await admin.dispose()
  })
})
