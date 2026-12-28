// The visibility endpoints of the three kinds of resource are alike (#643, US-98).
import { beforeEach, expect, it, vi } from 'vitest'
import { getChartVisibility, updateChartVisibility } from '../charts'
import { getDashboardVisibility, updateDashboardVisibility } from '../dashboards'
import { getReportVisibility, updateReportVisibility } from '../reports'

const request = vi.hoisted(() => vi.fn())
vi.mock('../../http', () => ({ request, requestFile: vi.fn() }))

beforeEach(() => request.mockReset())

it.each([
  ['charts', getChartVisibility, updateChartVisibility],
  ['dashboards', getDashboardVisibility, updateDashboardVisibility],
  ['reports', getReportVisibility, updateReportVisibility],
] as const)('/%s/{id}/visibility', async (path, get, update) => {
  const settings = { visibility: 'SPECIFIC_USERS', users: [], version: 3 }
  request.mockResolvedValue(settings)
  const { signal } = new AbortController()
  expect(await get(7, signal)).toBe(settings)
  expect(request).toHaveBeenLastCalledWith('GET', `/${path}/7/visibility`, { signal })
  const body = { visibility: 'SPECIFIC_USERS' as const, userIds: [4], version: 3 }
  expect(await update(7, body)).toBe(settings)
  expect(request).toHaveBeenLastCalledWith('PUT', `/${path}/7/visibility`, { body })
})
