// Unit tests for all 7 dashboard API endpoint wrappers (openapi.yaml tag `dashboards`).
import { beforeEach, describe, expect, it, vi } from 'vitest'
import {
  createDashboard,
  deleteDashboard,
  getDashboard,
  getDashboardChartData,
  getDashboardChartSql,
  listDashboards,
  listDashboardFilterValues,
  updateDashboard,
} from '../dashboards'

const requestMock = vi.hoisted(() => vi.fn())
vi.mock('../../http', () => ({ request: requestMock }))

beforeEach(() => {
  vi.clearAllMocks()
  requestMock.mockResolvedValue({})
})

describe('api/endpoints/dashboards', () => {
  it('listDashboards calls GET /dashboards with query and signal', async () => {
    const controller = new AbortController()
    await listDashboards({ page: 2, size: 20, sort: 'updatedAt,desc', q: '销售' }, controller.signal)
    expect(requestMock).toHaveBeenCalledWith('GET', '/dashboards', {
      query: { page: 2, size: 20, sort: 'updatedAt,desc', q: '销售' },
      signal: controller.signal,
    })
  })

  it('createDashboard calls POST /dashboards with body', async () => {
    await createDashboard({ name: '销售总览', description: '核心指标', layout: [], filters: [] })
    expect(requestMock).toHaveBeenCalledWith('POST', '/dashboards', {
      body: { name: '销售总览', description: '核心指标', layout: [], filters: [] },
    })
  })

  it('getDashboard calls GET /dashboards/{id}', async () => {
    const controller = new AbortController()
    await getDashboard(5, controller.signal)
    expect(requestMock).toHaveBeenCalledWith('GET', '/dashboards/5', { signal: controller.signal })
  })

  it('updateDashboard calls PUT /dashboards/{id} with full payload and version', async () => {
    const body = {
      name: '销售总览',
      description: null,
      layout: [{ chartId: 7, x: 0, y: 0, w: 6, h: 4 }],
      filters: [],
      version: 2,
    }
    await updateDashboard(5, body)
    expect(requestMock).toHaveBeenCalledWith('PUT', '/dashboards/5', { body })
  })

  it('deleteDashboard calls DELETE /dashboards/{id}', async () => {
    await deleteDashboard(5)
    expect(requestMock).toHaveBeenCalledWith('DELETE', '/dashboards/5')
  })

  it('getDashboardChartData calls POST /dashboards/{id}/charts/{chartId}/data with filterValues and signal', async () => {
    const controller = new AbortController()
    const body = { filterValues: [{ filterId: 'f_region', values: ['华东'] }] }
    await getDashboardChartData(5, 7, body, controller.signal)
    expect(requestMock).toHaveBeenCalledWith('POST', '/dashboards/5/charts/7/data', {
      body,
      signal: controller.signal,
    })
  })

  it('getDashboardChartSql calls POST /dashboards/{id}/charts/{chartId}/sql with filterValues and signal', async () => {
    const controller = new AbortController()
    const body = { filterValues: [{ filterId: 'f_region', values: ['华东'] }] }
    await getDashboardChartSql(5, 7, body, controller.signal)
    expect(requestMock).toHaveBeenCalledWith('POST', '/dashboards/5/charts/7/sql', {
      body,
      signal: controller.signal,
    })
  })

  it('listDashboardFilterValues calls GET /dashboards/{id}/filters/{filterId}/values with query and signal', async () => {
    const controller = new AbortController()
    await listDashboardFilterValues(5, 'f_region', { q: '华' }, controller.signal)
    expect(requestMock).toHaveBeenCalledWith('GET', '/dashboards/5/filters/f_region/values', {
      query: { q: '华' },
      signal: controller.signal,
    })
  })
})
