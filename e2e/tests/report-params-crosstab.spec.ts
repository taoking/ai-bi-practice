// 报表 Sprint 2 验收（#564，R-21）：在页面上做出带参数的 T1 和双向交叉表 T2，保存后重新打开仍可编辑，发布后查看者按参数
// 查看并从浏览器下载 Excel；三种示例库的结果都等于直接在示例库里用 SQL 算出的值（CR-008 §3.5，PRD US-96 / US-97）。
import { expect, test, type Browser, type Page } from '@playwright/test'
import { Api, expectError, seedUser } from '../support/api'
import { uniq, type SampleDb } from '../support/env'
import { fieldId } from '../support/pivot'
import {
  buildT1InDesigner,
  createReportApi,
  readReportTable,
  selectGridCell,
  setCellAggregateInUi,
  setCellFieldInUi,
  setCellKindInUi,
  setGridTextCell,
  setLeftParentCellInUi,
  type RenderedReportTable,
  type ReportTemplateDto,
} from '../support/report'
import {
  expectedT1,
  expectedT2,
  exportReport,
  moveTemplate,
  publishReport,
  readT1,
  readT2,
  reportSample,
  reportTemplate,
  sampleSource,
  type SampleDatasets,
} from '../support/reportCases'
import {
  addParameterInUi,
  answerBox,
  bindFilterInUi,
  buildT2InDesigner,
  downloadReport,
  gridCell,
  inputOf,
  monthInput,
  openReportView,
  parameterItem,
  previewInDesigner,
  queryReport,
  saveInDesigner,
  setColumnWidthInUi,
  setNumberFormatInUi,
  setParameterValue,
  setTextPartsInUi,
} from '../support/reportDesigner'
import { SEARCH, uiLogin } from '../support/ui'
import { draftVisibility } from '../support/visibility'
import { widthInPixels, xlsxCell } from '../support/xlsx'

// A long test: a control that cannot be used is reported at once, not when the time of the whole test is up.
test.use({ actionTimeout: 15_000 })

const OTHER_DBS: readonly SampleDb[] = ['mysql', 'mariadb']

async function setup(prefix: string) {
  const admin = await Api.admin()
  const owner = await seedUser(admin, 'EDITOR', prefix)
  const viewer = await seedUser(admin, 'VIEWER', prefix)
  const ownerApi = await Api.login(owner.username, owner.password)
  const viewerApi = await Api.login(viewer.username, viewer.password)
  const { datasets } = await sampleSource(admin, ownerApi, 'pg', prefix)
  return {
    admin, owner, viewer, ownerApi, viewerApi, datasets,
    /** The same template on another database, published. */
    onDb: async (template: ReportTemplateDto, db: SampleDb): Promise<number> => {
      const target: SampleDatasets = (await sampleSource(admin, ownerApi, db, prefix)).datasets
      const report = await createReportApi(ownerApi, moveTemplate(template, datasets, target), uniq(`${prefix}${db}-`))
      await publishReport(ownerApi, report.id)
      return report.id
    },
    dispose: () => Promise.all([admin.dispose(), ownerApi.dispose(), viewerApi.dispose()]),
  }
}

async function viewerPage(browser: Browser, user: { username: string; password: string }): Promise<Page> {
  const page = await (await browser.newContext()).newPage()
  await uiLogin(page, user.username, user.password)
  return page
}

/** Everything in these columns is stored as a number, or blank where there are no orders. */
function expectNumbers(file: Awaited<ReturnType<typeof exportReport>> | Awaited<ReturnType<typeof downloadReport>>, columns: number[], fromRow: number): void {
  for (let row = fromRow; row <= file.table.rowCount; row++) {
    for (const column of columns) {
      const text = file.table.matrix[row - 1][column - 1]
      if (text === null || text === '') continue
      expect(xlsxCell(file.sheet, row, column).type, `row ${row}, column ${column}: ${text}`).toBe('number')
    }
  }
}

