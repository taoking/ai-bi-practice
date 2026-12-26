// Report pages driven by hand (#564): parameters, a crosstab, merging, widths and number formats in the designer, and
// publishing, querying and downloading. Builds on the helpers of Sprint 1 in `report.ts`.
import { readFile } from 'node:fs/promises'
import { expect, type Locator, type Page, type Response } from '@playwright/test'
import type { DatasetDto } from './chart'
import { fieldId } from './pivot'
import {
  addReportSourceInUi,
  pickVisibleOption,
  selectGridCell,
  setCellAggregateInUi,
  setCellFieldInUi,
  setCellKindInUi,
  setGridTextCell,
  setLeftParentCellInUi,
  type ReportDto,
} from './report'
import { readExport, type ExportedReport } from './xlsx'

/** Element Plus puts `data-test` on the input or on its wrapper. */
export function inputOf(scope: Page | Locator, test: string): Locator {
  return scope.locator(`input[data-test="${test}"], [data-test="${test}"] input`)
}

/** Picks an option of an el-select by its exact label. */
export async function pick(scope: Page | Locator, test: string, label: string): Promise<void> {
  const select = scope.locator(`[data-test="${test}"]`)
  await select.click()
  const page = 'page' in scope ? scope.page() : scope
  await pickVisibleOption(page, page.getByRole('option', { name: label, exact: true }).filter({ visible: true }))
}

export function gridCell(page: Page, coord: string): Locator {
  return page.locator(`[data-testid="report-design-table"] td[data-coord="${coord}"]`)
}

/** Selects the cells from one corner to the other. */
export async function selectRange(page: Page, from: string, to: string): Promise<void> {
  await gridCell(page, from).click()
  await gridCell(page, to).click({ modifiers: ['Shift'] })
}

/** The button of an `ElMessageBox`; returns what the box asked. */
export async function answerBox(page: Page, button: string): Promise<string> {
  const box = page.locator('.el-message-box:visible')
  const text = await box.innerText()
  await box.getByRole('button', { name: button, exact: true }).click()
  await expect(box).toBeHidden()
  return text
}

// ---------- Designer ----------

export interface NewParameter {
  name: string
  type: '月份' | '单选'
  defaultValue: string
  /** Dataset and field the values to choose from are taken from. */
  options?: { dataset: DatasetDto; column: string }
}

/** Adds a required parameter with a fixed default value. */
export async function addParameterInUi(page: Page, param: NewParameter): Promise<void> {
  const editors = page.locator('[data-test="parameter-editor"]')
  const count = await editors.count()
  await page.locator('[data-test="add-parameter"]').click()
  await expect(editors).toHaveCount(count + 1)
  const editor = editors.nth(count)
  await inputOf(editor, 'parameter-name').fill(param.name)
  await inputOf(editor, 'parameter-name').blur()
  await pick(editor, 'parameter-type', param.type)
  await editor.locator('[data-test="parameter-required"]').click()
  await expect(editor.getByRole('switch')).toBeChecked()
  if (param.options) {
    const { dataset, column } = param.options
    await pick(editor, 'parameter-option-mode', '数据集字段的取值')
    const select = editor.locator('[data-test="parameter-option-dataset"]')
    await select.click()
    await select.locator('input').fill(dataset.name)
    await pickVisibleOption(page, page.getByRole('option', { name: dataset.name, exact: true }).filter({ visible: true }))
    const field = dataset.fields.find((f) => f.columnName === column)!
    await pick(editor, 'parameter-option-field', `${field.displayName}（文本）`)
    await expect(editor).toContainText('发布后，所有登录用户都能看到这个字段的全部取值。')
  }
  await pick(editor, 'parameter-default-mode', '固定值')
  await setParameterValue(editor, param.type, param.defaultValue)
}

/** Element Plus drops `data-test` of its date picker, so this goes by the wrapper of the control. */
export function monthInput(scope: Locator): Locator {
  return scope.locator('[data-test="param-input"] input')
}

/** Start and end of a date range as shown in its control. */
export async function dateRange(scope: Locator): Promise<string[]> {
  const inputs = scope.locator('[data-test="param-input"] input')
  await expect(inputs).toHaveCount(2)
  return inputs.evaluateAll((els) => els.map((el) => (el as HTMLInputElement).value))
}

