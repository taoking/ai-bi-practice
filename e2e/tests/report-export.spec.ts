// 报表 Sprint 2 验收（#564，R-21）：真正下载并解析 `.xlsx`（CR-008 §6.3，PRD US-97、US-93）。
// 平均值三库都是数字、最多 8 位小数；以 `=` `+` `-` `@` 开头的文字没有变成公式；放不下的内容不静默改变；
// 每次导出都有一条不含参数值的审计，没给出文件的不记。
import { expect, test } from '@playwright/test'
import { Api, expectError, seedUser } from '../support/api'
import { actionsOfRequest, auditRowsContaining, requestIdOf, targetLogs } from '../support/audit'
import { createSqlDatasetApi, createSyncedSampleDatasource, type DatasetDto } from '../support/chart'
import { sampleTableSqlRef } from '../support/chart'
import { uniq, type SampleDb } from '../support/env'
import { fieldId } from '../support/pivot'
import {
  createReportApi,
  readReportTable,
  type ReportCellContentDto,
  type ReportCellDto,
  type ReportTemplateDto,
} from '../support/report'
import {
  expectedAmountByRegion,
  expectedAverages,
  exportReport,
  onDatasets,
  publishReport,
  renderReport,
  reportSample,
  resultTable,
  sampleSource,
} from '../support/reportCases'
import { openReportView } from '../support/reportDesigner'
import { uiLogin } from '../support/ui'
import { xlsxCell } from '../support/xlsx'

const DBS: readonly SampleDb[] = ['pg', 'mysql', 'mariadb']

function cell(row: number, column: number, content: ReportCellContentDto, extra: Partial<ReportCellDto> = {}): ReportCellDto {
  return { id: `c-${row}-${column}`, row, column, content, ...extra }
}

/** One column per field, one line per row of the dataset. */
function detailTemplate(dataset: DatasetDto, columns: string[], sort: string): ReportTemplateDto {
  const [first, ...rest] = columns
  return {
    templateVersion: 1,
    rowCount: 1,
    columnCount: columns.length,
    sources: [{ id: 's1', name: '来源', datasetId: dataset.id }],
    cells: [
      cell(1, 1, {
        type: 'DETAIL', sourceId: 's1', fieldId: fieldId(dataset, first), sorts: [{ fieldId: fieldId(dataset, sort), direction: 'ASC' }],
      }, { expand: 'DOWN' }),
      ...rest.map((c, i) => cell(1, i + 2, { type: 'VALUE', sourceId: 's1', fieldId: fieldId(dataset, c) })),
    ],
  }
}

