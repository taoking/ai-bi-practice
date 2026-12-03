// Dataset 1 of docs/03-设计/spec-samples/dataset-fixture.json as a full `Dataset`, for the chart
// editor's field zone (#102). Ids, column names, types, roles, default aggregations and `hidden`
// match the JSON (checked in __tests__/fixtures.spec.ts); display names and the rest are added.
// Sprint 3 replaces this with GET /api/datasets/{id}.
import type { Dataset, DatasetField } from '../../api/types'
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
