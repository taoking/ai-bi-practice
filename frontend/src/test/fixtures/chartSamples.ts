// The charts of the G3 sample page (`npm run dev:fixtures`, views/dev/ChartSamplesView.vue;
// Sprint-2 §1): a spec from docs/03-设计/spec-samples/valid/ with its query result. The specs are
// copied because the dev server does not serve files outside frontend/; fixtures.spec.ts checks
// they still equal the samples.
import type { ChartSpec, QueryResult } from '../../api/types'
import { markFixture } from './marker'
import { barRegionAmount, kpiTarget, lineMonthSeries, pieRegionQuantity, pivotRegionMonth, tableAggregate } from './queryResults'

/** Found by `npm run check:dist` if any of this data reaches a production build (marker.ts). */
export const FIXTURE_MARKER = '__BI_FIXTURE__:chartSamples'

export interface ChartSample {
  /** File name in spec-samples/valid/, without `.json`. */
  sample: string
  title: string
  spec: ChartSpec
  result: QueryResult
}

export const chartSamples = markFixture<ChartSample[]>(
  [
    {
      sample: 'table-aggregate',
      title: '汇总表：各区域金额与平均数量',
      spec: {
        specVersion: 1,
        datasetId: 1,
        chartType: 'TABLE',
        mode: 'AGGREGATE',
        dimensions: [{ fieldId: 101 }],
        measures: [
          { fieldId: 104, aggregation: 'SUM' },
          { fieldId: 105, aggregation: 'AVG' },
        ],
        sorts: [{ fieldId: 104, aggregation: 'SUM', direction: 'DESC' }],
      },
      result: tableAggregate,
    },
    {
      sample: 'bar-region-amount',
      title: '柱状图：各区域销售额',
      spec: {
        specVersion: 1,
        datasetId: 1,
        chartType: 'BAR',
        dimensions: [{ fieldId: 101 }],
        measures: [{ fieldId: 104, aggregation: 'SUM' }],
        options: { orientation: 'VERTICAL', stacking: 'GROUPED', showLegend: true, showLabels: false },
      },
      result: barRegionAmount,
    },
    {
      sample: 'line-month-series',
      title: '折线图：各区域每月销售额',
      spec: {
        specVersion: 1,
        datasetId: 1,
        chartType: 'LINE',
        dimensions: [{ fieldId: 102, timeGrain: 'MONTH' }],
        series: [{ fieldId: 101 }],
        measures: [{ fieldId: 104, aggregation: 'SUM' }],
        filters: [{ fieldId: 102, operator: 'BETWEEN', values: ['2026-01-01', '2026-03-31'] }],
        sorts: [{ fieldId: 102, direction: 'ASC' }],
      },
      result: lineMonthSeries,
    },
    {
      sample: 'kpi-target',
      title: '指标卡：已付款金额与目标',
      spec: {
        specVersion: 1,
        datasetId: 1,
        chartType: 'KPI',
        measures: [{ fieldId: 104, aggregation: 'SUM' }],
        filters: [{ fieldId: 106, operator: 'EQ', values: [true] }],
        options: { target: 100000 },
      },
      result: kpiTarget,
    },
    {
      sample: 'pie-region',
      title: '饼图：各区域数量占比',
      spec: {
        specVersion: 1,
        datasetId: 1,
        chartType: 'PIE',
        dimensions: [{ fieldId: 101 }],
        measures: [{ fieldId: 105, aggregation: 'SUM' }],
        limit: 50,
        options: { donut: true, showPercent: true },
      },
      result: pieRegionQuantity,
    },
    {
      sample: 'pivot-partial-options',
      title: '透视表：各区域、备注每月的金额',
      spec: {
        specVersion: 1,
        datasetId: 1,
        chartType: 'PIVOT',
        dimensions: [{ fieldId: 101 }, { fieldId: 108 }],
        series: [{ fieldId: 102, timeGrain: 'MONTH' }],
        measures: [{ fieldId: 104, aggregation: 'SUM' }],
        options: { showSubtotals: false },
      },
      result: pivotRegionMonth,
    },
  ],
  FIXTURE_MARKER,
)
