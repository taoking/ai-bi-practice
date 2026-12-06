// Dataset 1 of docs/03-设计/spec-samples/dataset-fixture.json as a full `Dataset`, for the chart
// editor's field zone (#102). Ids, column names, types, roles, default aggregations and `hidden`
// match the JSON (checked in __tests__/fixtures.spec.ts); display names and the rest are added.
// Sprint 3 replaces this with GET /api/datasets/{id}. Below it: fixtures of the dataset pages (#145).
import type { Dataset, DatasetField, DatasetPage, DatasetSummary, QueryResult } from '../../api/types'
import { markFixture } from './marker'

/** Found by `npm run check:dist` if any of this data reaches a production build (marker.ts). */
export const FIXTURE_MARKER = '__BI_FIXTURE__:datasets'

const ordersFields = [
  {
    id: 101,
    columnName: 'region',
    ordinal: 1,
    dataType: 'STRING',
    displayName: '区域',
    role: 'DIMENSION',
    defaultAggregation: null,
    hidden: false,
  },
  {
    id: 102,
    columnName: 'order_date',
    ordinal: 2,
    dataType: 'DATE',
    displayName: '下单日期',
    role: 'DIMENSION',
    defaultAggregation: null,
    hidden: false,
  },
  {
    id: 103,
    columnName: 'created_at',
    ordinal: 3,
    dataType: 'DATETIME',
    displayName: '创建时间',
    role: 'DIMENSION',
    defaultAggregation: null,
    hidden: false,
  },
  {
    id: 104,
    columnName: 'amount',
    ordinal: 4,
    dataType: 'DECIMAL',
    displayName: '金额',
    role: 'MEASURE',
    defaultAggregation: 'SUM',
    hidden: false,
  },
  {
    id: 105,
    columnName: 'quantity',
    ordinal: 5,
    dataType: 'INTEGER',
    displayName: '数量',
    role: 'MEASURE',
    defaultAggregation: 'SUM',
    hidden: false,
  },
  {
    id: 106,
    columnName: 'is_paid',
    ordinal: 6,
    dataType: 'BOOLEAN',
    displayName: '是否已付款',
    role: 'DIMENSION',
    defaultAggregation: null,
    hidden: false,
  },
  {
    id: 107,
    columnName: 'payload',
    ordinal: 7,
    dataType: 'UNKNOWN',
    displayName: '原始报文',
    role: 'DIMENSION',
    defaultAggregation: null,
    hidden: true,
  },
  {
    id: 108,
    columnName: '备注 note',
    ordinal: 8,
    dataType: 'STRING',
    displayName: '备注',
    role: 'DIMENSION',
    defaultAggregation: null,
    hidden: false,
  },
] satisfies DatasetField[]

export const ordersDataset = markFixture({
  id: 1,
  name: '订单',
  kind: 'TABLE',
  datasourceId: 1,
  datasourceName: '示例库（只读）',
  datasourceType: 'POSTGRESQL',
  source: { schema: 'sample', table: 'orders' },
  fields: ordersFields,
  ownerId: 1,
  ownerName: '管理员',
  version: 0,
  createdAt: '2026-11-30T08:20:00Z',
  updatedAt: '2026-11-30T08:20:00Z',
} satisfies Dataset, FIXTURE_MARKER)

// ---- Dataset pages (#145) ----

/**
 * sample.products as created by the EDITOR (user 2) with the US-30 defaults: display name = column
 * name, numeric types MEASURE + SUM, others DIMENSION, UNKNOWN hidden. Columns as in
 * metadata.ts `productColumns`.
 */
export const productsDataset = markFixture({
  id: 2,
  name: 'products',
  kind: 'TABLE',
  datasourceId: 1,
  datasourceName: '示例库（只读）',
  datasourceType: 'POSTGRESQL',
  source: { schema: 'sample', table: 'products' },
  fields: [
    { id: 201, columnName: 'product_code', ordinal: 1, dataType: 'STRING', displayName: 'product_code', role: 'DIMENSION', defaultAggregation: null, hidden: false },
    { id: 202, columnName: 'product_name', ordinal: 2, dataType: 'STRING', displayName: 'product_name', role: 'DIMENSION', defaultAggregation: null, hidden: false },
    { id: 203, columnName: 'category', ordinal: 3, dataType: 'STRING', displayName: 'category', role: 'DIMENSION', defaultAggregation: null, hidden: false },
    { id: 204, columnName: 'unit_price', ordinal: 4, dataType: 'DECIMAL', displayName: 'unit_price', role: 'MEASURE', defaultAggregation: 'SUM', hidden: false },
    { id: 205, columnName: 'is_active', ordinal: 5, dataType: 'BOOLEAN', displayName: 'is_active', role: 'DIMENSION', defaultAggregation: null, hidden: false },
    { id: 206, columnName: 'launched_on', ordinal: 6, dataType: 'DATE', displayName: 'launched_on', role: 'DIMENSION', defaultAggregation: null, hidden: false },
    { id: 207, columnName: '备注 note', ordinal: 7, dataType: 'STRING', displayName: '备注 note', role: 'DIMENSION', defaultAggregation: null, hidden: false, description: null },
    { id: 208, columnName: 'spec_json', ordinal: 8, dataType: 'UNKNOWN', displayName: 'spec_json', role: 'DIMENSION', defaultAggregation: null, hidden: true },
  ],
  ownerId: 2,
  ownerName: '编辑者',
  version: 3,
  createdAt: '2026-12-01T03:00:00Z',
  updatedAt: '2026-12-02T09:15:00Z',
} satisfies Dataset, FIXTURE_MARKER)

