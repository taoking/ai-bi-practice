import { expect, test, type Page } from '@playwright/test'
import { Api, seedUser, type ErrorBody } from '../support/api'
import {
  createRegionAmountBarChartApi, createSqlDatasetApi, createSyncedSampleDatasource,
  createTableDatasetApi, sampleTableSqlRef, setSqlEditorValue,
} from '../support/chart'
import { browserJson, createDashboardApi, DASHBOARDS, regionFilter, waitForResponse, type DashboardDto } from '../support/dashboard'
import { ADMIN } from '../support/env'
import { SEARCH, uiLogin } from '../support/ui'

async function followDashboardReference(page: Page, dashboard: DashboardDto, confirmDiscardSql = false) {
  const dialog = page.locator('[data-test="references-dialog"]')
  await expect(dialog).toBeVisible()
  await expect(dialog.locator('[data-test="references-total"]')).toHaveText('共 1 项引用：')
  await expect(dialog.locator('[data-test="reference-type"]')).toHaveText(['仪表盘'])
  const reference = dialog.locator('[data-test="reference-link"]')
  await expect(reference).toHaveText([dashboard.name])
  await reference.click()
  if (confirmDiscardSql) {
    const confirm = page.getByRole('dialog').filter({ hasText: '有未保存的修改' })
    await confirm.getByRole('button', { name: '离开' }).click()
  }
  await expect(dialog).toBeHidden()
  await expect(page).toHaveURL(new RegExp(`/dashboards/${dashboard.id}$`))
  await expect(page.locator('[data-test="dashboard-view"] [data-test="title"]')).toHaveText(dashboard.name)
}

async function rejectDelete(page: Page, resource: 'charts' | 'datasets', id: number, name: string) {
  await page.goto(`/${resource}`)
  await page.locator(SEARCH).fill(name)
  await page.locator(`[data-test="actions-${id}"] [data-test="delete"]`).click()
  const deleting = waitForResponse(page, 'DELETE', `/api/${resource}/${id}`)
  await page.getByRole('dialog').getByRole('button', { name: '删除', exact: true }).click()
  const body = await browserJson<ErrorBody>(deleting, 409)
  expect(body.code).toBe('RESOURCE_IN_USE')
  expect(body.requestId).toBeTruthy()
  return body
}

test('#190 US-72 图表被仪表盘布局引用时不能删除，弹窗可跳转，移除引用后可删', async ({ page }) => {
  const admin = await Api.admin()
  try {
    const ds = await createSyncedSampleDatasource(admin, 'pg', 'e2e-dash-ref-')
    const dataset = await createTableDatasetApi(admin, ds.id, ds.schema, 'sales_orders')
    const chart = await createRegionAmountBarChartApi(admin, dataset)
    const dashboard = await createDashboardApi(admin, [{ chartId: chart.id, x: 0, y: 0, w: 6, h: 4 }], [])
    await uiLogin(page, ADMIN.username, ADMIN.password)
    const error = await rejectDelete(page, 'charts', chart.id, chart.name)
    expect(error.details).toMatchObject({
      total: 1, references: [{ type: 'DASHBOARD', id: dashboard.id, name: dashboard.name, ownerId: dashboard.ownerId }],
    })
    await followDashboardReference(page, dashboard)

    await page.locator('[data-test="enter-edit"]').click()
    await page.locator(`[data-test="card-remove-${chart.id}"]`).click()
    const saved = waitForResponse(page, 'PUT', `${DASHBOARDS}/${dashboard.id}`)
    await page.locator('[data-test="save-dashboard"]').click()
    expect(await browserJson<DashboardDto>(saved, 200)).toMatchObject({ layout: [], charts: [] })
    expect((await admin.get(`/api/charts/${chart.id}`)).status()).toBe(200)
    expect((await admin.delete(`/api/charts/${chart.id}`)).status()).toBe(204)
  } finally {
    await admin.dispose()
  }
})

test('#190 US-33 / US-72 仪表盘筛选引用的数据集与 SQL 字段受保护，两个弹窗均可跳转', async ({ page }) => {
  const admin = await Api.admin()
  try {
    const ds = await createSyncedSampleDatasource(admin, 'pg', 'e2e-dash-ref-')
    const sales = sampleTableSqlRef('pg', 'sales_orders')
    const dataset = await createSqlDatasetApi(admin, ds.id, `SELECT region, amount FROM ${sales}`)
    const filter = regionFilter(dataset)
    // No chart uses this SQL dataset, so the only reference is the dashboard filter.
    const dashboard = await createDashboardApi(admin, [], [filter])
    const details = {
      total: 1, references: [{ type: 'DASHBOARD', id: dashboard.id, name: dashboard.name, ownerId: dashboard.ownerId }],
    }
    await uiLogin(page, ADMIN.username, ADMIN.password)
    const error = await rejectDelete(page, 'datasets', dataset.id, dataset.name)
    expect(error.details).toMatchObject(details)
    await followDashboardReference(page, dashboard)

    await page.goto(`/datasets/${dataset.id}`)
    await page.getByRole('tab', { name: 'SQL' }).click()
    await setSqlEditorValue(page, `SELECT amount FROM ${sales}`)
    const update = waitForResponse(page, 'PUT', `/api/datasets/${dataset.id}/sql`)
    await page.locator('[data-test="sql-save"]').click()
    const conflict = await browserJson<ErrorBody>(update, 422)
    expect(conflict.code).toBe('DATASET_FIELD_IN_USE')
    expect(conflict.details).toMatchObject({ ...details, fields: [{ fieldId: filter.fieldId, columnName: 'region' }] })
    await expect(page.locator('[data-test="references-dialog"] [data-test="affected-field"]')).toHaveText(['region'])
    await followDashboardReference(page, dashboard, true)
    const persisted = await admin.get(`/api/datasets/${dataset.id}`)
    expect(persisted.status()).toBe(200)
    expect(await persisted.json()).toMatchObject({ id: dataset.id, version: dataset.version, sql: dataset.sql })
  } finally {
    await admin.dispose()
  }
})

test('#190 US-72 只拥有仪表盘的用户删除失败，弹窗列出仪表盘并跳转', async ({ page }) => {
  const admin = await Api.admin()
  let editor: Api | undefined
  try {
    const owner = await seedUser(admin, 'EDITOR', 'e2e-dash-ref-')
    editor = await Api.login(owner.username, owner.password)
    const dashboard = await createDashboardApi(editor, [], [])
    await uiLogin(page, ADMIN.username, ADMIN.password)
    await page.goto('/users')
    await page.locator(SEARCH).fill(owner.username)
    await page.locator(`[data-test="actions-${owner.username}"] [data-test="delete"]`).click()
    const deleting = waitForResponse(page, 'DELETE', `/api/users/${owner.id}`)
    await page.getByRole('dialog').getByRole('button', { name: '删除', exact: true }).click()
    const body = await browserJson<ErrorBody>(deleting, 409)
    expect(body.code).toBe('RESOURCE_IN_USE')
    expect(body.details).toMatchObject({
      total: 1, references: [{ type: 'DASHBOARD', id: dashboard.id, name: dashboard.name, ownerId: owner.id }],
    })
    await followDashboardReference(page, dashboard)
    expect(await admin.getUser(owner.id)).toMatchObject({
      username: owner.username, displayName: owner.displayName, role: 'EDITOR', enabled: true, version: owner.version,
    })
  } finally {
    await editor?.dispose()
    await admin.dispose()
  }
})
