// 报表 Sprint 2 验收（#564，R-21）：CR-008 §3.4 的反例在保存时拦下并说明移到哪里，正例能保存；文字格 `D1`、`D3`、`D7`、`B4`
// 出现的次数；设计页的 Delete / Backspace（#567 复审补充）。
import { expect, test } from '@playwright/test'
import { Api, expectError, seedUser } from '../support/api'
import { uniq } from '../support/env'
import { fieldId } from '../support/pivot'
import {
  createReportApi,
  readReportTable,
  selectGridCell,
  setCellAggregateInUi,
  setCellFieldInUi,
  setCellKindInUi,
} from '../support/report'
import {
  expectedRegionQuarters,
  exportReport,
  onDatasets,
  reportSample,
  sampleSource,
} from '../support/reportCases'
import {
  answerBox,
  gridCell,
  openReportView,
  previewInDesigner,
  saveInDesigner,
  saveRefusedInDesigner,
  selectRange,
} from '../support/reportDesigner'
import { uiLogin } from '../support/ui'

/** All of CR-008 §3.4 that a template is refused for because of where its cells are. */
const LAYOUT_MISTAKES = [
  'cross-parent-down-in-right-block',
  'cross-parent-right-in-down-block',
  'cross-parent-explicit-up-on-down',
  'cross-parent-detail-value-up',
  'blocks-overlap',
  'blocks-overlap-horizontal',
  'cells-overlap',
  'text-cells-overlap',
  'parent-required',
  'parent-required-nested',
  'parent-required-under-right-block',
  'merge-crosses-block',
]

// A key that closes the text field leaves the next step waiting for it: reported soon, not when the test is out of time.
test.use({ actionTimeout: 15_000 })

async function setup(prefix: string) {
  const admin = await Api.admin()
  const editor = await seedUser(admin, 'EDITOR', prefix)
  const api = await Api.login(editor.username, editor.password)
  const { datasets } = await sampleSource(admin, api, 'pg', prefix)
  return { editor, api, datasets, dispose: () => Promise.all([api.dispose(), admin.dispose()]) }
}

