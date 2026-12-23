// Query results matching docs/03-设计/spec-samples (dataset 1 in dataset-fixture.json).
// Specs themselves are not copied here: tests read them from spec-samples directly.
import type { QueryResult } from '../../api/types'
import { markFixture } from './marker'

/** Found by `npm run check:dist` if any of this data reaches a production build (marker.ts). */
export const FIXTURE_MARKER = '__BI_FIXTURE__:queryResults'

/** Result for spec-samples/valid/bar-region-amount.json: SUM(amount) by region. */
export const barRegionAmount = markFixture({
  columns: [
    { key: 'd0', kind: 'DIMENSION', fieldId: 101, label: '区域', dataType: 'STRING' },
    {
      key: 'm0',
      kind: 'MEASURE',
      fieldId: 104,
      label: '金额',
      dataType: 'DECIMAL',
      aggregation: 'SUM',
    },
  ],
  rows: [
    ['华东', 12890.5],
    ['华北', 9800],
    ['华南', 7650.25],
    [null, 120],
  ],
  rowCount: 4,
  truncated: false,
  limit: 1000,
} satisfies QueryResult, FIXTURE_MARKER)

/** An empty result (no rows), e.g. a filter that matches nothing. */
export const emptyResult = markFixture({
  columns: [
    { key: 'd0', kind: 'DIMENSION', fieldId: 101, label: '区域', dataType: 'STRING' },
    {
      key: 'm0',
      kind: 'MEASURE',
      fieldId: 104,
      label: '金额',
      dataType: 'DECIMAL',
      aggregation: 'SUM',
    },
  ],
  rows: [],
  rowCount: 0,
  truncated: false,
  limit: 1000,
} satisfies QueryResult, FIXTURE_MARKER)

/** Result for spec-samples/valid/table-aggregate.json: SUM(amount), AVG(quantity) by region, SUM desc. */
export const tableAggregate = markFixture({
  columns: [
    { key: 'd0', kind: 'DIMENSION', fieldId: 101, label: '区域', dataType: 'STRING' },
    { key: 'm0', kind: 'MEASURE', fieldId: 104, label: '金额', dataType: 'DECIMAL', aggregation: 'SUM' },
    { key: 'm1', kind: 'MEASURE', fieldId: 105, label: '数量', dataType: 'DECIMAL', aggregation: 'AVG' },
  ],
  rows: [
    ['华东', 12890.5, 3.3333333333],
    ['华北', 9800, 2],
    ['华南', 7650.25, null],
    [null, 120, 1.5],
  ],
  rowCount: 4,
  truncated: false,
  limit: 1000,
} satisfies QueryResult, FIXTURE_MARKER)

/**
 * Result for spec-samples/valid/table-detail.json (`limit` 100), cut down to 3 rows with
 * `truncated: true` so tests see the US-25 notice. The UNKNOWN column (`payload`) is always null.
 */
export const tableDetailTruncated = markFixture({
  columns: [
    { key: 'c0', kind: 'COLUMN', fieldId: 101, label: '区域', dataType: 'STRING' },
    { key: 'c1', kind: 'COLUMN', fieldId: 102, label: '下单日期', dataType: 'DATE' },
    { key: 'c2', kind: 'COLUMN', fieldId: 108, label: '备注', dataType: 'STRING' },
    { key: 'c3', kind: 'COLUMN', fieldId: 107, label: 'payload', dataType: 'UNKNOWN' },
  ],
  rows: [
    ['华南', '2026-01-03', '<b>加急</b>', null],
    ['华东', '2026-01-01', null, null],
    ['华北', '2026-01-02', '普通', null],
  ],
  rowCount: 3,
  truncated: true,
  limit: 3,
} satisfies QueryResult, FIXTURE_MARKER)

/**
 * Result for spec-samples/valid/line-month-series.json: SUM(amount) by month and region, date
 * ascending. 华南 has no row for 2026-02 (the line breaks there, US-44).
 */
