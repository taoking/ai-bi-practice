// 图表编辑器在最小宽度 1280px 下的布局（PRD §2.12，#472）：用真实浏览器量尺寸，单元测试的 jsdom 不做布局。
import { expect, test, type Locator, type Page } from '@playwright/test'
import { Api } from '../support/api'
import {
  buildRegionAmountBarSpec, createSyncedSampleDatasource, createTableDatasetApi, waitForChartReady, type DatasetDto,
} from '../support/chart'
import { ADMIN } from '../support/env'
import { createChartApi, pivotSpec } from '../support/pivot'
import { uiLogin } from '../support/ui'

const MIN_PREVIEW_WIDTH = 400

/** A detail table of every field: as wide a table as the dataset has. */
const detailSpec = (dataset: DatasetDto) => ({
  specVersion: 1, datasetId: dataset.id, chartType: 'TABLE', mode: 'DETAIL',
  columns: dataset.fields.filter((f) => !f.hidden).map((f) => ({ fieldId: f.id })),
  filters: [], sorts: [],
})

interface Box { left: number; right: number; top: number; bottom: number }

async function boxOf(locator: Locator): Promise<Box> {
  const box = await locator.boundingBox()
  expect(box, `${locator} is laid out`).not.toBeNull()
  return { left: box!.x, right: box!.x + box!.width, top: box!.y, bottom: box!.y + box!.height }
}

/** Every part of the pagination, not only its own box: the parts are what used to stick out. */
async function expectPaginationInside(page: Page, context: string): Promise<void> {
  const preview = await boxOf(page.locator('[data-test="editor-preview"]'))
  const pagination = page.getByTestId('table-pagination')
  const parts = [pagination, ...await pagination.locator('> *, .el-pager > *').all()]
  expect(parts.length, `${context}：分页控件的组成部分`).toBeGreaterThan(4)
  for (const part of parts) {
    const box = await boxOf(part)
    const where = `${context}：${await part.getAttribute('class')} ${JSON.stringify(box)}，预览框 ${JSON.stringify(preview)}`
    expect(box.left, where).toBeGreaterThanOrEqual(preview.left)
    expect(box.right, where).toBeLessThanOrEqual(preview.right)
    expect(box.top, where).toBeGreaterThanOrEqual(preview.top)
    expect(box.bottom, where).toBeLessThanOrEqual(preview.bottom)
  }
}

test('#472 PRD §2.12 窗口 1280×800 时，编辑器的预览框不小于 400px，分页控件在预览框内，配置区紧贴预览下方，各区域不重叠，页面没有横向滚动', async ({ page }) => {
  await page.setViewportSize({ width: 1280, height: 800 })
  const admin = await Api.admin()
  const ds = await createSyncedSampleDatasource(admin, 'pg', 'e2e-layout-')
  const dataset = await createTableDatasetApi(admin, ds.id, ds.schema, 'sales_orders')
  const charts = [
    { name: '明细表', spec: detailSpec(dataset), paged: true },
    { name: '透视表', spec: pivotSpec(dataset, 'region_city_channel'), paged: true },
    { name: '柱状图', spec: buildRegionAmountBarSpec(dataset), paged: false },
  ]

  await uiLogin(page, ADMIN.username, ADMIN.password)
  for (const { name, spec, paged } of charts) {
    const chart = await createChartApi(admin, `e2e-layout-${name}-`, spec)
    await page.goto(`/charts/${chart.id}/edit`)
    await waitForChartReady(page)

    const preview = page.locator('[data-test="editor-preview"]')
    const areas = {
      字段区: await boxOf(page.locator('[data-test="field-zone"]')),
      预览框: await boxOf(preview),
      配置区: await boxOf(page.locator('[data-test="config-panel"]')),
    }
    expect(areas.预览框.right - areas.预览框.left, `${name}：预览框宽度`).toBeGreaterThanOrEqual(MIN_PREVIEW_WIDTH)
    const entries = Object.entries(areas)
    entries.forEach(([a, x], i) => entries.slice(i + 1).forEach(([b, y]) => {
      const apart = x.right <= y.left || y.right <= x.left || x.bottom <= y.top || y.bottom <= x.top
      expect(apart, `${name}：${a}和${b}不重叠 ${JSON.stringify([x, y])}`).toBe(true)
    }))
    // Right below the preview, however tall the field zone is: the chart types stay on the first screen.
    const gap = Math.round(areas.配置区.top - areas.预览框.bottom)
    expect(gap, `${name}：配置区和预览框的间距`).toBeGreaterThanOrEqual(0)
    expect(gap, `${name}：配置区和预览框的间距`).toBeLessThanOrEqual(16)
    // The page scrolls inside `el-main`, so the document alone would not show it.
    const overflow = await page.evaluate(() =>
      [document.documentElement, document.querySelector('.el-main')!].map((el) => el.scrollWidth - el.clientWidth))
    expect(overflow, `${name}：横向滚动`).toEqual([0, 0])

    if (!paged) continue
    await expectPaginationInside(page, name)
    // The pagination must fit by itself, not because this preview happens to be wide enough.
    await preview.evaluate((el) => { (el as HTMLElement).style.width = '180px' })
    await expectPaginationInside(page, `${name}，预览框缩到 180px`)
  }
  await admin.dispose()
})
