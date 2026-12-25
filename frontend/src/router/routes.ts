// Route table (架构 §3.2). Business pages are placeholders until their issues land.
import type { LocationQueryValue, RouteRecordRaw } from 'vue-router'
import type { Role } from '../api/types'

declare module 'vue-router' {
  interface RouteMeta {
    /** Reachable without logging in. */
    public?: boolean
    /**
     * Roles allowed in; others get the 403 page. Every non-public route sets it explicitly
     * (PRD §1), so a new route cannot become reachable by everyone by omission.
     */
    roles?: readonly Role[]
    /** Page title; also the menu label when `menu` is set. */
    title?: string
    /** Shown in the side menu (US-06) for the roles in `roles`. */
    menu?: boolean
  }
}

/** Default page per role (US-02); `/` redirects here. */
export const HOME_PATHS: Record<Role, string> = {
  ADMIN: '/datasources',
  EDITOR: '/charts',
  VIEWER: '/dashboards',
}

export const LOGIN_ROUTE = 'login'
export const HOME_ROUTE = 'home'
export const FORBIDDEN_ROUTE = 'forbidden'
export const NOT_FOUND_ROUTE = 'not-found'

const ALL: readonly Role[] = ['ADMIN', 'EDITOR', 'VIEWER']
const ADMIN: readonly Role[] = ['ADMIN']
const WRITERS: readonly Role[] = ['ADMIN', 'EDITOR']

const AppLayout = () => import('../layouts/AppLayout.vue')
const LoginView = () => import('../views/LoginView.vue')
const ForbiddenView = () => import('../views/ForbiddenView.vue')
const NotFoundView = () => import('../views/NotFoundView.vue')
const UserListView = () => import('../views/users/UserListView.vue')
const DatasourceListView = () => import('../views/datasources/DatasourceListView.vue')
const DatasourceFormView = () => import('../views/datasources/DatasourceFormView.vue')
const DatasourceDetailView = () => import('../views/datasources/DatasourceDetailView.vue')
const DatasetListView = () => import('../views/datasets/DatasetListView.vue')
const DatasetCreateView = () => import('../views/datasets/DatasetCreateView.vue')
const SqlDatasetCreateView = () => import('../views/datasets/SqlDatasetCreateView.vue')
const DatasetDetailView = () => import('../views/datasets/DatasetDetailView.vue')
const ChartListView = () => import('../views/charts/ChartListView.vue')
const ChartView = () => import('../views/charts/ChartView.vue')
const ChartEditorView = () => import('../views/charts/ChartEditorView.vue')
const DashboardListView = () => import('../views/dashboards/DashboardListView.vue')
const DashboardView = () => import('../views/dashboards/DashboardView.vue')
const ReportListView = () => import('../views/reports/ReportListView.vue')
const ReportView = () => import('../views/reports/ReportView.vue')
const ReportEditorView = () => import('../views/reports/ReportEditorView.vue')
const AuditLogView = () => import('../views/audit/AuditLogView.vue')
const Empty = { render: () => null }

const ID = ':id(\\d+)'

/** An ID from the query string (`?datasetId=3`); `undefined` when absent, repeated or not a positive integer. */
export function queryId(value: LocationQueryValue | LocationQueryValue[] | undefined): number | undefined {
  if (typeof value !== 'string' || !/^[1-9]\d{0,15}$/.test(value)) return undefined
  const id = Number(value)
  return Number.isSafeInteger(id) ? id : undefined
}