test.describe('报表 Sprint 2：导出的 Excel 文件与审计 (#564)', () => {
  test('#564 US-97 平均值在 PostgreSQL、MySQL、MariaDB 上都是数字，最多 8 位小数，与页面一致；月份偏移与多选参数三库一致', async () => {
    const admin = await Api.admin()
    const owner = await seedUser(admin, 'EDITOR', 'e2e-rx1-')
    const ownerApi = await Api.login(owner.username, owner.password)
    const averages = expectedAverages()
    const months = expectedAmountByRegion(['华南', '西部'], '2026-04')
    try {
      for (const db of DBS) {
        await test.step(db, async () => {
          const { datasets } = await sampleSource(admin, ownerApi, db, 'e2e-rx1-')
          const orders = datasets.orders
          const average = (row: number, column: number, field: string): ReportCellDto =>
            cell(row, column, { type: 'AGGREGATE', sourceId: 's1', fieldId: fieldId(orders, field), aggregation: 'AVG' })
          const measures = ['amount', 'unit_price', 'quantity', 'discount']
          const report = await createReportApi(ownerApi, {
            templateVersion: 1,
            rowCount: 2,
            columnCount: 5,
            sources: [{ id: 's1', name: '订单', datasetId: orders.id }],
            cells: [
              cell(1, 1, { type: 'GROUP', sourceId: 's1', fieldId: fieldId(orders, 'region') }, { expand: 'DOWN' }),
              ...measures.map((m, i) => average(1, i + 2, m)),
              cell(2, 1, { type: 'TEXT', text: '' }),
              ...measures.map((m, i) => average(2, i + 2, m)),
            ],
          }, uniq(`平均值-${db}-`))

          const shown = resultTable(await renderReport(ownerApi, report.id))
          const file = await exportReport(ownerApi, report.id)
          expect(file.table.matrix, 'file and page have the same values').toEqual(shown.matrix)
          expect(file.table.rowCount).toBe(Object.keys(averages).length)
          const read: Record<string, unknown[]> = {}
          for (let row = 1; row <= file.table.rowCount; row++) {
            const cells = measures.map((_, i) => xlsxCell(file.sheet, row, i + 2))
            for (const c of cells) {
              expect(c.type, `${db}: average in row ${row}`).toBe('number')
              expect(String(c.value).split('.')[1]?.length ?? 0, `decimals of ${c.value}`).toBeLessThanOrEqual(8)
            }
            read[file.table.matrix[row - 1][0]!] = cells.map((c) => c.value)
          }
          expect(read).toEqual(averages)
          expect(file.footer, 'nothing was cut off').toHaveLength(1)

          // The month filter of this sample is one month before the parameter.
          const offset = await createReportApi(
            ownerApi, onDatasets(reportSample('valid/parameter-date-offset').template, datasets), uniq(`上月-${db}-`),
          )
          const parameters = { 'p-month': '2026-05', 'p-regions': ['华南', '西部'] }
          const byRegion = (matrix: (string | null)[][]) => Object.fromEntries(matrix)
          expect(byRegion(resultTable(await renderReport(ownerApi, offset.id, parameters)).matrix)).toEqual(months)
          expect(byRegion((await exportReport(ownerApi, offset.id, parameters)).table.matrix)).toEqual(months)
        })
      }
    } finally {
      await ownerApi.dispose()
      await admin.dispose()
    }
  })

  test('#564 US-97 防公式注入：模板、数据和参数值里以 = + - @ 开头的文字都按文字写出，数值不受影响；报表名里的特殊字符不影响文件名', async ({
    page,
  }) => {
    const admin = await Api.admin()
    const viewer = await seedUser(admin, 'VIEWER', 'e2e-rx2-')
    const viewerApi = await Api.login(viewer.username, viewer.password)
    try {
      const ds = await createSyncedSampleDatasource(admin, 'pg', 'e2e-rx2-')
      const attacks = [
        '=1+1',
        '=HYPERLINK("http://example.invalid","x")',
        "=cmd|' /C calc'!A0",
        '+1+1',
        '-1+1',
        '@SUM(1,1)',
        ' =1+1',
      ]
      const rows = attacks.map((a, i) => `SELECT ${i + 1} AS n, '${a.replaceAll("'", "''")}' AS txt, ${-i - 0.5} AS num`)
      const dataset = await createSqlDatasetApi(admin, ds.id, rows.join(' UNION ALL '), uniq('e2e-rx2-sql-'))
      const template = detailTemplate(dataset, ['txt', 'num'], 'n')
      template.rowCount = 1 + attacks.length + 1
      template.parameters = [{ id: 'p-text', name: '备注', type: 'SINGLE_SELECT', valueType: 'STRING' }]
      template.cells.push(
        ...attacks.map((a, i) => cell(i + 2, 1, { type: 'TEXT', text: a })),
        cell(template.rowCount, 1, { type: 'TEXT', text: '', parts: [{ type: 'PARAMETER', parameterId: 'p-text' }] }),
      )
      const name = uniq('=月报"；;\\/2026：')
      const report = await createReportApi(admin, template, name)
      await publishReport(admin, report.id)

      const typed = '=1+2'
      const file = await exportReport(viewerApi, report.id, { 'p-text': typed })
      const texts = [...attacks, ...attacks, typed]
      expect(file.table.matrix.map((line) => line[0])).toEqual(texts)
      for (const [i, text] of texts.entries()) {
        // `readXlsx` has already refused any formula in the sheet; Excel also has to keep it a text when it is edited.
        expect(xlsxCell(file.sheet, i + 1, 1)).toMatchObject({ type: 'text', value: text, quotePrefix: true })
      }
      for (const [i] of attacks.entries()) {
        expect(xlsxCell(file.sheet, i + 1, 2), 'negative numbers stay numbers').toMatchObject({ type: 'number', value: -i - 0.5, quotePrefix: false })
      }
      expect(file.filename).toMatch(/^=月报[^/\\"\r\n;]*2026：\w+\.xlsx$/)

      // On the page it is plain text, too.
      await uiLogin(page, viewer.username, viewer.password)
      const shown = await readReportTable(await openReportView(page, report.id))
      expect(shown.matrix.slice(0, attacks.length).map((line) => line[0])).toEqual(attacks.map((a) => a.trim()))
    } finally {
      await viewerApi.dispose()
      await admin.dispose()
    }
  })

  test('#564 US-97 Excel 放不下的内容不静默改变：超 15 位的整数和 1900 年前的日期写成文字，小数减位和控制字符在页脚注明；单格超过 32,767 字不导出', async () => {
    const admin = await Api.admin()
    try {
      const ds = await createSyncedSampleDatasource(admin, 'pg', 'e2e-rx3-')
      const dataset = await createSqlDatasetApi(
        admin, ds.id,
        `SELECT 1 AS n, CAST('1234567890123456789' AS numeric(20,0)) AS big, CAST('12345678901.12345678' AS numeric(20,8)) AS fine,
           DATE '1899-12-31' AS early, DATE '1900-03-01' AS late`,
        uniq('e2e-rx3-sql-'),
      )
      const template = detailTemplate(dataset, ['big', 'fine', 'early', 'late'], 'n')
      template.columnCount = 5
      template.cells.push(cell(1, 5, { type: 'TEXT', text: 'a\u0001b' }))
      const report = await createReportApi(admin, template, uniq('放不下-'))
      const file = await exportReport(admin, report.id)
      const value = (column: number) => xlsxCell(file.sheet, 1, column)
      expect(value(1)).toMatchObject({ type: 'text', value: '1234567890123456789' })
      expect(value(2)).toMatchObject({ type: 'number', value: 12345678901.1235 })
      expect(value(3)).toMatchObject({ type: 'text', value: '1899-12-31' })
      expect(value(4)).toMatchObject({ type: 'number', value: 61, format: 'yyyy-mm-dd' })
      expect(value(5)).toMatchObject({ type: 'text', value: 'a?b' })
      expect(file.footer).toHaveLength(3)
      expect(file.footer[1]).toMatch(/^有 1 格.*小数位/)
      expect(file.footer[2]).toMatch(/^有 1 格.*控制字符/)

      const long = await createSqlDatasetApi(
        admin, ds.id, `SELECT 1 AS n, 'x' AS a, repeat('长', 32768) AS b`, uniq('e2e-rx3-long-'),
      )
      const tooLong = await createReportApi(admin, detailTemplate(long, ['a', 'b'], 'n'), uniq('一格太长-'))
      expect((await renderReport(admin, tooLong.id)).cells[1].value, 'the page still shows it').toHaveLength(32_768)
      const refused = await admin.post(`/api/reports/${tooLong.id}/export`, {})
      const error = await expectError(refused, 422, 'REPORT_TOO_LARGE')
      expect(error.details).toMatchObject({ limit: 'CELL_TEXT_LENGTH', max: 32_767 })
      expect(actionsOfRequest(requestIdOf(refused)), 'no file, no record').toEqual([])
    } finally {
      await admin.dispose()
    }
  })

  test('#564 US-93 导出先记审计：谁、哪份报表、行数、格子数、参数名、文件大小，不含参数值；发布、取消发布也有记录；被拒绝的导出不记', async () => {
    const admin = await Api.admin()
    const owner = await seedUser(admin, 'EDITOR', 'e2e-rx4-')
    const viewer = await seedUser(admin, 'VIEWER', 'e2e-rx4-')
    const ownerApi = await Api.login(owner.username, owner.password)
    const viewerApi = await Api.login(viewer.username, viewer.password)
    try {
      const { datasets } = await sampleSource(admin, ownerApi, 'pg', 'e2e-rx4-')
      const template = onDatasets(reportSample('valid/t1-with-parameter').template, datasets)
      template.parameters!.push({ id: 'p-note', name: '备注', type: 'SINGLE_SELECT', valueType: 'STRING' })
      template.cells.find((c) => c.row === 2 && c.column === 1)!.content = {
        type: 'TEXT', text: '', parts: [{ type: 'PARAMETER', parameterId: 'p-note' }],
      }
      const report = await createReportApi(ownerApi, template, uniq('审计报表-'))

      const early = await viewerApi.post(`/api/reports/${report.id}/export`, {})
      await expectError(early, 403, 'REPORT_NOT_PUBLISHED')
      await publishReport(ownerApi, report.id)
      const missing = await viewerApi.post(`/api/reports/${report.id}/export`, { parameters: { 'p-month': null } })
      const field = await expectError(missing, 400, 'VALIDATION_FAILED')
      expect(field.fieldErrors).toEqual([expect.objectContaining({ field: 'parameters.p-month', code: 'REQUIRED' })])
      const unknown = await viewerApi.post(`/api/reports/${report.id}/export`, { parameters: { 'p-x': 1 } })
      expect((await expectError(unknown, 400, 'VALIDATION_FAILED')).fieldErrors)
        .toEqual([expect.objectContaining({ field: 'parameters.p-x', code: 'NOT_FOUND' })])
      for (const res of [early, missing, unknown]) expect(actionsOfRequest(requestIdOf(res))).toEqual([])

      const secret = uniq('只在参数里-')
      const file = await exportReport(viewerApi, report.id, { 'p-note': secret })
      expect(file.table.matrix[1][0]).toBe(secret)
      expect(actionsOfRequest(requestIdOf(file.res))).toEqual(['REPORT_EXPORTED'])

      const { version } = (await (await ownerApi.get(`/api/reports/${report.id}`)).json()) as { version: number }
      const back = await ownerApi.post(`/api/reports/${report.id}/unpublish`, { version })
      expect(back.status(), await back.text()).toBe(200)

      const logs = await targetLogs(admin, 'REPORT', report.id)
      expect(logs.map((l) => [l.action, l.actor.username])).toEqual([
        ['REPORT_CREATED', owner.username],
        ['REPORT_PUBLISHED', owner.username],
        ['REPORT_EXPORTED', viewer.username],
        ['REPORT_UNPUBLISHED', owner.username],
      ])
      expect(logs[1].details).toEqual({
        visibilityFrom: 'UNPUBLISHED', visibilityTo: 'ALL_USERS',
        datasetIds: [datasets.orders.id, datasets.regions.id].sort((a, b) => a - b),
      })
      expect(logs[2]).toMatchObject({ target: { type: 'REPORT', id: report.id, name: report.name } })
      expect(logs[2].details).toEqual({
        rowCount: file.table.rowCount,
        columnCount: file.table.columnCount,
        cellCount: file.table.rowCount * file.table.columnCount,
        parameterNames: expect.arrayContaining(['备注', '月份', '区域']),
        fileBytes: file.bytes,
      })
      expect(logs[3].details).toEqual({ visibilityFrom: 'ALL_USERS', visibilityTo: 'UNPUBLISHED' })
      expect(auditRowsContaining(secret), 'the value is nowhere in the audit log').toBe(0)
    } finally {
      await Promise.all([ownerApi.dispose(), viewerApi.dispose(), admin.dispose()])
    }
  })
})
