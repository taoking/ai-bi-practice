// US-16 元数据同步与表结构树 + US-17 表数据预览（#149 第一部分；后端 #139/#140，前端 #144）。
// Table names, row counts, columns, system types and sample codes/regions come from
// sample-data/expected/expected.json (`tables`, `schema`, `sales_orders`).
import { expect, test, type Locator, type Page } from '@playwright/test'
import { Api } from '../support/api'
import { getDatasource, waitForSyncSettled } from '../support/datasource'
import { ADMIN, EXPECTED, sampleDb, uniq, type SampleDb, type SystemDataType } from '../support/env'
import { SEARCH, uiLogin } from '../support/ui'

const DATA_TYPE_LABELS: Record<SystemDataType, string> = {
  STRING: '文本',
  INTEGER: '整数',
  DECIMAL: '小数',
  DATE: '日期',
  DATETIME: '日期时间',
  BOOLEAN: '布尔',
  UNKNOWN: '未知类型',
}

const TREE_SEARCH = 'input[data-testid="schema-tree-search"], [data-testid="schema-tree-search"] input'
const PREVIEW_LIMIT = 100

const EXPECTED_TABLE_NAMES = Object.keys(EXPECTED.tables).sort()
const EXPECTED_TABLE_COUNT = EXPECTED_TABLE_NAMES.length
const EXPECTED_COLUMN_COUNT = EXPECTED_TABLE_NAMES.reduce((n, name) => n + EXPECTED.tables[name].columns.length, 0)

const DBS: readonly { db: SampleDb; label: string; typeLabel: string }[] = [
  { db: 'pg', label: 'sample-pg', typeLabel: 'PostgreSQL' },
  { db: 'mysql', label: 'sample-mysql', typeLabel: 'MySQL' },
  { db: 'mariadb', label: 'sample-mariadb', typeLabel: 'MariaDB' },
]

function tableKey(schema: string, table: string): string {
  return `table:${JSON.stringify([schema, table])}`
}

function tableNode(page: Page, schema: string, table: string): Locator {
  return page.locator(`[data-test="node-table"][data-key='${tableKey(schema, table)}']`)
}

function columnNodes(page: Page, schema: string, table: string): Locator {
  return page.locator(`[data-test="node-column"][data-key^='${tableKey(schema, table)}:']`)
}

async function createSampleDatasource(api: Api, db: SampleDb): Promise<{ id: number; name: string; version: number; updatedAt: string }> {
  const { expected: _e, ...conn } = sampleDb(db, 'reader')
  const name = uniq(`e2e-meta-${db}-`)
  const res = await api.post('/api/datasources', { name, ...conn, timezone: 'UTC' })
  expect(res.status(), await res.text()).toBe(201)
  return (await res.json()) as { id: number; name: string; version: number; updatedAt: string }
}

