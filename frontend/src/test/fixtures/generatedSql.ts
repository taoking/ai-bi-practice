// `GeneratedSql` fixtures (openapi.yaml, PRD US-94) for unit tests only.
// Never imported by production code (verified by `npm run check:dist`).
import type { GeneratedSql } from '../../api/types'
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

/** As returned by the dashboard endpoint for a chart that `f_order_date` does not apply to. */
export const dashboardGeneratedSql = markFixture({
  ...generatedSql,
  ignoredFilterIds: ['f_order_date'],
} satisfies GeneratedSql, FIXTURE_MARKER)
