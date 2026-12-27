// 报表 Sprint 3 验收（#594，R-38）：在页面上从空白做出 T3（三个来源、环比、占比）和 T4（一页月报，环比、累计、占比），
// 增删行列后引用和数字不变，导出后仍是数字；三种示例库都等于直接用 SQL 算出的值（CR-008 §3.5，PRD US-96 / US-97）。
// T3 在 MariaDB 上搭建，T4 在 MySQL 上搭建，再用保存下来的模板换到另外两种数据库；PostgreSQL 上的页面操作见 report-formulas.spec.ts。
import { expect, test } from '@playwright/test'
import { Api, seedUser } from '../support/api'
import { uniq, type SampleDb } from '../support/env'
import { createReportApi, readReportTable, selectGridCell, type ReportTemplateDto } from '../support/report'
import {
  exportReport,
  moveTemplate,
  publishReport,
  renderReport,
  reportSample,
  reportTemplate,
  resultTable,
  type SampleDatasets,
} from '../support/reportCases'
import {
  buildT3InDesigner,
  buildT4InDesigner,
  downloadReport,
  formulaInput,
  gridCell,
  inputOf,
  openReportView,
  parameterItem,
  previewInDesigner,
  queryReport,
  saveInDesigner,
  setNumberFormatInUi,
  setParameterValue,
} from '../support/reportDesigner'
import { expectedT3, expectedT4, readT3, readT4, reportAuthor, withoutBlank } from '../support/reportFormulas'
import { uiLogin } from '../support/ui'
import { xlsxCell, type ExportedReport } from '../support/xlsx'

test.use({ actionTimeout: 15_000 })

/** All of these places hold numbers, those with a value at least; `blank`: how many have none. */
function expectNumbers(file: ExportedReport, rows: number[], columns: number[], format: string, blank = 0): void {
  const cells = rows.flatMap((row) => columns.map((column) => xlsxCell(file.sheet, row, column)))
  expect(cells.filter((c) => c.type !== 'number' && c.type !== 'blank'), 'neither texts nor formulas').toEqual([])
  expect(cells.filter((c) => c.type === 'blank'), 'cells without a value').toHaveLength(blank)
  for (const c of cells) if (c.type === 'number') expect(c.format).toBe(format)
}

const range = (from: number, to: number) => Array.from({ length: to - from + 1 }, (_, i) => from + i)

const formulas = (t: ReportTemplateDto) =>
  Object.fromEntries(t.cells.flatMap((c) => (c.content.type === 'FORMULA' ? [[c.id, c.content.expression]] : [])))