for (const { db, label, typeLabel } of DBS) {
  const schema = EXPECTED.schema[db]

  test.describe(`US-16 / US-17 元数据同步与表预览：${label} (#149)`, () => {
    test(`${db === 'mariadb' ? '#333' : '#149'} US-16 ${label}：ADMIN 同步元数据，表结构树显示示例表与字段类型，不改 version/updatedAt`, async ({ page }) => {
      const admin = await Api.admin()
      const ds = await createSampleDatasource(admin, db)
      // US-16: creating a datasource triggers an automatic metadata sync without bumping version/updatedAt (PRD §2.7).
      const settled = await waitForSyncSettled(admin, ds.id)
      expect(settled.sync).toMatchObject({
        status: 'SUCCEEDED',
        tableCount: EXPECTED_TABLE_COUNT,
        columnCount: EXPECTED_COLUMN_COUNT,
        truncated: false,
      })
      expect(settled.version).toBe(ds.version)
      expect(settled.updatedAt).toBe(ds.updatedAt)

      // Open the datasource detail page from the list and check the list sync badge.
      await uiLogin(page, ADMIN.username, ADMIN.password)
      await page.goto('/datasources')
      await page.locator(SEARCH).fill(ds.name)
      const listRow = page.locator('[data-test="list-table"] .el-table__body tr', { hasText: ds.name })
      await expect(listRow).toHaveCount(1)
      await expect(listRow.locator('[data-test="sync"]')).toHaveText('同步成功')
      await listRow.locator('[data-test="open-detail"]').click()
      await expect(page).toHaveURL(new RegExp(`/datasources/${ds.id}$`))
      await expect(page.locator('[data-test="title"]')).toHaveText(ds.name)
      await expect(page.locator('.datasource-detail-view__head')).toContainText(typeLabel)

      // Confirm the initial schema tree has loaded before triggering a manual sync, so the reload
      // GET /tables and <el-tree> rebuild (treeVersion += 1) can be awaited deterministically.
      const tree = page.locator('[data-testid="schema-tree"]')
      const tableNodes = tree.locator('[data-test="node-table"]')
      await expect(tableNodes).toHaveCount(EXPECTED_TABLE_COUNT)
      const oldTreeEl = await tree.locator('.schema-tree__tree').elementHandle()
      expect(oldTreeEl).not.toBeNull()

      // Trigger manual sync from the detail page and wait for both the sync status and the tree reload.
      const reloadTables = page.waitForResponse(
        (res) =>
          res.request().method() === 'GET' &&
          res.url().endsWith(`/api/datasources/${ds.id}/tables`) &&
          res.status() === 200,
      )
      await page.locator('[data-test="sync"]').click()
      const expectedCounts = `${EXPECTED_TABLE_COUNT} 张表，${EXPECTED_COLUMN_COUNT} 个字段`
      await expect(page.getByText(`同步完成：${expectedCounts}`)).toBeVisible()
      await reloadTables
      await page.waitForFunction((el) => !el.isConnected, oldTreeEl!)
      await oldTreeEl!.dispose()

      await expect(page.locator('[data-testid="sync-status"]')).toHaveAttribute('data-status', 'SUCCEEDED')
      await expect(page.locator('[data-testid="sync-status-tag"]')).toHaveText('同步成功')
      await expect(page.locator('[data-testid="sync-status-detail"]')).toContainText(expectedCounts)
      await expect(page.locator('[data-testid="sync-status-truncated"]')).toHaveCount(0)

      // US-16 / PRD §2.7: manual metadata sync is system state and must not bump version or updatedAt.
      const afterSync = await getDatasource(admin, ds.id)
      expect(afterSync.version).toBe(ds.version)
      expect(afterSync.updatedAt).toBe(ds.updatedAt)

      // Schema tree: datasource -> schema -> tables / views (sorted) -> columns with mapped types.
      await expect(tree.locator('[data-test="node-datasource"]')).toContainText(ds.name)
      const schemaNode = tree.locator(`[data-test="node-schema"][data-key="schema:${schema}"]`)
      await expect(schemaNode).toContainText(schema)
      await expect(schemaNode).toContainText(String(EXPECTED_TABLE_COUNT))

      await expect(tableNodes).toHaveCount(EXPECTED_TABLE_COUNT)
      await expect(tableNodes.locator('.schema-tree__label')).toHaveText(EXPECTED_TABLE_NAMES)

      for (const name of EXPECTED_TABLE_NAMES) {
        const node = tableNode(page, schema, name)
        await expect(node).toBeVisible()
        await expect(node.locator('[data-test="view-badge"]')).toHaveCount(EXPECTED.tables[name].view ? 1 : 0)
      }

      // Expand `products` to inspect columns and their Chinese system type labels (including Chinese+space & UNKNOWN).
      await tableNode(page, schema, 'products').click()
      const productCols = EXPECTED.tables.products.columns
      const colNodes = columnNodes(page, schema, 'products')
      await expect(colNodes).toHaveCount(productCols.length)
      await expect(colNodes.locator('.schema-tree__label')).toHaveText(productCols.map((c) => c.name))
      await expect(colNodes.locator('[data-test="column-type"]')).toHaveText(
        productCols.map((c) => DATA_TYPE_LABELS[c.systemTypeByEngine?.[db] ?? c.systemType]),
      )

      // US-16: search tables by name (case-insensitive substring) and no-match feedback.
      const search = tree.locator(TREE_SEARCH)
      await search.fill('PROD')
      await expect(tableNodes).toHaveCount(1)
      await expect(tableNodes.first().locator('.schema-tree__label')).toHaveText('products')
      await search.fill('no_such_table_e2e')
      await expect(tree.locator('[data-testid="schema-tree-no-match"]')).toHaveText('没有名称包含「no_such_table_e2e」的表')
      await search.fill('')
      await expect(tableNodes).toHaveCount(EXPECTED_TABLE_COUNT)

      // Verify /tables and /columns API responses match expected.json for every table.
      const tablesRes = await admin.get(`/api/datasources/${ds.id}/tables`)
      expect(tablesRes.status(), await tablesRes.text()).toBe(200)
      expect(await tablesRes.json()).toEqual({
        items: EXPECTED_TABLE_NAMES.map((name) => ({
          schema,
          name,
          type: EXPECTED.tables[name].view ? 'VIEW' : 'TABLE',
        })),
        total: EXPECTED_TABLE_COUNT,
        truncated: false,
      })

      for (const name of EXPECTED_TABLE_NAMES) {
        const colsRes = await admin.get(
          `/api/datasources/${ds.id}/columns?schema=${encodeURIComponent(schema)}&table=${encodeURIComponent(name)}`,
        )
        expect(colsRes.status(), await colsRes.text()).toBe(200)
        const cols = (await colsRes.json()) as { name: string; ordinal: number; dataType: SystemDataType; dbType: string }[]
        const expectedCols = EXPECTED.tables[name].columns
        expect(cols, `${label}.${name}`).toHaveLength(expectedCols.length)
        expect(
          cols.map((c) => ({ name: c.name, ordinal: c.ordinal, dataType: c.dataType })),
          `${label}.${name}`,
        ).toEqual(expectedCols.map((c, i) => ({ name: c.name, ordinal: i + 1, dataType: c.systemTypeByEngine?.[db] ?? c.systemType })))
      }

      await admin.dispose()
    })

    test(`${db === 'mariadb' ? '#333' : '#149'} US-17 ${label}：表数据预览显示前 100 行、截断提示、真实数据与 JSON 列映射`, async ({ page }) => {
      const admin = await Api.admin()
      const ds = await createSampleDatasource(admin, db)
      const settled = await waitForSyncSettled(admin, ds.id)
      expect(settled.sync.status).toBe('SUCCEEDED')

      await uiLogin(page, ADMIN.username, ADMIN.password)
      await page.goto(`/datasources/${ds.id}`)
      await expect(page.locator('[data-test="preview-hint"]')).toBeVisible()

      // 1. Large fact table `sales_orders` (> 100 rows): first 100 rows + truncation notice.
      await tableNode(page, schema, 'sales_orders').click()
      await expect(page.locator('[data-testid="table-preview-title"]')).toHaveText(`${schema}.sales_orders`)
      const preview = page.locator('[data-testid="preview-table"]')
      await expect(preview).toBeVisible()
      await expect(preview.locator('[data-testid="truncated-notice"]')).toHaveText(`结果已截断，只显示前 ${PREVIEW_LIMIT} 行`)

      const salesCols = EXPECTED.tables.sales_orders.columns
      const salesHeaders = preview.locator('.el-table__header [data-testid="preview-header"]')
      await expect(salesHeaders).toHaveCount(salesCols.length)
      await expect(salesHeaders.locator('.preview-table__name')).toHaveText(salesCols.map((c) => c.name))
      await expect(salesHeaders.locator('[data-testid="preview-header-type"]')).toHaveText(
        salesCols.map((c) => DATA_TYPE_LABELS[c.systemTypeByEngine?.[db] ?? c.systemType]),
      )

      const salesRows = preview.locator('.el-table__body tbody tr')
      await expect(salesRows).toHaveCount(PREVIEW_LIMIT)
      // Unsorted preview (US-17 / #19): assert rendered values are real data without assuming row order.
      const firstRowCells = salesRows.first().locator('td')
      await expect(firstRowCells).toHaveCount(salesCols.length)
      await expect(firstRowCells.nth(0)).toHaveText(/^\d+$/)
      await expect(firstRowCells.nth(1)).toHaveText(/^\d{4}-\d{2}-\d{2}$/)

      // 2. `products` (12 rows <= 100): no truncation notice, Chinese+space column, engine-specific JSON rendering.
      await tableNode(page, schema, 'products').click()
      await expect(page.locator('[data-testid="table-preview-title"]')).toHaveText(`${schema}.products`)
      const productCols = EXPECTED.tables.products.columns
      const productHeaders = preview.locator('.el-table__header [data-testid="preview-header"]')
      await expect(productHeaders).toHaveCount(productCols.length)
      await expect(productHeaders.locator('.preview-table__name')).toHaveText(productCols.map((c) => c.name))
      await expect(productHeaders.locator('[data-testid="preview-header-type"]')).toHaveText(
        productCols.map((c) => DATA_TYPE_LABELS[c.systemTypeByEngine?.[db] ?? c.systemType]),
      )

      const productRows = preview.locator('.el-table__body tbody tr')
      await expect(productRows).toHaveCount(EXPECTED.tables.products.rows)
      await expect(preview.locator('[data-testid="truncated-notice"]')).toHaveCount(0)

      // Every product code from expected.json is rendered (order-independent).
      const renderedProductCodes = (
        await productRows.evaluateAll((trs) => trs.map((tr) => tr.querySelectorAll('td')[0]?.textContent?.trim() ?? ''))
      ).sort()
      expect(renderedProductCodes).toEqual(EXPECTED.sales_orders.by_product.map((p) => p.product_code).sort())

      const jsonIdx = productCols.findIndex((c) => c.name === 'spec_json')
      expect(jsonIdx).toBeGreaterThanOrEqual(0)
      const jsonCells = await productRows.evaluateAll(
        (trs, idx) => trs.map((tr) => tr.querySelectorAll('td')[idx]?.textContent?.trim() ?? ''),
        jsonIdx,
      )
      if (db !== 'mariadb') {
        expect(jsonCells).toEqual(Array(EXPECTED.tables.products.rows).fill('[不支持的类型]'))
      }

      // 3. `regions` (5 rows <= 100): all expected regions rendered, no truncation.
      await tableNode(page, schema, 'regions').click()
      await expect(page.locator('[data-testid="table-preview-title"]')).toHaveText(`${schema}.regions`)
      const regionRows = preview.locator('.el-table__body tbody tr')
      await expect(regionRows).toHaveCount(EXPECTED.tables.regions.rows)
      await expect(preview.locator('[data-testid="truncated-notice"]')).toHaveCount(0)
      const renderedRegions = (
        await regionRows.evaluateAll((trs) => trs.map((tr) => tr.querySelectorAll('td')[1]?.textContent?.trim() ?? ''))
      ).sort()
      expect(renderedRegions).toEqual(EXPECTED.sales_orders.by_region.map((r) => r.region).sort())

      // 4. API-level verification of QueryResult contract (limit, truncated, UNKNOWN values = null).
      const salesApiRes = await admin.get(
        `/api/datasources/${ds.id}/table-preview?schema=${encodeURIComponent(schema)}&table=sales_orders`,
      )
      expect(salesApiRes.status(), await salesApiRes.text()).toBe(200)
      const salesApi = (await salesApiRes.json()) as {
        columns: { key: string; label: string; dataType: SystemDataType }[]
        rows: unknown[][]
        rowCount: number
        truncated: boolean
        limit: number
      }
      expect(salesApi.rowCount).toBe(PREVIEW_LIMIT)
      expect(salesApi.rows).toHaveLength(PREVIEW_LIMIT)
      expect(salesApi.truncated).toBe(true)
      expect(salesApi.limit).toBe(PREVIEW_LIMIT)
      expect(salesApi.columns.map((c) => ({ name: c.label, dataType: c.dataType }))).toEqual(
        salesCols.map((c) => ({ name: c.name, dataType: c.systemTypeByEngine?.[db] ?? c.systemType })),
      )

      const productsApiRes = await admin.get(
        `/api/datasources/${ds.id}/table-preview?schema=${encodeURIComponent(schema)}&table=products`,
      )
      expect(productsApiRes.status(), await productsApiRes.text()).toBe(200)
      const productsApi = (await productsApiRes.json()) as {
        columns: { key: string; label: string; dataType: SystemDataType }[]
        rows: unknown[][]
        rowCount: number
        truncated: boolean
        limit: number
      }
      expect(productsApi.rowCount).toBe(EXPECTED.tables.products.rows)
      expect(productsApi.rows).toHaveLength(EXPECTED.tables.products.rows)
      expect(productsApi.truncated).toBe(false)
      expect(productsApi.limit).toBe(PREVIEW_LIMIT)
      const values = productsApi.rows.map((row) => row[jsonIdx])
      if (db === 'mariadb') {
        expect(productsApi.columns[jsonIdx].dataType).toBe('STRING')
        const texts = values.filter((v) => v !== null)
        expect(texts.length).toBeGreaterThan(0)
        for (const value of texts) {
          expect(typeof value).toBe('string')
          expect(JSON.parse(value as string)).toEqual(expect.any(Object))
          expect(jsonCells).toContain(value)
        }
      } else {
        expect(productsApi.columns[jsonIdx].dataType).toBe('UNKNOWN')
        expect(values.every((v) => v === null)).toBe(true)
      }

      await admin.dispose()
    })
  })
}
