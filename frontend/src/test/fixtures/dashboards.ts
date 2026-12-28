// Dashboard fixtures (openapi.yaml `Dashboard`, `DashboardSummary`, `DashboardPage`, `FieldValues`)
// for unit tests only. Never imported by production code (verified by `npm run check:dist`).
import type {
  Chart,
  Dashboard,
  DashboardFilter,
  DashboardPage,
  DashboardSummary,
  FieldValues,
} from '../../api/types'
import { markFixture } from './marker'

/** Found by `npm run check:dist` if any of this data reaches a production build (marker.ts). */
export const FIXTURE_MARKER = '__BI_FIXTURE__:dashboards'

export const regionFilter = markFixture({
  id: 'f_region',
  name: '区域',
  type: 'SELECT',
  multiple: true,
  datasetId: 1,
  fieldId: 101,
  excludedChartIds: [],
  defaultValues: [],
} satisfies DashboardFilter, FIXTURE_MARKER)

export const orderDateFilter = markFixture({
  id: 'f_order_date',
  name: '下单日期',
  type: 'DATE_RANGE',
  multiple: false,
  datasetId: 1,
  fieldId: 102,
  excludedChartIds: [8],
  defaultValues: ['2026-01-01', '2026-12-31'],
} satisfies DashboardFilter, FIXTURE_MARKER)

/** A chart on a second dataset (datasetId: 2) to verify dataset scoping of global filters. */
export const savedCustomersKpiChart = markFixture({
  id: 9,
  name: '客户总数',
  description: null,
  chartType: 'KPI',
  datasetId: 2,
  datasetName: '客户',
  spec: {
    specVersion: 1,
    datasetId: 2,
    chartType: 'KPI',
    measures: [{ fieldId: 201, aggregation: 'COUNT' }],
    filters: [],
    limit: 1,
    options: {},
  },
  visibility: 'ALL_USERS',
  ownerId: 1,
  ownerName: '管理员',
  version: 1,
  createdAt: '2026-12-01T07:00:00Z',
  updatedAt: '2026-12-02T07:00:00Z',
} satisfies Chart, FIXTURE_MARKER)

/** Owned by EDITOR (user 2). Contains bar chart #7 (ds 1), table chart #8 (ds 1), KPI chart #9 (ds 2). */
export const salesDashboard = markFixture({
  id: 10,
  name: '销售总览',
  description: '各区域与订单核心指标',
  layout: [
    { chartId: 7, x: 0, y: 0, w: 6, h: 4 },
    { chartId: 8, x: 6, y: 0, w: 6, h: 4 },
    { chartId: 9, x: 0, y: 4, w: 4, h: 3 },
  ],
  filters: [regionFilter, orderDateFilter],
  charts: [
    { id: 7, name: '各区域销售额', chartType: 'BAR', datasetId: 1, accessible: true, ownerId: 2, ownerName: '编辑者' },
    { id: 8, name: '订单明细表', chartType: 'TABLE', datasetId: 1, accessible: true, ownerId: 1, ownerName: '管理员' },
    { id: 9, name: '客户总数', chartType: 'KPI', datasetId: 2, accessible: true, ownerId: 1, ownerName: '管理员' },
  ],
  visibility: 'ALL_USERS',
  ownerId: 2,
  ownerName: '编辑者',
  version: 4,
  createdAt: '2026-12-01T08:00:00Z',
  updatedAt: '2026-12-03T10:00:00Z',
} satisfies Dashboard, FIXTURE_MARKER)

/** Owned by ADMIN (user 1) for ownership permission tests. */
export const adminDashboardSummary = markFixture({
  id: 11,
  name: '管理层周报',
  description: null,
  chartCount: 1,
  visibility: 'ALL_USERS',
  ownerId: 1,
  ownerName: '管理员',
  version: 1,
  createdAt: '2026-12-01T09:00:00Z',
  updatedAt: '2026-12-02T11:00:00Z',
} satisfies DashboardSummary, FIXTURE_MARKER)

export const editorDashboardSummary = markFixture({
  id: 10,
  name: '销售总览',
  description: '各区域与订单核心指标',
  chartCount: 3,
  visibility: 'ALL_USERS',
  ownerId: 2,
  ownerName: '编辑者',
  version: 4,
  createdAt: '2026-12-01T08:00:00Z',
  updatedAt: '2026-12-03T10:00:00Z',
} satisfies DashboardSummary, FIXTURE_MARKER)

export const dashboardPage = markFixture({
  items: [editorDashboardSummary, adminDashboardSummary],
  page: 1,
  size: 20,
  total: 2,
} satisfies DashboardPage, FIXTURE_MARKER)

export const regionFilterValues = markFixture({
  values: ['华东', '华北', '华南'],
  truncated: false,
} satisfies FieldValues, FIXTURE_MARKER)

export const truncatedFilterValues = markFixture({
  values: ['华东', '华北', '华南'],
  truncated: true,
} satisfies FieldValues, FIXTURE_MARKER)
