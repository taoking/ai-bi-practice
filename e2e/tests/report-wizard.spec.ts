import { expect, test, type Page } from '@playwright/test'
import type { DatasetDto } from '../support/chart'
import { uniq } from '../support/env'
import { fieldId } from '../support/pivot'
import {
  assertT1ReportTable, createReportApi, prepareT1, readReportTable, selectGridCell, setGridTextCell, T1_HEADERS, T1_TITLE,
} from '../support/report'
import { expectedT2, readT2 } from '../support/reportCases'
import {
  answerBox, formulaInput, gridCell, inputOf, openReportView, previewInDesigner, saveInDesigner, selectRange, typeFormulaInUi,
} from '../support/reportDesigner'
import { reportAuthor } from '../support/reportFormulas'
import { uiLogin } from '../support/ui'

test.use({ actionTimeout: 10_000 })

async function wizard(page: Page, ds: DatasetDto, cross: boolean) {
  await page.goto('/reports/new')
  const title = cross ? '各区域季度销售' : T1_TITLE
  if (cross) {
    for (const row of [8, 7, 6]) {
      await selectGridCell(page, 'A' + row)
      await page.locator('[data-test="delete-row"]').click()
    }
    for (const col of ['F', 'E']) {
      await selectGridCell(page, col + '1')
      await page.locator('[data-test="delete-col"]').click()
    }
  } else await prepareT1(page, ds)
  await setGridTextCell(page, 'A1', title)
  await selectRange(page, 'A1', cross ? 'D1' : 'E1')
  await page.locator('[data-test="merge-cells"]').click()
  await selectGridCell(page, 'A2')
  await page.locator(cross ? '[data-test="wizard-cross"]' : '[data-test="wizard-group"]').click()
  const dialog = page.getByRole('dialog')
  const item = (label: string) => dialog.getByLabel(label, { exact: true })
  const choose = (label: string, column: string) => item(label).selectOption(String(fieldId(ds, column)))
  const add = (label: string) => dialog.getByRole('button', { name: '添加' + label }).click()
  if (cross) {
    await dialog.locator('[data-test="wizard-dataset"] input').fill(ds.name)
    await page.getByRole('option', { name: ds.name, exact: true }).click()
    await choose('行分组1', 'region')
    await item('行标题1').fill('区域')
    await add('行分组')
    await choose('行分组2', 'city')
    await item('行标题2').fill('城市')
    await choose('列分组1', 'order_date')
    await item('列分组粒度1').selectOption('QUARTER')
    await choose('字段1', 'amount')
    await item('汇总1').selectOption('SUM')
  } else {
    await choose('行分组1', 'city')
    await item('行标题1').fill(T1_HEADERS[0])
    await choose('排序字段1', 'order_date')
    await add('排序')
    await choose('排序字段2', 'order_id')
    for (const [i, field] of ['order_id', 'order_date', 'customer_name', 'amount'].entries()) {
      if (i >= 2) await add('列')
      await choose('字段' + (i + 1), field)
      await item('标题' + (i + 1)).fill(T1_HEADERS[i + 1])
    }
    await item('汇总3').selectOption('COUNT_DISTINCT')
    await item('汇总4').selectOption('SUM')
  }
  await dialog.locator('[data-test="wizard-insert"]').click()
  await expect(dialog).toBeHidden()
  await page.locator('[data-test="undo"]').click()
  await expect(gridCell(page, 'A2')).toHaveText('')
  await expect(gridCell(page, 'A1')).toContainText(title)
  await page.locator('[data-test="redo"]').click()
  await expect(gridCell(page, 'A2')).toContainText(cross ? '区域' : '城市')
  await inputOf(page, 'report-name-input').fill(uniq('向导-'))
  const preview = await readReportTable(await previewInDesigner(page))
  if (cross) expect(readT2(preview, title)).toEqual(expectedT2())
  else assertT1ReportTable(preview, 'T1')
  const saved = await saveInDesigner(page)
  expect(await readReportTable(await openReportView(page, saved.id))).toEqual(preview)
}

for (const db of ['pg', 'mysql', 'mariadb'] as const) {
  test(`#618 #614 US-96 ${db} 从空白用向导搭 T1 和 T2，整块撤销、重做、预览、保存和查看`, async ({ page }) => {
    const f = await reportAuthor('e2e-wiz-')
    try {
      await uiLogin(page, f.user.username, f.user.password)
      const { orders } = await f.source(db)
      await wizard(page, orders, false)
      await wizard(page, orders, true)
    } finally {
      await f.dispose()
    }
  })
}

test('#618 #604 #613 公式编辑时焦点回到表格，Esc 取消，粘贴提示、引用和撤销重做', async ({ page }) => {
  const f = await reportAuthor('e2e-copy-')
  try {
    await uiLogin(page, f.user.username, f.user.password)
    const report = await createReportApi(f.api, {
      templateVersion: 1, rowCount: 3, columnCount: 4, sources: [],
      cells: [
        { id: 'c-1', row: 1, column: 1, content: { type: 'FORMULA', expression: '11' } },
        { id: 'c-2', row: 1, column: 3, content: { type: 'FORMULA', expression: '{c-1}*2' } },
      ],
    })
    await page.goto(`/reports/${report.id}/edit`)
    const grid = page.locator('[data-test="grid-table-container"]')
    await selectGridCell(page, 'C1')
    const input = formulaInput(page)
    await expect(input).toHaveValue('A1*2')
    await input.fill('A1*5')
    await grid.focus()
    for (const key of ['ArrowDown', 'Backspace', 'Delete']) await page.keyboard.press(key)
    await expect(input).toHaveValue('A1*5')
    await expect(gridCell(page, 'C1')).toContainText('=A1*2')
    await page.keyboard.press('Escape')
    await expect(input).toHaveValue('A1*2')
    const copy = async () => {
      await selectGridCell(page, 'C1')
      await grid.press('ControlOrMeta+c')
    }
    const paste = async () => {
      await selectGridCell(page, 'D1')
      await grid.press('ControlOrMeta+v')
    }
    await copy()
    await paste()
    expect(await answerBox(page, '确定粘贴')).toContain('1 个公式仍引用原来的格子')
    const target = gridCell(page, 'D1')
    await expect(target).toContainText('=A1*2')
    await grid.press('ControlOrMeta+z')
    await expect(target).toHaveText('')
    await grid.press('ControlOrMeta+Shift+z')
    await expect(target).toContainText('=A1*2')
    await grid.press('ControlOrMeta+z')

    // Reuse c-1 at B1. Undo/redo crosses a state in which neither referenced cell exists.
    await selectRange(page, 'A1', 'C1')
    await grid.press('Delete')
    await answerBox(page, '确定清空')
    await typeFormulaInUi(page, 'B1', '22')
    await typeFormulaInUi(page, 'C1', 'B1*2')
    for (const [action, before, after] of [['undo', 'B1', 'A1'], ['redo', 'A1', 'B1']]) {
      await expect(gridCell(page, 'C1')).toContainText('=' + before + '*2')
      await copy()
      for (let i = 0; i < 5; i++) await page.locator(`[data-test="${action}"]`).click()
      await expect(gridCell(page, 'C1')).toContainText('=' + after + '*2')
      await paste()
      const warning = page.getByText('复制的格子引用的内容已被替换，请重新复制')
      await expect(warning).toBeVisible()
      await expect(target).toHaveText('')
      await expect(warning).toBeHidden()
    }
  } finally {
    await f.dispose()
  }
})