/** Fills the control of a month or a choice, both in the designer and on the view page. */
export async function setParameterValue(scope: Locator, type: NewParameter['type'], value: string): Promise<void> {
  const page = scope.page()
  if (type === '月份') {
    const input = monthInput(scope)
    await input.click()
    await input.fill(value)
    await input.press('Enter')
    await expect(input).toHaveValue(value)
    return
  }
  await scope.locator('[data-test="param-select"]').click()
  await pickVisibleOption(page, page.getByRole('option', { name: value, exact: true }).filter({ visible: true }))
  await expect(scope.locator('[data-test="param-select"]')).toContainText(value)
}

/** Takes the value of the filter from a parameter. */
export async function bindFilterInUi(page: Page, index: number, parameter: string, operator: string): Promise<void> {
  const filter = page.locator(`[data-test="source-filter-item"][data-filter-index="${index}"]`)
  await pick(filter, 'source-filter-parameter', `参数：${parameter}`)
  await expect(filter.locator('[data-test="source-filter-parameter-operator"]')).toContainText(operator)
}

/** Inserts parameters between fixed texts into a text cell: `[{ parameter: '区域' }, ' ', …]`, a parameter first. */
export async function setTextPartsInUi(page: Page, coord: string, parts: (string | { parameter: string })[]): Promise<void> {
  await setCellKindInUi(page, coord, 'EMPTY')
  await setCellKindInUi(page, coord, 'TEXT')
  const items = page.locator('[data-test="text-part"]')
  for (const [i, part] of parts.entries()) {
    if (typeof part === 'string') {
      await page.locator('[data-test="text-part-add-literal"]').click()
      await expect(items).toHaveCount(i + 1)
      await inputOf(items.nth(i), 'text-part-literal').fill(part)
    } else {
      await pick(page, 'insert-text-parameter', `参数：${part.parameter}`)
      await expect(items).toHaveCount(i + 1)
    }
  }
}

export async function setColumnWidthInUi(page: Page, coord: string, width: number): Promise<void> {
  await selectGridCell(page, coord)
  const input = inputOf(page, 'column-width-input')
  await input.fill(String(width))
  await input.press('Enter')
  await expect(input).toHaveValue(String(width))
}

export async function setUpParentCellInUi(page: Page, coordPrefix: string): Promise<void> {
  await page.locator('[data-test="up-parent-mode-select"]').click()
  await pickVisibleOption(page, page.locator('[data-test="up-parent-mode-CELL"]:visible'))
  await page.locator('[data-test="up-parent-cell-select"]').click()
  await pickVisibleOption(
    page,
    page.locator('.el-select-dropdown__item:visible').filter({ hasText: new RegExp(`^${coordPrefix}\\s*·`) }).first(),
  )
}

/** T2 of CR-008 §3.5 on an empty page: quarters to the right, regions and cities down, both kinds of totals. */
export async function buildT2InDesigner(page: Page, dataset: DatasetDto, title: string): Promise<void> {
  const amount = fieldId(dataset, 'amount')
  const sum = async (coord: string): Promise<void> => {
    await setCellKindInUi(page, coord, 'AGGREGATE')
    await setCellFieldInUi(page, amount)
    await setCellAggregateInUi(page, 'SUM')
  }
  await expect(page.locator('[data-test="grid-dimensions"]')).toHaveText('8 行 × 6 列')
  for (const row of [8, 7, 6]) {
    await selectGridCell(page, `A${row}`)
    await page.locator('[data-test="delete-row"]').click()
  }
  for (const column of ['F', 'E']) {
    await selectGridCell(page, `${column}1`)
    await page.locator('[data-test="delete-col"]').click()
  }
  await expect(page.locator('[data-test="grid-dimensions"]')).toHaveText('5 行 × 4 列')
  await addReportSourceInUi(page, dataset, '订单')

  await setGridTextCell(page, 'A1', title)
  await selectRange(page, 'A1', 'D1')
  await page.locator('[data-test="merge-cells"]').click()
  await expect(gridCell(page, 'A1')).toHaveAttribute('colspan', '4')
  await setGridTextCell(page, 'A2', '区域')
  await setGridTextCell(page, 'B2', '城市')
  await setGridTextCell(page, 'D2', '合计')

  await setCellKindInUi(page, 'C2', 'GROUP')
  await setCellFieldInUi(page, fieldId(dataset, 'order_date'))
  await page.locator('[data-test="group-time-grain-select"]').click()
  await pickVisibleOption(page, page.locator('[data-test="grain-opt-QUARTER"]:visible'))
  await page.locator('[data-test="cell-expand-select"]').click()
  await pickVisibleOption(page, page.locator('[data-test="expand-opt-RIGHT"]:visible'))
  for (const [coord, column] of [['A3', 'region'], ['B3', 'city']] as const) {
    await setCellKindInUi(page, coord, 'GROUP')
    await setCellFieldInUi(page, fieldId(dataset, column))
  }
  await sum('C3')
  await expect(page.locator('[data-test="inspector-parent"]')).toContainText('自动 → B3')
  await expect(page.locator('[data-test="inspector-up-parent"]')).toContainText('自动 → C2')
  await sum('D3')
  await expect(page.locator('[data-test="inspector-up-parent"]')).toContainText('自动 → 无')
  await sum('C4')
  await setLeftParentCellInUi(page, 'A3')
  // The default would be the same; here it is chosen by hand to have an explicit one in the saved template.
  await setUpParentCellInUi(page, 'C2')
  await sum('D4')
  await setLeftParentCellInUi(page, 'A3')
  await setGridTextCell(page, 'B4', '小计')
  await expect(page.locator('[data-test="inspector-parent"]')).toContainText('自动 → A3')
  await setGridTextCell(page, 'A5', '总计')
  await sum('C5')
  await sum('D5')
}

