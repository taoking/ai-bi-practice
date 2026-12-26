// Report fixtures (openapi.yaml `ReportSummary`, `Report`, `ReportPage`, `ReportResult`,
// `ReportTemplate`, `ReportTemplateDetail`) for unit tests only. Never imported by production
// code (verified by `npm run check:dist`).
import type {
  Report,
  ReportPage,
  ReportResult,
  ReportSummary,
  ReportTemplate,
  ReportTemplateDetail,
} from '../../api/types'
import { markFixture } from './marker'

/** Found by `npm run check:dist` if any of this data reaches a production build (marker.ts). */
export const FIXTURE_MARKER = '__BI_FIXTURE__:reports'

/** Unpublished report owned by EDITOR (user 2). */
export const unpublishedReportSummary = markFixture(
  {
    id: 21,
    name: '华东区 2026 年 6 月订单明细',
    description: '按城市分组，含订单明细、城市小计与总计',
    visibility: 'UNPUBLISHED',
    ownerId: 2,
    ownerName: '编辑者',
    version: 3,
    createdAt: '2026-12-20T08:00:00Z',
    updatedAt: '2026-12-25T09:30:00Z',
  } satisfies ReportSummary,
  FIXTURE_MARKER,
)

/** Published report owned by ADMIN (user 1). */
export const publishedReportSummary = markFixture(
  {
    id: 22,
    name: '区域月度经营汇总',
    description: null,
    visibility: 'ALL_USERS',
    ownerId: 1,
    ownerName: '管理员',
    version: 5,
    createdAt: '2026-12-18T06:00:00Z',
    updatedAt: '2026-12-24T12:15:00Z',
  } satisfies ReportSummary,
  FIXTURE_MARKER,
)

/** Unpublished report owned by another EDITOR (user 99). */
export const otherEditorReportSummary = markFixture(
  {
    id: 23,
    name: '华北区草稿报表',
    description: '草稿说明',
    visibility: 'UNPUBLISHED',
    ownerId: 99,
    ownerName: '其他编辑者',
    version: 1,
    createdAt: '2026-12-21T10:00:00Z',
    updatedAt: '2026-12-22T10:00:00Z',
  } satisfies ReportSummary,
  FIXTURE_MARKER,
)

export const reportPage = markFixture(
  {
    items: [unpublishedReportSummary, publishedReportSummary, otherEditorReportSummary],
    page: 1,
    size: 20,
    total: 3,
  } satisfies ReportPage,
  FIXTURE_MARKER,
)

export const unpublishedReportDetail = markFixture(
  {
    ...unpublishedReportSummary,
    parameters: [],
  } satisfies Report,
  FIXTURE_MARKER,
)

export const publishedReportDetail = markFixture(
  {
    ...publishedReportSummary,
    parameters: [],
  } satisfies Report,
  FIXTURE_MARKER,
)

/** Minimal valid template for endpoint tests. */
export const minimalReportTemplate = markFixture(
  {
    templateVersion: 1,
    rowCount: 2,
    columnCount: 2,
    sources: [],
    cells: [
      { id: 'c-a1', row: 1, column: 1, content: { type: 'TEXT', text: '标题' } },
    ],
  } satisfies ReportTemplate,
  FIXTURE_MARKER,
)

export const minimalReportTemplateDetail = markFixture(
  {
    id: 21,
    name: '华东区 2026 年 6 月订单明细',
    description: '按城市分组，含订单明细、城市小计与总计',
    version: 3,
    template: minimalReportTemplate,
  } satisfies ReportTemplateDetail,
  FIXTURE_MARKER,
)

/**
 * T1-style grouped detail + subtotal + total result:
 * - Row 1: Title in A1 (colspan 5)
 * - Row 2: Headers (城市, 订单号, 月份, 客户, 金额)
 * - Row 3-4: 上海 (rowSpan 2) with 2 orders; includes 8-decimal precision and raw HTML text
 * - Row 5: 上海 小计 (null city cell, text "小计", null month, distinct customers, sum)
 * - Row 6: 总计 (total row, boolean / null edge coverage in separate fixture)
 */