/** Summary of a dataset as the list returns it. */
function summary(d: Dataset): DatasetSummary {
  return {
    id: d.id,
    name: d.name,
    kind: d.kind,
    datasourceId: d.datasourceId,
    datasourceName: d.datasourceName,
    source: d.source,
    fieldCount: d.fields.length,
    ownerId: d.ownerId,
    ownerName: d.ownerName,
    version: d.version,
    createdAt: d.createdAt,
    updatedAt: d.updatedAt,
  }
}

/** Newest first (the default `updatedAt,desc`): products (EDITOR's), orders (ADMIN's). */
export const datasetPage = markFixture({
  items: [summary(productsDataset), summary(ordersDataset)],
  page: 1,
  size: 20,
  total: 2,
} satisfies DatasetPage, FIXTURE_MARKER)

/**
 * Preview of ordersDataset (US-32): the visible fields only (`payload` is hidden), headers are the
 * display names, rows in database order. Cut down to 2 rows with `truncated: true` so tests see
 * the US-25 notice.
 */
export const ordersPreview = markFixture({
  columns: ordersFields
    .filter((f) => !f.hidden)
    .map((f, i) => ({ key: `c${i}`, kind: 'COLUMN' as const, fieldId: f.id, label: f.displayName, dataType: f.dataType })),
  rows: [
    ['华东', '2026-01-05', '2026-01-05T09:30:00', 1200.5, 3, true, null],
    ['华北', '2026-01-06', '2026-01-06T14:00:00', 88, 1, false, '加急'],
  ],
  rowCount: 2,
  truncated: true,
  limit: 2,
} satisfies QueryResult, FIXTURE_MARKER)

// ---- SQL dataset pages (#187, US-33) ----

const sqlOrdersFields = [
  {
    id: 301,
    columnName: 'region',
    ordinal: 1,
    dataType: 'STRING',
    displayName: '区域',
    role: 'DIMENSION',
    defaultAggregation: null,
    hidden: false,
  },
  {
    id: 302,
    columnName: 'total_amount',
    ordinal: 2,
    dataType: 'DECIMAL',
    displayName: '总金额',
    role: 'MEASURE',
    defaultAggregation: 'SUM',
    hidden: false,
  },
  {
    id: 303,
    columnName: 'order_count',
    ordinal: 3,
    dataType: 'INTEGER',
    displayName: '订单数',
    role: 'MEASURE',
    defaultAggregation: 'SUM',
    hidden: false,
  },
] satisfies DatasetField[]

/** SQL dataset as returned to ADMIN (includes `sql` text; `source` is null). */
export const sqlOrdersDataset = markFixture({
  id: 3,
  name: '各区域订单汇总',
  description: '按区域统计总金额与订单数',
  kind: 'SQL',
  datasourceId: 1,
  datasourceName: '示例库（只读）',
  datasourceType: 'POSTGRESQL',
  source: null,
  sql: 'SELECT region, SUM(amount) AS total_amount, COUNT(*) AS order_count FROM sample.orders GROUP BY region',
  fields: sqlOrdersFields,
  ownerId: 1,
  ownerName: '管理员',
  version: 2,
  createdAt: '2026-12-04T10:00:00Z',
  updatedAt: '2026-12-05T11:30:00Z',
} satisfies Dataset, FIXTURE_MARKER)

/** Same SQL dataset as returned to EDITOR: `sql` field is omitted by the backend (US-33). */
export const sqlOrdersDatasetForEditor = markFixture({
  id: 3,
  name: '各区域订单汇总',
  description: '按区域统计总金额与订单数',
  kind: 'SQL',
  datasourceId: 1,
  datasourceName: '示例库（只读）',
  datasourceType: 'POSTGRESQL',
  source: null,
  fields: sqlOrdersFields,
  ownerId: 1,
  ownerName: '管理员',
  version: 2,
  createdAt: '2026-12-04T10:00:00Z',
  updatedAt: '2026-12-05T11:30:00Z',
} satisfies Dataset, FIXTURE_MARKER)

/** Summary of `sqlOrdersDataset` as returned in list pages (`kind: 'SQL'`, `source: null`). */
export const sqlOrdersSummary = markFixture(summary(sqlOrdersDataset), FIXTURE_MARKER)

/** Dry-run result of `sqlOrdersDataset`: column headers are SQL column names with `fieldId: null`. */
export const sqlDryRunResult = markFixture({
  columns: [
    { key: 'c0', kind: 'COLUMN', fieldId: null, label: 'region', dataType: 'STRING' },
    { key: 'c1', kind: 'COLUMN', fieldId: null, label: 'total_amount', dataType: 'DECIMAL' },
    { key: 'c2', kind: 'COLUMN', fieldId: null, label: 'order_count', dataType: 'INTEGER' },
  ],
  rows: [
    ['华东', 12000.5, 42],
    ['华北', 8800, 19],
  ],
  rowCount: 2,
  truncated: false,
  limit: 100,
} satisfies QueryResult, FIXTURE_MARKER)