export const routes: RouteRecordRaw[] = [
  { path: '/login', name: LOGIN_ROUTE, component: LoginView, meta: { public: true, title: '登录' } },
  {
    path: '/',
    component: AppLayout,
    children: [
      // The guard replaces this with HOME_PATHS[role]; the component is never shown.
      { path: '', name: HOME_ROUTE, component: Empty, meta: { roles: ALL } },

      // Menu order follows US-06: 数据源、数据集、图表、仪表盘、报表、用户管理、审计日志.
      // EDITOR may read datasources (PRD §1) but browses them from the dataset pages, not here (US-06).
      { path: 'datasources', name: 'datasources', component: DatasourceListView, meta: { roles: ADMIN, title: '数据源', menu: true } },
      { path: 'datasources/new', name: 'datasource-new', component: DatasourceFormView, meta: { roles: ADMIN, title: '新建数据源' } },
      // Sync, schema tree and table preview (US-16, US-17). EDITOR sees the tree on the dataset pages.
      {
        path: `datasources/${ID}`,
        name: 'datasource-detail',
        component: DatasourceDetailView,
        props: (route) => ({ datasourceId: Number(route.params.id) }),
        meta: { roles: ADMIN, title: '数据源详情' },
      },
      {
        path: `datasources/${ID}/edit`,
        name: 'datasource-edit',
        component: DatasourceFormView,
        props: (route) => ({ datasourceId: Number(route.params.id) }),
        meta: { roles: ADMIN, title: '编辑数据源' },
      },

      // US-30～34. VIEWER has no dataset access at all (PRD §1); new-sql is ADMIN only; edit / delete follow the owner rule.
      { path: 'datasets', name: 'datasets', component: DatasetListView, meta: { roles: WRITERS, title: '数据集', menu: true } },
      { path: 'datasets/new', name: 'dataset-new', component: DatasetCreateView, meta: { roles: WRITERS, title: '新建数据集' } },
      { path: 'datasets/new-sql', name: 'dataset-new-sql', component: SqlDatasetCreateView, meta: { roles: ADMIN, title: '新建 SQL 数据集' } },
      {
        path: `datasets/${ID}`,
        name: 'dataset-detail',
        component: DatasetDetailView,
        props: (route) => ({ datasetId: Number(route.params.id) }),
        meta: { roles: WRITERS, title: '数据集详情' },
      },

      { path: 'charts', name: 'charts', component: ChartListView, meta: { roles: ALL, title: '图表', menu: true } },
      // Chart editor (US-48～50): ADMIN and EDITOR only, like the live query it uses (PRD §1).
      {
        path: 'charts/new',
        name: 'chart-new',
        component: ChartEditorView,
        props: (route) => ({
          datasetId: queryId(route.query.datasetId),
          dashboardId: queryId(route.query.dashboardId),
        }),
        meta: { roles: WRITERS, title: '新建图表' },
      },
      {
        path: `charts/${ID}`,
        name: 'chart-view',
        component: ChartView,
        props: (route) => ({ chartId: Number(route.params.id) }),
        meta: { roles: ALL, title: '查看图表' },
      },
      {
        path: `charts/${ID}/edit`,
        name: 'chart-edit',
        component: ChartEditorView,
        props: (route) => ({ chartId: Number(route.params.id) }),
        meta: { roles: WRITERS, title: '编辑图表' },
      },

      { path: 'dashboards', name: 'dashboards', component: DashboardListView, meta: { roles: ALL, title: '仪表盘', menu: true } },
      {
        path: `dashboards/${ID}`,
        name: 'dashboard-view',
        component: DashboardView,
        props: (route) => ({ dashboardId: Number(route.params.id) }),
        meta: { roles: ALL, title: '仪表盘' },
      },

      // US-96, US-97: report list, designer and view pages.
      { path: 'reports', name: 'reports', component: ReportListView, meta: { roles: ALL, title: '报表', menu: true } },
      { path: 'reports/new', name: 'report-new', component: ReportEditorView, meta: { roles: WRITERS, title: '新建报表' } },
      {
        path: `reports/${ID}`,
        name: 'report-view',
        component: ReportView,
        props: (route) => ({ reportId: Number(route.params.id) }),
        meta: { roles: ALL, title: '查看报表' },
      },
      {
        path: `reports/${ID}/edit`,
        name: 'report-edit',
        component: ReportEditorView,
        props: (route) => ({ reportId: Number(route.params.id) }),
        meta: { roles: WRITERS, title: '编辑报表' },
      },

      { path: 'users', name: 'users', component: UserListView, meta: { roles: ADMIN, title: '用户管理', menu: true } },
      { path: 'audit-logs', name: 'audit-logs', component: AuditLogView, meta: { roles: ADMIN, title: '审计日志', menu: true } },

      { path: '403', component: ForbiddenView, meta: { public: true, title: '无权访问' } },
      // Unknown paths match this one (first of the two identical patterns).
      { path: ':pathMatch(.*)*', name: NOT_FOUND_ROUTE, component: NotFoundView, meta: { public: true, title: '页面不存在' } },
      // Only reached by name from the guard, so the 403 page shows under the original URL (架构 §3.2).
      { path: ':pathMatch(.*)*', name: FORBIDDEN_ROUTE, component: ForbiddenView, meta: { public: true, title: '无权访问' } },
    ],
  },
]

export interface MenuItem {
  path: string
  title: string
}

/** Side menu for a role (US-06), from the routes marked `menu`. */
export function menuFor(role: Role): MenuItem[] {
  const items: MenuItem[] = []
  for (const record of routes) {
    for (const child of record.children ?? []) {
      const meta = child.meta
      if (!meta?.menu || !meta.title) continue
      if (meta.roles && !meta.roles.includes(role)) continue
      items.push({ path: `/${child.path}`, title: meta.title })
    }
  }
  return items
}
