import { describe, expect, it } from 'vitest'
import { menuFor } from '../routes'

describe('menuFor (US-06)', () => {
  it.each([
    ['ADMIN', ['数据源', '数据集', '图表', '仪表盘', '报表', '用户管理', '审计日志']],
    ['EDITOR', ['数据集', '图表', '仪表盘', '报表']],
    ['VIEWER', ['图表', '仪表盘', '报表']],
  ] as const)('%s sees %j', (role, titles) => {
    expect(menuFor(role).map((m) => m.title)).toEqual(titles)
  })

  it('points at the list pages', () => {
    expect(menuFor('ADMIN').map((m) => m.path)).toEqual([
      '/datasources',
      '/datasets',
      '/charts',
      '/dashboards',
      '/reports',
      '/users',
      '/audit-logs',
    ])
  })
})
