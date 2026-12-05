// Saved charts (openapi.yaml `Chart`), for the chart editor (#146) and later the chart pages (#148).
import type { Chart } from '../../api/types'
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
  ownerId: 2,
  ownerName: '编辑者',
  version: 3,
  createdAt: '2026-12-01T08:00:00Z',
  updatedAt: '2026-12-02T09:30:00Z',
} satisfies Chart, FIXTURE_MARKER)