test.describe('报表 Sprint 2：扩展规则与设计页操作 (#564)', () => {
  test('#564 US-96 跨方向、块重叠、格子重叠、缺父格的模板，保存和预览都返回 422 并指出格子；照 CR-008 的办法改了就能保存', async () => {
    const f = await setup('e2e-rr1-')
    try {
      for (const name of LAYOUT_MISTAKES) {
        await test.step(name, async () => {
          const sample = reportSample(`invalid/${name}`)
          const template = onDatasets(sample.template, f.datasets)
          const { reason, cellId, relatedCellId } = sample.expect
          const reportName = uniq(`e2e-rr1-${name}-`)
          for (const res of [
            await f.api.post('/api/reports', { name: reportName, template }),
            await f.api.post('/api/reports/preview', { template }),
          ]) {
            const error = await expectError(res, 422, 'REPORT_INVALID')
            expect((error.details as { problems: unknown[] }).problems).toEqual([
              expect.objectContaining({ reason, cellId, relatedCellId }),
            ])
          }
          const list = await f.api.get(`/api/reports?q=${reportName}`)
          expect(await list.json(), 'not saved').toMatchObject({ total: 0 })
        })
      }

      // What CR-008 §3.4 tells the author to do.
      const shorter = onDatasets(reportSample('invalid/blocks-overlap').template, f.datasets)
      shorter.cells.push({
        id: 'c-f4', row: 4, column: 6, leftParent: { mode: 'CELL', cellId: 'c-f3' }, content: { type: 'TEXT', text: '' },
      })
      const crossing = onDatasets(reportSample('invalid/cells-overlap').template, f.datasets)
      crossing.cells.find((c) => c.id === 'c-e4')!.leftParent = { mode: 'CELL', cellId: 'c-b3' }
      for (const template of [shorter, crossing]) await createReportApi(f.api, template)
    } finally {
      await f.dispose()
    }
  })

  test('#564 US-96 设计页：T2 下面的 C7 向下、A3 旁边的 B3 向右都被拦下，提示移到哪里并能定位；移到 A7 后能保存，6 个品类合计等于总额', async ({
    page,
  }) => {
    const f = await setup('e2e-rr2-')
    try {
      const template = onDatasets(reportSample('valid/t2-crosstab').template, f.datasets)
      const report = await createReportApi(f.api, { ...template, rowCount: 8 }, uniq('跨方向-'))
      const category = fieldId(f.datasets.orders, 'category')
      const amount = fieldId(f.datasets.orders, 'amount')
      await uiLogin(page, f.editor.username, f.editor.password)
      await page.goto(`/reports/${report.id}/edit`)

      // C7 down, in the columns that C2 repeats to the right.
      await setCellKindInUi(page, 'C7', 'GROUP')
      await setCellFieldInUi(page, category)
      await expect(page.locator('[data-test="inspector-up-parent"]')).toContainText('无')
      let problem = await saveRefusedInDesigner(page, 'CROSS_PARENT')
      await expect(problem.locator('[data-test="save-problem-advice"]')).toContainText('C2 向右展开的块占 C 列，请把 C7 移到 C 列以外')
      await expect(gridCell(page, 'C7')).toHaveClass(/report-design-grid__cell--error/)
      await selectGridCell(page, 'A2')
      await problem.locator('[data-test="problem-locate"]').click()
      await expect(page.locator('[data-test="selected-coord"]')).toHaveText('C7')
      await page.locator('[data-test="clear-cell"]').click()

      // The same block in A7 and B7 is fine.
      await setCellKindInUi(page, 'A7', 'GROUP')
      await setCellFieldInUi(page, category)
      for (const coord of ['B7', 'B8']) {
        await setCellKindInUi(page, coord, 'AGGREGATE')
        await setCellFieldInUi(page, amount)
        await setCellAggregateInUi(page, 'SUM')
      }
      await saveInDesigner(page)
      const { matrix, rowCount } = await readReportTable(await previewInDesigner(page))
      const categories = matrix.slice(rowCount - 7, rowCount - 1)
      expect(new Set(categories.map((line) => line[0])).size).toBe(6)
      const cents = categories.reduce((total, line) => total + Math.round(Number(line[1]) * 100), 0)
      expect(cents).toBe(Math.round(reportSample('valid/t2-crosstab').expect.total! * 100))
      expect(matrix[rowCount - 1][1]).toBe(String(reportSample('valid/t2-crosstab').expect.total))

      // B3 to the right, in the rows that A3 repeats downwards.
      const plain = await createReportApi(f.api, {
        ...template,
        rowCount: 3,
        cells: template.cells.filter((c) => c.id === 'c-a3'),
      }, uniq('跨方向-'))
      await page.goto(`/reports/${plain.id}/edit`)
      await setCellKindInUi(page, 'B3', 'GROUP')
      await setCellFieldInUi(page, category)
      await page.locator('[data-test="cell-expand-select"]').click()
      await page.locator('[data-test="expand-opt-RIGHT"]:visible').click()
      problem = await saveRefusedInDesigner(page, 'CROSS_PARENT')
      await expect(problem.locator('[data-test="save-problem-advice"]')).toContainText('A3 向下展开的块占第 3 行，请把 B3 移到第 3 行以外')
      // A parent in the other direction is not on offer either.
      await page.locator('[data-test="left-parent-mode-select"]').click()
      await expect(page.locator('[data-test="parent-mode-CELL"]:visible')).toHaveClass(/is-disabled/)
    } finally {
      await f.dispose()
    }
  })

  test('#564 US-96 文字格：D3 在每个季度都出现，D1、D7 只出现一次，“小计”跟随右边的块；页面和导出文件一致', async ({ page }) => {
    const f = await setup('e2e-rr3-')
    try {
      const report = await createReportApi(
        f.api, onDatasets(reportSample('valid/t2-with-text-and-submetrics').template, f.datasets), uniq('文字格-'),
      )
      await uiLogin(page, f.editor.username, f.editor.password)
      await page.goto(`/reports/${report.id}/edit`)
      for (const [coord, parent] of [['D3', 'C2'], ['D1', '无'], ['D7', '无']] as const) {
        await selectGridCell(page, coord)
        await expect(page.locator('[data-test="inspector-up-parent"]'), coord).toContainText(`自动 → ${parent}`)
        // Only a text that will not be repeated is marked.
        await expect(gridCell(page, coord).locator('[data-test="cell-once-badge"]')).toHaveCount(parent === '无' ? 1 : 0)
      }

      const expected = expectedRegionQuarters()
      const quarters = [...new Set(expected.map((r) => r.quarter))].sort()
      const shown = await readReportTable(await openReportView(page, report.id))
      const file = (await exportReport(f.api, report.id, undefined, [1, 3])).table
      for (const [where, table] of [['page', shown], ['xlsx', file]] as const) {
        const texts = [...table.anchors.values()]
        const at = (text: string) => texts.filter((c) => c.text === text).map((c) => [c.row, c.col])
        expect(at('单位：元'), `${where}: D1`).toEqual([[1, 4]])
        expect(at('制表人：报表组'), `${where}: D7`).toEqual([[table.rowCount, 4]])
        expect(at('订单数'), `${where}: D3`).toEqual(quarters.map((_, i) => [3, 4 + 2 * i]))
        expect(at('销售额'), `${where}: C3`).toEqual(quarters.map((_, i) => [3, 3 + 2 * i]))
        for (const [i, quarter] of quarters.entries()) {
          expect(table.anchors.get(`2:${3 + 2 * i}`), `${where}: header`).toMatchObject({ text: quarter, colSpan: 2 })
        }
        const values = table.matrix.slice(3, 3 + new Set(expected.map((r) => r.region)).size).flatMap((line) =>
          quarters.map((quarter, i) => ({ region: line[0], quarter, amount: line[2 + 2 * i], orders: line[3 + 2 * i] })),
        )
        const key = (r: { region: string | null; quarter: string }) => `${r.region} ${r.quarter}`
        expect(Object.fromEntries(values.map((v) => [key(v), v])), where).toEqual(
          Object.fromEntries(expected.map((v) => [key(v), v])),
        )
      }

      // Two blocks side by side: the label in D4 belongs to the block on its right, one per category.
      const sample = reportSample('valid/text-follows-right-block')
      const blocks = await createReportApi(f.api, onDatasets(sample.template, f.datasets), uniq('并排-'))
      const table = await readReportTable(await openReportView(page, blocks.id))
      expect([table.rowCount, table.columnCount]).toEqual([sample.expect.rowCount, sample.expect.columnCount])
      const labels = [...table.anchors.values()].filter((c) => c.text === '小计')
      expect(labels.map((c) => [c.row, c.col])).toEqual([4, 6, 8, 10, 12, 14].map((row) => [row, 4]))
    } finally {
      await f.dispose()
    }
  })

  test('#564 #567 设计页：编辑文字时 Delete / Backspace 只改文字；退出编辑后 Delete 清空整个选区，多于 1 个有内容的格子先确认', async ({
    page,
  }) => {
    const f = await setup('e2e-rr4-')
    try {
      const report = await createReportApi(f.api, {
        templateVersion: 1,
        rowCount: 3,
        columnCount: 3,
        sources: [{ id: 's1', name: '订单', datasetId: f.datasets.orders.id }],
        cells: [
          { id: 'c-a1', row: 1, column: 1, content: { type: 'TEXT', text: '标题一' } },
          { id: 'c-b1', row: 1, column: 2, content: { type: 'TEXT', text: '标题二' } },
          {
            id: 'c-a2', row: 2, column: 1, expand: 'DOWN',
            content: { type: 'GROUP', sourceId: 's1', fieldId: fieldId(f.datasets.orders, 'region') },
          },
          { id: 'c-c3', row: 3, column: 3, content: { type: 'TEXT', text: '备注' } },
        ],
      }, uniq('清空-'))
      await uiLogin(page, f.editor.username, f.editor.password)
      await page.goto(`/reports/${report.id}/edit`)
      const text = (coord: string) => gridCell(page, coord).locator('[data-test="cell-text"]')
      const box = page.locator('.el-message-box:visible')

      // While typing, the keys belong to the text field, also when other cells were selected before.
      await selectRange(page, 'A1', 'B1')
      await gridCell(page, 'A1').dblclick()
      const input = page.locator('[data-test="inline-text-input"]')
      await expect(input).toHaveValue('标题一')
      // The whole text is selected at first. No Home and End: they do nothing in a text field on macOS.
      await input.press('ArrowRight')
      await expect(input, 'an arrow key while typing stays in the text field').toHaveValue('标题一')
      await input.press('Backspace')
      await expect(input).toHaveValue('标题')
      await input.press('ArrowLeft')
      await input.press('ArrowLeft')
      await input.press('Delete')
      await expect(input).toHaveValue('题')
      await expect(box).toHaveCount(0)
      await input.press('Enter')
      await expect(text('A1')).toHaveText('题')
      await expect(text('B1')).toHaveText('标题二')

      // One cell with something in it, in a larger selection: nothing to ask.
      await selectRange(page, 'B3', 'C3')
      await page.keyboard.press('Delete')
      await expect(text('C3')).toHaveText('')
      await expect(box).toHaveCount(0)

      // Several: asks first, and clears all of them only after a yes.
      for (const [key, answer] of [['Delete', '取消'], ['Backspace', '取消'], ['Delete', '确定清空']] as const) {
        await selectRange(page, 'A1', 'B2')
        await page.keyboard.press(key)
        const asked = await answerBox(page, answer)
        expect(asked).toContain('A1:B2')
        for (const name of ['A1', 'B1', 'A2']) expect(asked).toContain(name)
        const kept = answer === '取消'
        await expect(text('A1')).toHaveText(kept ? '题' : '')
        await expect(text('B1')).toHaveText(kept ? '标题二' : '')
        if (kept) await expect(text('A2')).not.toHaveText('')
        else await expect(text('A2')).toHaveText('')
      }
      await saveInDesigner(page)
      const saved = await f.api.get(`/api/reports/${report.id}/template`)
      expect(((await saved.json()) as { template: { cells: unknown[] } }).template.cells).toEqual([])
    } finally {
      await f.dispose()
    }
  })
})