export async function setNumberFormatInUi(page: Page, type: 'INTEGER' | 'DECIMAL' | 'PERCENT'): Promise<void> {
  await page.locator('[data-test="number-format-select"]').click()
  await pickVisibleOption(page, page.locator(`[data-test="number-format-opt-${type}"]:visible`))
}

function saveAnswer(page: Page): Promise<Response> {
  return page.waitForResponse(
    (r) => ['POST', 'PUT'].includes(r.request().method()) && /^\/api\/reports(\/\d+)?$/.test(new URL(r.url()).pathname),
  )
}

export async function saveInDesigner(page: Page): Promise<ReportDto> {
  const answer = saveAnswer(page)
  await page.locator('[data-test="save"]').click()
  const res = await answer
  expect(res.ok(), await res.text()).toBe(true)
  const report = (await res.json()) as ReportDto
  await expect(page).toHaveURL(new RegExp(`/reports/${report.id}/edit$`))
  await expect(page.locator('[data-test="dirty-indicator"]')).toHaveCount(0)
  return report
}

/** Saves a template with one mistake and returns the item that explains it. */
export async function saveRefusedInDesigner(page: Page, reason: string): Promise<Locator> {
  const answer = saveAnswer(page)
  await page.locator('[data-test="save"]').click()
  const res = await answer
  expect(res.status(), await res.text()).toBe(422)
  const body = (await res.json()) as { code: string; details: { problems: { reason: string }[] } }
  expect(body.code).toBe('REPORT_INVALID')
  expect(body.details.problems.map((p) => p.reason)).toEqual([reason])
  const items = page.locator('[data-test="save-problem-item"]')
  await expect(items).toHaveCount(1)
  return items
}

export async function previewInDesigner(page: Page): Promise<Locator> {
  const answer = page.waitForResponse((r) => r.url().endsWith('/api/reports/preview') && r.status() === 200)
  await page.locator('[data-test="preview"]').click()
  await answer
  return page.locator('[data-test="report-preview-panel"]')
}

// ---------- View page ----------

export async function openReportView(page: Page, id: number): Promise<Locator> {
  await page.goto(`/reports/${id}`)
  await expect(page.locator('[data-test="report-view"]')).toHaveAttribute('data-render-state', 'ready')
  return page.locator('[data-test="report-body"]')
}

export function parameterItem(page: Page, name: string): Locator {
  return page.locator('[data-test="report-parameter"]').filter({ hasText: name })
}

/** Clicks 查询 and waits for the new result. */
export async function queryReport(page: Page, id: number): Promise<void> {
  const answer = page.waitForResponse((r) => r.url().endsWith(`/api/reports/${id}/render`))
  await page.locator('[data-test="param-query"]').click()
  expect((await answer).status()).toBe(200)
  await expect(page.locator('[data-test="report-view"]')).toHaveAttribute('data-render-state', 'ready')
}

/** Clicks 导出 Excel and reads the file the browser has saved. */
export async function downloadReport(page: Page): Promise<ExportedReport & { filename: string }> {
  const started = page.waitForEvent('download')
  await page.locator('[data-test="export"]').click()
  const download = await started
  expect(await download.failure()).toBeNull()
  return { ...readExport(await readFile(await download.path())), filename: download.suggestedFilename() }
}
