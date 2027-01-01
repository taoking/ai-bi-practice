// `GeneratedSql` and `ReportSql` fixtures (openapi.yaml, PRD US-94) for unit tests only.
// Never imported by production code (verified by `npm run check:dist`).
import type { GeneratedSql, ReportSql } from '../../api/types'
import { markFixture } from './marker'

/** Found by `npm run check:dist` if any of this data reaches a production build (marker.ts). */
export const FIXTURE_MARKER = '__BI_FIXTURE__:generatedSql'

/** As returned by the chart endpoints: no `ignoredFilterIds`. */
export const generatedSql = markFixture({
  sql: 'SELECT t."region" AS "c0", SUM(t."amount") AS "c1"\nFROM "sample"."orders" t\nWHERE t."region" LIKE ? ESCAPE \'!\' AND t."id" = ?\nGROUP BY t."region"\nLIMIT 1001',
  params: [
    { index: 1, type: 'STRING', value: '%50!%%' },
    { index: 2, type: 'INTEGER', value: '9007199254740993' },
  ],
  datasourceType: 'POSTGRESQL',
  timezone: 'Asia/Shanghai',
  limit: 1000,
  sqlSha256: '0123456789abcdef',
} satisfies GeneratedSql, FIXTURE_MARKER)

/** For a pivot table with 2 rows, 1 column dimension and all totals on: 5 more statements. */
export const pivotGeneratedSql = markFixture({
  ...generatedSql,
  sql: 'SELECT finest',
  additionalStatements: [
    { rowDimensionCount: 0, bySeries: true, limit: 200 },
    { rowDimensionCount: 2, bySeries: false, limit: 1000 },
    { rowDimensionCount: 1, bySeries: true, limit: 1000 },
    { rowDimensionCount: 1, bySeries: false, limit: 1000 },
    { rowDimensionCount: 0, bySeries: false, limit: 1000 },
  ].map((level, i) => ({
    ...level,
    sql: `SELECT level ${i + 1}`,
    params: [{ index: 1, type: 'STRING' as const, value: `value ${i + 1}` }],
    sqlSha256: String(i + 1).repeat(16),
  })),
} satisfies GeneratedSql, FIXTURE_MARKER)

/** As returned by the dashboard endpoint for a chart that `f_order_date` does not apply to. */
export const dashboardGeneratedSql = markFixture({
  ...generatedSql,
  ignoredFilterIds: ['f_order_date'],
} satisfies GeneratedSql, FIXTURE_MARKER)

/** 3 sources in 2 datasources: two to be aligned in A3, one that no cell uses. */
export const reportSql = markFixture({
  limit: 10000,
  sources: [
    {
      sourceId: 's1', name: '本月', datasourceId: 1, datasourceType: 'POSTGRESQL', timezone: 'Asia/Shanghai',
      statements: [
        {
          kind: 'AGGREGATES', groupCells: [], cells: [{ cellId: 'c5', row: 5, column: 3 }],
          sql: 'SELECT SUM(t."amount") FROM "orders" t', params: [], sqlSha256: '1'.repeat(16),
        },
        {
          kind: 'AGGREGATES', groupCells: [{ cellId: 'a3', row: 3, column: 1 }], cells: [],
          sql: 'SELECT t."region" FROM "orders" t WHERE t."region" = ?', params: [{ index: 1, type: 'STRING', value: '华东' }],
          sqlSha256: '2'.repeat(16),
        },
        {
          kind: 'DETAIL', groupCells: [], cells: [{ cellId: 'b4', row: 4, column: 2 }, { cellId: 'aa4', row: 4, column: 27 }],
          sql: 'SELECT detail', params: [], sqlSha256: '3'.repeat(16),
        },
      ],
    },
    {
      sourceId: 's2', name: '上月', datasourceId: 1, datasourceType: 'POSTGRESQL', timezone: 'Asia/Shanghai',
      statements: [
        {
          kind: 'UNIQUE_VALUE',
          groupCells: [{ cellId: 'a3', row: 3, column: 1 }, { cellId: 'b3', row: 3, column: 2 }],
          cells: [{ cellId: 'd3', row: 3, column: 4 }], sql: 'SELECT unique', params: [], sqlSha256: '4'.repeat(16),
        },
      ],
    },
    {
      sourceId: 's3', name: '目标', datasourceId: 7, datasourceType: 'MYSQL', timezone: 'UTC', statements: [],
    },
  ],
  alignments: [{ groupCell: { cellId: 'a3', row: 3, column: 1 }, sourceIds: ['s1', 's2'] }],
} satisfies ReportSql, FIXTURE_MARKER)
