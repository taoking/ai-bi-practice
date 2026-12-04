// Fixed metadata data for unit tests (架构 §3.1 "mock"): sync states, the schema tree and table
// preview of the sample database (sample-data/pg/10-schema-and-data.sql, US-18), plus an
// `archive` schema so the tree has more than one. Bound to generated types with `satisfies`.
import type { Datasource, DatasourceSync, QueryResult, SourceColumn, SourceTableList } from '../../api/types'
import { readerDatasource } from './datasources'
import { markFixture } from './marker'

/** Found by `npm run check:dist` if any of this data reaches a production build (marker.ts). */
export const FIXTURE_MARKER = '__BI_FIXTURE__:metadata'

// ---- Sync states (US-16) ----

export const neverSync = markFixture({ status: 'NEVER', truncated: false } satisfies DatasourceSync, FIXTURE_MARKER)

export const runningSync = markFixture({
  status: 'RUNNING',
  startedAt: '2026-12-01T02:00:00Z',
  lastSucceededAt: '2026-11-30T08:11:00Z',
  tableCount: 5,
  columnCount: 31,
  truncated: false,
} satisfies DatasourceSync, FIXTURE_MARKER)

export const succeededSync = markFixture({
  status: 'SUCCEEDED',
  startedAt: '2026-12-01T02:00:00Z',
  finishedAt: '2026-12-01T02:00:03Z',
  lastSucceededAt: '2026-12-01T02:00:03Z',
  tableCount: 6,
  columnCount: 34,
  truncated: false,
} satisfies DatasourceSync, FIXTURE_MARKER)

/** More tables than the limit (5000): only the first 5000 were synced. */
export const truncatedSync = markFixture({
  status: 'SUCCEEDED',
  startedAt: '2026-12-01T02:00:00Z',
  finishedAt: '2026-12-01T02:01:40Z',
  lastSucceededAt: '2026-12-01T02:01:40Z',
  tableCount: 5000,
  columnCount: 61234,
  truncated: true,
} satisfies DatasourceSync, FIXTURE_MARKER)

export const failedSync = markFixture({
  status: 'FAILED',
  startedAt: '2026-12-01T03:00:00Z',
  finishedAt: '2026-12-01T03:00:10Z',
  lastSucceededAt: '2026-12-01T02:00:03Z',
  tableCount: 6,
  columnCount: 34,
  truncated: false,
  errorMessage: '连接数据源超时',
} satisfies DatasourceSync, FIXTURE_MARKER)

/** The read-only sample datasource after a successful sync. */
export const syncedDatasource = markFixture({ ...readerDatasource, sync: succeededSync } satisfies Datasource, FIXTURE_MARKER)

// ---- Schema tree (US-16) ----

/** Sorted by schema, then table name (as the API returns them). */
export const sampleTables = markFixture({
  items: [
    { schema: 'archive', name: 'sales_orders_2024', type: 'TABLE' },
    { schema: 'sample', name: 'feedback', type: 'TABLE' },
    { schema: 'sample', name: 'products', type: 'TABLE' },
    { schema: 'sample', name: 'regions', type: 'TABLE' },
    { schema: 'sample', name: 'sales_orders', type: 'TABLE' },
    { schema: 'sample', name: 'slow_view', type: 'VIEW' },
  ],
  total: 6,
  truncated: false,
} satisfies SourceTableList, FIXTURE_MARKER)

export const productColumns = markFixture([
  { name: 'product_code', ordinal: 1, dbType: 'varchar', dataType: 'STRING', nullable: false },
  { name: 'product_name', ordinal: 2, dbType: 'varchar', dataType: 'STRING', nullable: false },
  { name: 'category', ordinal: 3, dbType: 'varchar', dataType: 'STRING', nullable: false },
  { name: 'unit_price', ordinal: 4, dbType: 'numeric', dataType: 'DECIMAL', nullable: false },
  { name: 'is_active', ordinal: 5, dbType: 'bool', dataType: 'BOOLEAN', nullable: false },
  { name: 'launched_on', ordinal: 6, dbType: 'date', dataType: 'DATE', nullable: true },
  { name: '备注 note', ordinal: 7, dbType: 'varchar', dataType: 'STRING', nullable: true },
  { name: 'spec_json', ordinal: 8, dbType: 'jsonb', dataType: 'UNKNOWN', nullable: true },
] satisfies SourceColumn[], FIXTURE_MARKER)

// ---- Table preview (US-17, US-25) ----

/**
 * Preview of sample.products, cut down to 3 rows with `truncated: true` (the real preview has
 * `limit` 100) so tests see the US-25 notice. `spec_json` is UNKNOWN, so its values are null.
 */
export const productsPreview = markFixture({
  columns: [
    { key: 'c0', kind: 'COLUMN', fieldId: null, label: 'product_code', dataType: 'STRING' },
    { key: 'c1', kind: 'COLUMN', fieldId: null, label: 'product_name', dataType: 'STRING' },
    { key: 'c2', kind: 'COLUMN', fieldId: null, label: 'unit_price', dataType: 'DECIMAL' },
    { key: 'c3', kind: 'COLUMN', fieldId: null, label: 'is_active', dataType: 'BOOLEAN' },
    { key: 'c4', kind: 'COLUMN', fieldId: null, label: 'launched_on', dataType: 'DATE' },
    { key: 'c5', kind: 'COLUMN', fieldId: null, label: 'spec_json', dataType: 'UNKNOWN' },
  ],
  rows: [
    ['P001', '笔记本 A', 4999, true, '2024-03-01', null],
    ['P002', '鼠标 "无线"', 89.9, true, null, null],
    ['P003', '100% 纯棉_T恤', 59.5, false, '2025-12-29', null],
  ],
  rowCount: 3,
  truncated: true,
  limit: 3,
} satisfies QueryResult, FIXTURE_MARKER)

/** Preview of sample.regions: all 5 rows, not truncated. */
export const regionsPreview = markFixture({
  columns: [
    { key: 'c0', kind: 'COLUMN', fieldId: null, label: 'region_code', dataType: 'STRING' },
    { key: 'c1', kind: 'COLUMN', fieldId: null, label: 'region_name', dataType: 'STRING' },
    { key: 'c2', kind: 'COLUMN', fieldId: null, label: 'manager', dataType: 'STRING' },
    { key: 'c3', kind: 'COLUMN', fieldId: null, label: 'opened_on', dataType: 'DATE' },
  ],
  rows: [
    ['EAST', '华东', '王 经理', '2019-03-01'],
    ['NORTH', '华北', '李经理', '2019-06-15'],
    ['SOUTH', '华南', null, '2020-01-01'],
    ['CENTRAL', '华中', '赵 "老" 经理', '2021-09-30'],
    ['WEST', '西部', "O'Hara", '2022-12-31'],
  ],
  rowCount: 5,
  truncated: false,
  limit: 100,
} satisfies QueryResult, FIXTURE_MARKER)
