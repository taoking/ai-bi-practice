// Saved charts (openapi.yaml `Chart`, `ChartSummary`, `ChartPage`), for the chart editor (#146)
// and the chart list / view / CRUD pages (#148).
import type { Chart, ChartPage, ChartSummary } from '../../api/types'
import { markFixture } from './marker'

/** Found by `npm run check:dist` if any of this data reaches a production build (marker.ts). */
export const FIXTURE_MARKER = '__BI_FIXTURE__:charts'

/** "各区域销售额" on the orders dataset (datasets.ts `ordersDataset`), owned by the EDITOR (user 2). */
export const savedBarChart = markFixture({
  id: 7,
  name: '各区域销售额',
  description: null,
  chartType: 'BAR',
  datasetId: 1,
  datasetName: '订单',
  spec: {
    specVersion: 1,
    datasetId: 1,
    chartType: 'BAR',
    dimensions: [{ fieldId: 101 }],
    measures: [{ fieldId: 104, aggregation: 'SUM' }],
    series: [],
    filters: [{ fieldId: 106, operator: 'EQ', values: [true] }],
    sorts: [{ fieldId: 104, aggregation: 'SUM', direction: 'DESC' }],
    limit: 20,
    options: { orientation: 'HORIZONTAL', stacking: 'GROUPED', showLegend: false, showLabels: true },
  },
  visibility: 'ALL_USERS',
  ownerId: 2,
  ownerName: '编辑者',
  version: 3,
  createdAt: '2026-12-01T08:00:00Z',
  updatedAt: '2026-12-02T09:30:00Z',
} satisfies Chart, FIXTURE_MARKER)

/** A table chart owned by ADMIN (user 1), used to verify owner checks and client-side table sorting. */
export const savedTableChart = markFixture({
  id: 8,
  name: '订单明细表',
  description: '管理员创建的明细表',
  chartType: 'TABLE',
  datasetId: 1,
  datasetName: '订单',
  spec: {
    specVersion: 1,
    datasetId: 1,
    chartType: 'TABLE',
    mode: 'DETAIL',
    columns: [{ fieldId: 101 }, { fieldId: 102 }, { fieldId: 108 }, { fieldId: 107 }],
    dimensions: [],
    measures: [],
    filters: [],
    sorts: [],
    limit: 100,
    options: { pageSize: 20 },
  },
  visibility: 'ALL_USERS',
  ownerId: 1,
  ownerName: '管理员',
  version: 1,
  createdAt: '2026-12-01T06:00:00Z',
  updatedAt: '2026-12-02T10:00:00Z',
} satisfies Chart, FIXTURE_MARKER)

function toSummary(c: Chart): ChartSummary {
  const { spec: _spec, ...summary } = c
  void _spec
  return summary
}

export const chartPage = markFixture({
  items: [toSummary(savedTableChart), toSummary(savedBarChart)],
  page: 1,
  size: 20,
  total: 2,
} satisfies ChartPage, FIXTURE_MARKER)