test.describe('报表 Sprint 2：带参数的 T1 与交叉表 T2，三库一致 (#564)', () => {
  test('#564 US-96/97 页面做出带参数的 T1：保存后重开仍可编辑，发布后查看者按参数查询、按参数栏当前值下载 Excel，取消发布后立即打不开；三库一致', async ({
    page, browser,
  }) => {
    test.setTimeout(180_000)
    const f = await setup('e2e-rp1-')
    try {
      const initial = expectedT1('华东', '2026-06')
      const changed = expectedT1('华南', '2026-05')
      const name = uniq('华东区订单明细-')

      // 1. Build it: T1 of Sprint 1, then its two fixed filters become parameters and the title shows their values.
      await uiLogin(page, f.owner.username, f.owner.password)
      await page.goto('/reports/new')
      await buildT1InDesigner(page, f.datasets.orders)
      await addParameterInUi(page, { name: '月份', type: '月份', defaultValue: '2026-06' })
      await addParameterInUi(page, {
        name: '区域', type: '单选', defaultValue: '华东', options: { dataset: f.datasets.regions, column: 'region_name' },
      })
      await bindFilterInUi(page, 0, '月份', '在该月内')
      await bindFilterInUi(page, 1, '区域', '等于')
      await setTextPartsInUi(page, 'A1', [{ parameter: '区域' }, ' ', { parameter: '月份' }, ' 订单明细'])
      const preview = await previewInDesigner(page)
      expect(readT1(await readReportTable(preview), '华东 2026-06 订单明细')).toEqual(initial)
      await inputOf(page, 'report-name-input').fill(name)
      const report = await saveInDesigner(page)

      // 2. Reopen it: nothing is lost, and it can still be edited.
      await page.reload()
      await expect(gridCell(page, 'A1')).toContainText('订单明细')
      const editors = page.locator('[data-test="parameter-editor"]')
      await expect(inputOf(editors, 'parameter-name')).toHaveCount(2)
      await expect(inputOf(editors.nth(0), 'parameter-name')).toHaveValue('月份')
      await expect(monthInput(editors.nth(0))).toHaveValue('2026-06')
      await expect(inputOf(editors.nth(1), 'parameter-name')).toHaveValue('区域')
      await expect(editors.nth(1).locator('[data-test="parameter-option-dataset"]')).toContainText(f.datasets.regions.name)
      await expect(editors.nth(1).locator('[data-test="param-select"]')).toContainText('华东')
      const filters = page.locator('[data-test="source-filter-item"]')
      await expect(filters.nth(0).locator('[data-test="source-filter-parameter"]')).toContainText('参数：月份')
      await expect(filters.nth(1).locator('[data-test="source-filter-parameter"]')).toContainText('参数：区域')
      await selectGridCell(page, 'A1')
      await inputOf(page.locator('[data-test="text-part"]').nth(3), 'text-part-literal').fill(' 明细表')

      // 3. Publishing is for the saved report: not possible before saving, and it says what becomes public.
      const setVisibility = page.locator('[data-test="set-visibility"]')
      await expect(page.locator('[data-test="publish-needs-save"]')).toBeVisible()
      await expect(setVisibility).toBeDisabled()
      await saveInDesigner(page)
      await expect(page.locator('[data-test="publish-needs-save"]')).toHaveCount(0)
      const dialog = await draftVisibility(page, page, { mode: 'SPECIFIC_USERS', add: [f.viewer.username] })
      await expect(dialog.locator('[data-test="visibility-notice"]')).toContainText(
        '发布后，可见范围内的用户都能查看和导出结果，并看到参数字段的全部取值，即使他们没有该数据源的使用授权。',
      )
      await dialog.locator('[data-test="visibility-save"]').click()
      await expect(dialog).toHaveCount(0)
      await expect(page.locator('[data-test="editor-visibility"]')).toHaveText('指定 1 人')

      // 4. A viewer finds it, sees the defaults, and gets a file for the values in the bar, not for the shown result.
      const viewer = await viewerPage(browser, f.viewer)
      await viewer.goto('/reports')
      await viewer.locator(SEARCH).fill(name)
      const rows = viewer.locator('[data-test="list-table"] .el-table__body tr')
      await expect(rows).toHaveCount(1)
      await rows.locator('[data-test="open-view"]').click()
      const body = viewer.locator('[data-test="report-body"]')
      const month = parameterItem(viewer, '月份')
      const region = parameterItem(viewer, '区域')
      await expect(monthInput(month)).toHaveValue('2026-06')
      await expect(region.locator('[data-test="param-select"]')).toContainText('华东')
      expect(readT1(await readReportTable(body), '华东 2026-06 明细表')).toEqual(initial)
      for (const action of ['edit', 'set-visibility', 'delete']) {
        await expect(viewer.locator(`[data-test="${action}"]`), `${action} is not for a viewer`).toHaveCount(0)
      }

      await setParameterValue(month, '月份', '2026-05')
      await setParameterValue(region, '单选', '华南')
      await expect(viewer.locator('[data-test="param-stale"]')).toBeVisible()
      await expect(viewer.locator('[data-test="export-differs"]')).toBeVisible()
      expect(readT1(await readReportTable(body), '华东 2026-06 明细表'), 'the page waits for 查询').toEqual(initial)
      const file = await downloadReport(viewer, [1, 2])
      expect(file.filename).toBe(`${name}.xlsx`)
      expect(file.sheet.name).toBe(name.slice(0, 31))
      expect(readT1(file.table, '华南 2026-05 明细表')).toEqual(changed)
      expectNumbers(file, [5], 3)
      expect(xlsxCell(file.sheet, 3, 3)).toMatchObject({ type: 'number', format: 'yyyy-mm-dd' })
      expect(file.footer).toHaveLength(1)

      await queryReport(viewer, report.id)
      expect(readT1(await readReportTable(body), '华南 2026-05 明细表')).toEqual(changed)
      await expect(viewer.locator('[data-test="export-differs"]')).toHaveCount(0)

      // 5. The same report on MySQL and MariaDB.
      const template = await reportTemplate(f.ownerApi, report.id)
      expect(template.parameters).toHaveLength(2)
      for (const db of OTHER_DBS) {
        const id = await f.onDb(template, db)
        const other = await openReportView(viewer, id)
        expect(readT1(await readReportTable(other), '华东 2026-06 明细表'), db).toEqual(initial)
        const [p1, p2] = template.parameters!
        const exported = await exportReport(f.viewerApi, id, { [p1.id]: '2026-05', [p2.id]: '华南' }, [1, 2])
        expect(readT1(exported.table, '华南 2026-05 明细表'), `${db} xlsx`).toEqual(changed)
        expectNumbers(exported, [5], 3)
      }

      // 6. Taken back: at once out of reach for the viewer, also on a page that is already open.
      await openReportView(viewer, report.id)
      await page.goto(`/reports/${report.id}`)
      const taken = await draftVisibility(page, page, { mode: 'UNPUBLISHED' })
      await taken.locator('[data-test="visibility-save"]').click()
      await answerBox(page, '取消发布')
      await expect(taken).toHaveCount(0)
      await expect(page.locator('[data-test="visibility"]')).toHaveText('未发布')
      await viewer.locator('[data-test="refresh"]').click()
      // The same page as for somebody who could never see it: no name, no state, no result.
      const refused = viewer.locator('[data-test="meta-error"]')
      await expect(refused).toHaveAttribute('data-error-kind', 'not-visible')
      await expect(refused).toContainText('无权查看此报表')
      await expect(refused).not.toContainText('发布')
      await expect(viewer.locator('[data-test="title"]')).toHaveCount(0)
      await expect(viewer.locator('[data-test="visibility"]')).toHaveCount(0)
      await expect(viewer.getByTestId('report-table')).toHaveCount(0)
      await expect(viewer.locator('[data-test="export"]')).toHaveCount(0)
      await expectError(await f.viewerApi.post(`/api/reports/${report.id}/export`, {}), 403, 'RESOURCE_NOT_VISIBLE')
      await viewer.goto('/reports')
      await viewer.locator(SEARCH).fill(name)
      await expect(rows).toHaveCount(0)
      await viewer.context().close()
    } finally {
      await f.dispose()
    }
  })

  test('#564 US-96/97 页面做出交叉表 T2：横向扩展、上父格、合并标题、列宽、百分比，保存后重开仍可编辑；查看与导出保留合并、列宽和格式，三库一致', async ({
    page, browser,
  }) => {
    test.setTimeout(180_000)
    const f = await setup('e2e-rp2-')
    const title = '各区域、城市分季度销售额'
    try {
      // 1. Exactly the T2 of the contract sample: 24 × 11, total 7802233.5.
      const sample = reportSample('valid/t2-crosstab').expect
      const plain = expectedT2()
      expect(plain.total.at(-1), 'SQL agrees with CR-008').toBe(String(sample.total))
      await uiLogin(page, f.owner.username, f.owner.password)
      await page.goto('/reports/new')
      await buildT2InDesigner(page, f.datasets.orders, title)
      const previewed = await readReportTable(await previewInDesigner(page))
      expect([previewed.rowCount, previewed.columnCount]).toEqual([sample.rowCount, sample.columnCount])
      expect(readT2(previewed, title)).toEqual(plain)
      await inputOf(page, 'report-name-input').fill(uniq('分季度销售额-'))
      const report = await saveInDesigner(page)

      // 2. Reopened, everything is still there and goes on being edited: a percentage column, widths, alignment.
      await page.reload()
      await expect(gridCell(page, 'A1')).toHaveAttribute('colspan', '4')
      await expect(gridCell(page, 'C4').locator('[data-test="cell-up-parent-badge"]')).toHaveText('↑ C2')
      await expect(gridCell(page, 'C4').locator('[data-test="cell-parent-badge"]')).toHaveText('← A3')
      await selectGridCell(page, 'C2')
      await expect(page.locator('[data-test="cell-expand-select"]')).toContainText('向右扩展')
      await expect(page.locator('[data-test="group-time-grain-select"]')).toContainText('季')
      await selectGridCell(page, 'D2')
      await page.locator('[data-test="insert-col-right"]').click()
      await expect(gridCell(page, 'A1'), 'the merged title keeps its size').toHaveAttribute('colspan', '4')
      await setGridTextCell(page, 'E2', '平均折扣')
      for (const coord of ['E3', 'E4', 'E5']) {
        await setCellKindInUi(page, coord, 'AGGREGATE')
        await setCellFieldInUi(page, fieldId(f.datasets.orders, 'discount'))
        await setCellAggregateInUi(page, 'AVG')
        if (coord === 'E4') await setLeftParentCellInUi(page, 'A3')
        await setNumberFormatInUi(page, 'PERCENT')
        await expect(gridCell(page, coord).locator('[data-test="cell-format-badge"]')).toHaveText('0.0%')
      }
      await setColumnWidthInUi(page, 'C2', 90)
      await setColumnWidthInUi(page, 'E2', 160)
      await saveInDesigner(page)
      await page.reload()
      await selectGridCell(page, 'C2')
      await expect(inputOf(page, 'column-width-input')).toHaveValue('90')
      await expect(gridCell(page, 'E3').locator('[data-test="cell-format-badge"]')).toHaveText('0.0%')

      // 3. A viewer reads and downloads it.
      await publishReport(f.ownerApi, report.id)
      const viewer = await viewerPage(browser, f.viewer)
      const onPage = expectedT2('percent')
      const inFile = expectedT2('stored')
      // C is repeated for the 8 quarters and keeps its width; columns without one are 120 px on the page (#567).
      const pageWidths = [120, 120, ...Array<number>(8).fill(90), 120, 160]
      const expectOnPage = async (id: number, db: string): Promise<void> => {
        const body = await openReportView(viewer, id)
        expect(readT2(await readReportTable(body), title, ['平均折扣']), db).toEqual(onPage)
        const cols = body.getByTestId('report-table').locator('col')
        expect(await cols.evaluateAll((els) => els.map((el) => (el as HTMLElement).style.width)), db)
          .toEqual(pageWidths.map((w) => `${w}px`))
        const headers = body.getByTestId('report-table').locator('tr[data-row="2"] td')
        const drawn = await headers.evaluateAll((els) => els.map((el) => el.getBoundingClientRect().width))
        for (const [i, width] of drawn.entries()) expect(Math.abs(width - pageWidths[i]), `${db}: column ${i + 1}`).toBeLessThan(2)
      }
      const expectInFile = (file: { sheet: Parameters<typeof xlsxCell>[0]; table: RenderedReportTable }, db: string): void => {
        expect(readT2(file.table, title, ['平均折扣']), `${db} xlsx`).toEqual(inFile)
        expect(file.sheet.merges, `${db}: title over the quarters`).toContain('A1:K1')
        const regionRows = Object.values(inFile.regions).filter((r) => Object.keys(r.cities).length > 1).length
        const footer = file.table.rowCount + 2
        expect(file.sheet.merges).toContain(`A${footer}:L${footer}`)
        expect(file.sheet.merges, `${db}: title, regions and query time`).toHaveLength(2 + regionRows)
        for (let row = 3; row <= file.table.rowCount; row++) {
          const percent = xlsxCell(file.sheet, row, 12)
          expect(percent, `${db}: discount in row ${row}`).toMatchObject({ type: 'number', format: '0.0%' })
        }
        for (let column = 1; column <= 12; column++) {
          // Columns without a width are 14 characters wide in the file.
          const configured = column >= 3 && column <= 10 ? 90 : column === 12 ? 160 : 14 * 7
          expect(Math.abs(widthInPixels(file.sheet, column) - configured), `${db}: width of column ${column}`).toBeLessThan(1)
        }
      }
      await expectOnPage(report.id, 'pg')
      const file = await downloadReport(viewer, [1, 2])
      expectInFile(file, 'pg')
      expectNumbers(file, [3, 4, 5, 6, 7, 8, 9, 10, 11, 12], 3)

      const template = await reportTemplate(f.ownerApi, report.id)
      for (const db of OTHER_DBS) {
        const id = await f.onDb(template, db)
        await expectOnPage(id, db)
        const exported = await exportReport(f.viewerApi, id, undefined, [1, 2])
        expectInFile(exported, db)
        expectNumbers(exported, [3, 4, 5, 6, 7, 8, 9, 10, 11, 12], 3)
      }
      await viewer.context().close()
    } finally {
      await f.dispose()
    }
  })
})
