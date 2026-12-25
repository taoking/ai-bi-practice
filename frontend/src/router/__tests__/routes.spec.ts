// Every page route states who may enter (架构 #48 rule, PRD §1).
import { describe, expect, it } from 'vitest'
import type { RouteRecordRaw } from 'vue-router'
import { FORBIDDEN_ROUTE, NOT_FOUND_ROUTE, queryId, routes } from '../routes'

interface FlatRoute {
  path: string
  record: RouteRecordRaw
}

function flatten(records: readonly RouteRecordRaw[], parent = ''): FlatRoute[] {
  const out: FlatRoute[] = []
  for (const record of records) {
    const path = record.path.startsWith('/') ? record.path : `${parent.replace(/\/$/, '')}/${record.path}`
    out.push({ path, record })
    if (record.children) out.push(...flatten(record.children, path))
  }
  return out
}

const CATCH_ALL = '/:pathMatch(.*)*'
const all = flatten(routes)
/** Routes that render a page; the layout route `/` only wraps its children. */
const pages = all.filter(({ record }) => 'component' in record && record.component && !record.children)

describe('route table meta.roles', () => {
  it('every page route except the two catch-alls is public or lists its roles explicitly', () => {
    const missing = pages
      .filter(({ path }) => path !== CATCH_ALL)
      .filter(({ record }) => !record.meta?.public && !(record.meta?.roles && record.meta.roles.length > 0))
      .map(({ path }) => path)
    expect(missing).toEqual([])
  })

  it('only the login, 403 and catch-all routes are public, and they set no roles', () => {
    const publicPaths = pages.filter(({ record }) => record.meta?.public).map(({ path }) => path)
    expect(publicPaths).toEqual(['/login', '/403', CATCH_ALL, CATCH_ALL])
    for (const { record } of pages.filter(({ record }) => record.meta?.public)) {
      expect(record.meta?.roles).toBeUndefined()
    }
  })

  it.each([
    ['/', ['ADMIN', 'EDITOR', 'VIEWER']],
    ['/datasources', ['ADMIN']],
    ['/datasources/new', ['ADMIN']],
    ['/datasources/:id(\\d+)', ['ADMIN']],
    ['/datasources/:id(\\d+)/edit', ['ADMIN']],
    ['/datasets', ['ADMIN', 'EDITOR']],
    ['/datasets/new', ['ADMIN', 'EDITOR']],
    ['/datasets/new-sql', ['ADMIN']],
    ['/datasets/:id(\\d+)', ['ADMIN', 'EDITOR']],
    ['/charts', ['ADMIN', 'EDITOR', 'VIEWER']],
    ['/charts/new', ['ADMIN', 'EDITOR']],
    ['/charts/:id(\\d+)', ['ADMIN', 'EDITOR', 'VIEWER']],
    ['/charts/:id(\\d+)/edit', ['ADMIN', 'EDITOR']],
    ['/dashboards', ['ADMIN', 'EDITOR', 'VIEWER']],
    ['/dashboards/:id(\\d+)', ['ADMIN', 'EDITOR', 'VIEWER']],
    ['/reports', ['ADMIN', 'EDITOR', 'VIEWER']],
    ['/reports/new', ['ADMIN', 'EDITOR']],
    ['/reports/:id(\\d+)', ['ADMIN', 'EDITOR', 'VIEWER']],
    ['/reports/:id(\\d+)/edit', ['ADMIN', 'EDITOR']],
    ['/users', ['ADMIN']],
    ['/audit-logs', ['ADMIN']],
  ])('%s → %j (PRD §1, 架构 §3.2)', (path, roles) => {
    const route = pages.find((r) => r.path === path)
    expect(route, path).toBeDefined()
    expect(route?.record.meta?.roles).toEqual(roles)
  })
  it('the two catch-all routes stay last in order (not-found before forbidden, 架构 §3.2)', () => {
    const layoutChildren = routes.find((r) => r.path === '/')?.children ?? []
    const lastTwo = layoutChildren.slice(-2)
    expect(lastTwo.map((r) => [r.path, r.name])).toEqual([
      [':pathMatch(.*)*', NOT_FOUND_ROUTE],
      [':pathMatch(.*)*', FORBIDDEN_ROUTE],
    ])
  })

  it('/datasets/new-sql is mounted to the real page with ADMIN-only role (#187)', () => {
    const route = pages.find((r) => r.path === '/datasets/new-sql')
    expect(route?.record.name).toBe('dataset-new-sql')
    expect(route?.record.meta?.roles).toEqual(['ADMIN'])
  })
})

describe('detail routes pass the id as a number', () => {
  it.each([
    ['/datasources/:id(\\d+)', 'datasourceId'],
    ['/datasets/:id(\\d+)', 'datasetId'],
    ['/charts/:id(\\d+)', 'chartId'],
    ['/dashboards/:id(\\d+)', 'dashboardId'],
    ['/reports/:id(\\d+)', 'reportId'],
    ['/reports/:id(\\d+)/edit', 'reportId'],
  ])('%s → %s', (path, prop) => {
    const record = pages.find((r) => r.path === path)?.record
    const props = record && 'props' in record ? record.props : undefined
    expect(typeof props).toBe('function')
    const toProps = props as (route: { params: Record<string, string> }) => Record<string, unknown>
    expect(toProps({ params: { id: '42' } })).toEqual({ [prop]: 42 })
  })
})

describe('chart editor routes (#146)', () => {
  type ToProps = (route: { params: Record<string, string>; query: Record<string, unknown> }) => Record<string, unknown>
  const toProps = (path: string): ToProps => {
    const record = pages.find((r) => r.path === path)?.record
    const props = record && 'props' in record ? record.props : undefined
    expect(typeof props).toBe('function')
    return props as ToProps
  }

  it('/charts/:id/edit passes the chart id', () => {
    expect(toProps('/charts/:id(\\d+)/edit')({ params: { id: '7' }, query: {} })).toEqual({ chartId: 7 })
  })

  it.each([
    ['3', 3],
    [undefined, undefined],
    ['', undefined],
    ['0', undefined],
    ['03', undefined],
    ['abc', undefined],
    ['1.5', undefined],
    ['99999999999999999', undefined],
    [['3', '4'], undefined],
  ])('/charts/new?datasetId=%j → %j', (value, expected) => {
    expect(toProps('/charts/new')({ params: {}, query: { datasetId: value } })).toEqual({
      datasetId: expected,
      dashboardId: undefined,
    })
  })

  it('/charts/new?dashboardId=10 passes dashboardId (#189 US-62)', () => {
    expect(toProps('/charts/new')({ params: {}, query: { datasetId: '1', dashboardId: '10' } })).toEqual({
      datasetId: 1,
      dashboardId: 10,
    })
    expect(toProps('/charts/new')({ params: {}, query: { dashboardId: 'bad' } })).toEqual({
      datasetId: undefined,
      dashboardId: undefined,
    })
  })

  it('queryId accepts positive safe integers only', () => {
    expect(queryId('42')).toBe(42)
    expect(queryId(null)).toBeUndefined()
  })
})