export const t1ReportResult = markFixture(
  {
    rowCount: 6,
    columnCount: 5,
    styles: [
      { dataType: 'STRING' }, // 0: text / string
      { dataType: 'INTEGER' }, // 1: integer
      { dataType: 'DATE', timeGrain: 'MONTH' }, // 2: month grain
      { dataType: 'DECIMAL' }, // 3: decimal
    ],
    cells: [
      { row: 1, column: 1, columnSpan: 5, value: '华东区 2026 年 6 月订单明细', style: 0 },
      { row: 2, column: 1, value: '城市', style: 0 },
      { row: 2, column: 2, value: '订单号', style: 0 },
      { row: 2, column: 3, value: '月份', style: 0 },
      { row: 2, column: 4, value: '客户', style: 0 },
      { row: 2, column: 5, value: '金额', style: 0 },
      // City group "上海" merges rows 3 and 4
      { row: 3, column: 1, rowSpan: 2, value: '上海', style: 0 },
      { row: 3, column: 2, value: 1001, style: 1 },
      { row: 3, column: 3, value: '2026-06-01', style: 2 },
      { row: 3, column: 4, value: '<b>客户A</b>', style: 0 },
      { row: 3, column: 5, value: 1234.56789012, style: 3 },
      { row: 4, column: 2, value: 1002, style: 1 },
      { row: 4, column: 3, value: '2026-06-01', style: 2 },
      { row: 4, column: 4, value: '客户B', style: 0 },
      { row: 4, column: 5, value: 0.00000001, style: 3 },
      // Subtotal row (column 1 and 3 intentionally sparse / null)
      { row: 5, column: 2, value: '小计', style: 0 },
      { row: 5, column: 3, value: null, style: 2 },
      { row: 5, column: 4, value: 2, style: 1 },
      { row: 5, column: 5, value: 1234.56789013, style: 3 },
      // Total row
      { row: 6, column: 1, value: '总计', style: 0 },
      { row: 6, column: 4, value: 2, style: 1 },
      { row: 6, column: 5, value: 1234.56789013, style: 3 },
    ],
    notices: [],
    generatedAt: '2026-12-25T10:20:30Z',
  } satisfies ReportResult,
  FIXTURE_MARKER,
)

/** Result with 2D merged block (rowSpan + columnSpan) and notices. */
export const reportResultWithNotices = markFixture(
  {
    rowCount: 3,
    columnCount: 4,
    styles: [
      { dataType: 'STRING' },
      { dataType: 'DECIMAL' },
      { dataType: 'DATE', timeGrain: 'QUARTER' },
      { dataType: 'BOOLEAN' },
    ],
    cells: [
      // 2x2 merged block covering (1,1), (1,2), (2,1), (2,2)
      { row: 1, column: 1, rowSpan: 2, columnSpan: 2, value: '区域指标', style: 0 },
      { row: 1, column: 3, columnSpan: 2, value: '2026-04-01', style: 2 },
      { row: 2, column: 3, value: '销售额', style: 0 },
      { row: 2, column: 4, value: '达标', style: 0 },
      { row: 3, column: 1, value: '华东', style: 0 },
      { row: 3, column: 2, value: '上海', style: 0 },
      { row: 3, column: 3, value: 103974.7, style: 1 },
      { row: 3, column: 4, value: true, style: 3 },
    ],
    notices: [
      {
        code: 'UNMATCHED_LINK_GROUPS',
        message: '有 4 组数据在表里没有对应的行。合计格包含它们，按行相加的公式不包含。',
      },
      {
        code: 'EXTRA_NOTICE',
        message: '另一条补充说明。',
      },
    ],
    generatedAt: '2026-12-25T11:22:33Z',
  } satisfies ReportResult,
  FIXTURE_MARKER,
)