export const lineMonthSeries = markFixture({
  columns: [
    { key: 'd0', kind: 'DIMENSION', fieldId: 102, label: '下单日期', dataType: 'DATE', timeGrain: 'MONTH' },
    { key: 's0', kind: 'SERIES', fieldId: 101, label: '区域', dataType: 'STRING' },
    { key: 'm0', kind: 'MEASURE', fieldId: 104, label: '金额', dataType: 'DECIMAL', aggregation: 'SUM' },
  ],
  rows: [
    ['2026-01-01', '华东', 4200.5],
    ['2026-01-01', '华北', 3100],
    ['2026-01-01', '华南', 2650.25],
    ['2026-02-01', '华东', 3890],
    ['2026-02-01', '华北', 2900],
    ['2026-03-01', '华东', 4800],
    ['2026-03-01', '华北', 3800],
    ['2026-03-01', '华南', 5000],
  ],
  rowCount: 8,
  truncated: false,
  limit: 1000,
} satisfies QueryResult, FIXTURE_MARKER)

/** Result for spec-samples/valid/kpi-target.json: SUM(amount) of paid orders (target 100000). */
export const kpiTarget = markFixture({
  columns: [{ key: 'm0', kind: 'MEASURE', fieldId: 104, label: '金额', dataType: 'DECIMAL', aggregation: 'SUM' }],
  rows: [[86543.21]],
  rowCount: 1,
  truncated: false,
  limit: 1,
} satisfies QueryResult, FIXTURE_MARKER)

/** Result for spec-samples/valid/pie-region.json: SUM(quantity) by region, limit 50. */
export const pieRegionQuantity = markFixture({
  columns: [
    { key: 'd0', kind: 'DIMENSION', fieldId: 101, label: '区域', dataType: 'STRING' },
    {
      key: 'm0',
      kind: 'MEASURE',
      fieldId: 105,
      label: '数量',
      dataType: 'INTEGER',
      aggregation: 'SUM',
    },
  ],
  rows: [
    ['华东', 520],
    ['华北', 310],
    ['华南', 160],
    [null, 10],
  ],
  rowCount: 4,
  truncated: false,
  limit: 50,
} satisfies QueryResult, FIXTURE_MARKER)

/**
 * Result for spec-samples/valid/pivot-partial-options.json: SUM(amount) by region and note × month,
 * with totals but no subtotals. 华东 / 普通 has no orders in 2026-02; the amounts of 华南 are empty.
 */
export const pivotRegionMonth = markFixture({
  columns: [
    { key: 'd0', kind: 'DIMENSION', fieldId: 101, label: '区域', dataType: 'STRING' },
    { key: 'd1', kind: 'DIMENSION', fieldId: 108, label: '备注', dataType: 'STRING' },
    { key: 's0', kind: 'SERIES', fieldId: 102, label: '下单日期', dataType: 'DATE', timeGrain: 'MONTH' },
    { key: 'm0', kind: 'MEASURE', fieldId: 104, label: '金额', dataType: 'DECIMAL', aggregation: 'SUM' },
  ],
  rows: [
    ['华东', '加急', '2026-01-01', 4200.5],
    ['华东', '加急', '2026-02-01', 3890],
    ['华东', '普通', '2026-01-01', 4800],
    ['华南', '普通', '2026-02-01', null],
  ],
  rowCount: 4,
  truncated: false,
  limit: 10000,
  totals: [
    { rowDimensionCount: 0, bySeries: true, truncated: false, rows: [['2026-01-01', 9000.5], ['2026-02-01', 3890]] },
    {
      rowDimensionCount: 2,
      bySeries: false,
      truncated: false,
      rows: [
        ['华东', '加急', 8090.5],
        ['华东', '普通', 4800],
        ['华南', '普通', null],
      ],
    },
    { rowDimensionCount: 0, bySeries: false, truncated: false, rows: [[12890.5]] },
  ],
} satisfies QueryResult, FIXTURE_MARKER)