test.describe('报表 Sprint 3：页面做出 T3、T4，三库一致 (#594)', () => {
  test('#594 US-96/97 MariaDB 上从空白做出 T3：三个来源关联到区域，环比、占比；增删行列后公式仍指向原来的格子、数字不变；查看者按月份查询并下载，环比、占比是数字；三库一致', async ({
    page, browser,
  }) => {
    test.setTimeout(180_000)
    const f = await reportAuthor('e2e-t3-')
    const viewer = await seedUser(f.admin, 'VIEWER', 'e2e-t3-')
    const viewerApi = await Api.login(viewer.username, viewer.password)
    const title = '区域经营对比'
    try {
      const sample = reportSample('valid/t3-multi-source').expect as { cells: Record<string, number>; rowCount: number }
      const june = expectedT3('2026-06', 'percent')
      expect(june.total.slice(1, 3), 'SQL agrees with CR-008').toEqual([sample.cells.C4, sample.cells.D4].map(String))
      expect(june.regions['华东'], 'SQL agrees with CR-008 §2').toEqual(['王 经理', '103974.7', '80159.9', '29.7%', '31.1%', '12'])

      const datasets = await f.source('mariadb')
      await uiLogin(page, f.user.username, f.user.password)
      await page.goto('/reports/new')
      await buildT3InDesigner(page, datasets, title, '2026-06')
      for (const coord of ['E3', 'F3', 'E4']) {
        await selectGridCell(page, coord)
        await setNumberFormatInUi(page, 'PERCENT')
      }
      expect(readT3(await readReportTable(await previewInDesigner(page)), title)).toEqual(june)
      await expect(page.locator('[data-test="preview-notice"]')).toHaveCount(0)
      await inputOf(page, 'report-name-input').fill(uniq('区域经营对比-'))
      const report = await saveInDesigner(page)
      const built = await reportTemplate(f.api, report.id)
      expect(Object.keys(formulas(built))).toHaveLength(3)

      // A new column before C and a new row before the regions: other places, the same cells.
      const expectFormulas = async (shown: Record<string, string>): Promise<void> => {
        for (const [coord, text] of Object.entries(shown)) {
          await selectGridCell(page, coord)
          await expect(formulaInput(page), coord).toHaveValue(text)
        }
      }
      await expectFormulas({ E3: 'C3 / D3 - 1', F3: 'C3 / C4', E4: 'C4 / D4 - 1' })
      await selectGridCell(page, 'C3')
      await page.locator('[data-test="insert-col-left"]').click()
      await page.locator('[data-test="insert-row-above"]').click()
      await expect(page.locator('[data-test="grid-dimensions"]')).toHaveText('5 行 × 8 列')
      const moved = { F4: 'D4 / E4 - 1', G4: 'D4 / D5', F5: 'D5 / E5 - 1' }
      await expectFormulas(moved)
      expect(readT3(withoutBlank(await readReportTable(await previewInDesigner(page)), 3, 3), title)).toEqual(june)
      await saveInDesigner(page)
      expect(formulas(await reportTemplate(f.api, report.id)), 'stored by the cell, not by its place').toEqual(formulas(built))
      await page.reload()
      await expect(gridCell(page, 'F4')).toContainText('D4 / E4 - 1')
      await expectFormulas(moved)
      await selectGridCell(page, 'C3')
      await page.locator('[data-test="delete-col"]').click()
      await selectGridCell(page, 'C3')
      await page.locator('[data-test="delete-row"]').click()
      await expectFormulas({ E3: 'C3 / D3 - 1', F3: 'C3 / C4', E4: 'C4 / D4 - 1' })
      expect(readT3(await readReportTable(await previewInDesigner(page)), title)).toEqual(june)
      await saveInDesigner(page)
      expect(await reportTemplate(f.api, report.id)).toEqual(built)

      // One parameter for both sources, a month apart.
      await publishReport(f.api, report.id)
      const viewerPage = await (await browser.newContext()).newPage()
      await uiLogin(viewerPage, viewer.username, viewer.password)
      const body = await openReportView(viewerPage, report.id)
      expect(readT3(await readReportTable(body), title)).toEqual(june)
      await setParameterValue(parameterItem(viewerPage, '月份'), '月份', '2026-03')
      await queryReport(viewerPage, report.id)
      expect(readT3(await readReportTable(body), title)).toEqual(expectedT3('2026-03', 'percent'))
      const march = expectedT3('2026-03')
      expect(march).not.toEqual(expectedT3('2026-06'))
      const expectFile = (file: ExportedReport, db: string): void => {
        expect(readT3(file.table, title), `${db} xlsx`).toEqual(march)
        expect(file.table.rowCount).toBe(sample.rowCount)
        expectNumbers(file, range(3, 8), [5], '0.0%')
        expectNumbers(file, range(3, 7), [6], '0.0%')
        expectNumbers(file, range(3, 8), [3, 4, 7], 'General')
        expect(file.footer, 'nothing to be told').toHaveLength(1)
      }
      expectFile(await downloadReport(viewerPage, [1, 2]), 'mariadb')
      await viewerPage.context().close()

      const month = built.parameters![0].id
      for (const db of ['pg', 'mysql'] satisfies SampleDb[]) {
        const target: SampleDatasets = await f.source(db)
        const other = await createReportApi(f.api, moveTemplate(built, datasets, target), uniq(`区域经营对比-${db}-`))
        await publishReport(f.api, other.id)
        const result = await renderReport(viewerApi, other.id)
        expect(readT3(resultTable(result), title), db).toEqual(expectedT3('2026-06'))
        expect(result.notices).toEqual([])
        expectFile(await exportReport(viewerApi, other.id, { [month]: '2026-03' }, [1, 2]), db)
      }
    } finally {
      await Promise.all([f.dispose(), viewerApi.dispose()])
    }
  })

  test('#594 US-96/97 MySQL 上从空白做出 T4：两个指标、月度趋势带环比和累计、并排的品类占比、制表人；插入行列后数字不变；首月环比为空，导出后都是数字；三库一致', async ({
    page,
  }) => {
    test.setTimeout(180_000)
    const f = await reportAuthor('e2e-t4-')
    try {
      const sample = reportSample('valid/t4-monthly-page').expect as { cells: Record<string, number>; rowCount: number; columnCount: number }
      const plain = expectedT4(2026)
      expect([plain.amount, plain.orders], 'SQL agrees with CR-008').toEqual([sample.cells.B1, sample.cells.E1].map(String))
      const onPage = expectedT4(2026, 'percent')
      const datasets = await f.source('mysql')
      await uiLogin(page, f.user.username, f.user.password)
      await page.goto('/reports/new')
      await buildT4InDesigner(page, datasets.orders, 2026)
      for (const coord of ['C3', 'H3']) {
        await selectGridCell(page, coord)
        await setNumberFormatInUi(page, 'PERCENT')
      }
      const table = await readReportTable(await previewInDesigner(page))
      expect([table.rowCount, table.columnCount]).toEqual([sample.rowCount, sample.columnCount])
      expect(readT4(table)).toEqual(onPage)
      expect(onPage.months[0][2], 'nothing before the first month').toBe('')

      // Below the figures at the top and between the two blocks.
      await selectGridCell(page, 'B2')
      await page.locator('[data-test="insert-row-above"]').click()
      await page.locator('[data-test="insert-col-left"]').click()
      for (const [coord, text] of [['D4', 'C4 / PREV_PERIOD(C4) - 1'], ['E4', 'RUNNING(C4)'], ['I4', 'H4 / C1']] as const) {
        await selectGridCell(page, coord)
        await expect(formulaInput(page), coord).toHaveValue(text)
      }
      expect(readT4(withoutBlank(await readReportTable(await previewInDesigner(page)), 2, 2))).toEqual(onPage)
      for (const [coord, button] of [['B2', 'delete-row'], ['B2', 'delete-col']] as const) {
        await selectGridCell(page, coord)
        await page.locator(`[data-test="${button}"]`).click()
      }
      await inputOf(page, 'report-name-input').fill(uniq('经营月报-'))
      const report = await saveInDesigner(page)
      const built = await reportTemplate(f.api, report.id)
      expect(readT4(await readReportTable(await openReportView(page, report.id)))).toEqual(onPage)

      const expectFile = (file: ExportedReport, expected: typeof plain, db: string): void => {
        expect(readT4(file.table), `${db} xlsx`).toEqual(expected)
        const months = expected.months.length
        expectNumbers(file, range(3, 2 + months), [3], '0.0%', 1)
        expectNumbers(file, range(3, 2 + months), [2, 4], 'General')
        expectNumbers(file, range(3, 2 + Object.keys(expected.categories).length), [8], '0.0%')
      }
      expectFile(await downloadReport(page, [1, 2]), plain, 'mysql')

      // A whole year has 12 months next to 6 categories: the blocks end in different rows.
      const lastYear = expectedT4(2025)
      expect([lastYear.months.length, Object.keys(lastYear.categories).length]).toEqual([12, 6])
      const template2025 = structuredClone(built)
      template2025.sources[0].filters![0].values = ['2025-01-01', '2025-12-31']
      for (const db of ['pg', 'mariadb', 'mysql'] satisfies SampleDb[]) {
        const target: SampleDatasets = db === 'mysql' ? datasets : await f.source(db)
        for (const [template, expected] of [[built, plain], [template2025, lastYear]] as const) {
          const other = await createReportApi(f.api, moveTemplate(template, datasets, target), uniq(`经营月报-${db}-`))
          expect(readT4(resultTable(await renderReport(f.api, other.id))), db).toEqual(expected)
          expectFile(await exportReport(f.api, other.id, undefined, [1, 2]), expected, db)
        }
      }
    } finally {
      await f.dispose()
    }
  })
})
