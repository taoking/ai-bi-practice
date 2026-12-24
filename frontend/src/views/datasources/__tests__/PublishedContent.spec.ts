// What a datasource has public already (US-95): charts, dashboard filters and cross-filters.
import { beforeEach, describe, expect, it, vi } from 'vitest'
import { flushPromises, mount, type VueWrapper } from '@vue/test-utils'
import { ApiError } from '../../../api/errors'
import type { DashboardDatasourceUsage } from '../../../api/types'
import { chartPage } from '../../../test/fixtures/charts'
import { adminDashboardSummary } from '../../../test/fixtures/dashboards'
import PublishedContent from '../PublishedContent.vue'

const mocks = vi.hoisted(() => ({ listCharts: vi.fn(), listDashboards: vi.fn(), push: vi.fn(), handleApiError: vi.fn() }))
vi.mock('../../../api/endpoints/charts', () => ({ listCharts: mocks.listCharts }))
vi.mock('../../../api/endpoints/dashboards', () => ({ listDashboards: mocks.listDashboards }))
vi.mock('../../../utils/handleError', () => ({ handleApiError: mocks.handleApiError }))
vi.mock('vue-router', async (importOriginal) => ({
  ...(await importOriginal<typeof import('vue-router')>()),
  useRouter: () => ({ push: mocks.push }),
}))

const dashboard = (id: number, datasourceUsage?: DashboardDatasourceUsage) => ({
  ...adminDashboardSummary,
  id,
  name: `看板${id}`,
  datasourceUsage,
})
const empty = { items: [], page: 1, size: 10, total: 0 }

async function mountContent(): Promise<VueWrapper> {
  const w = mount(PublishedContent, { props: { datasourceId: 7 }, attachTo: document.body })
  await flushPromises()
  return w
}

beforeEach(() => {
  for (const fn of Object.values(mocks)) fn.mockReset()
  mocks.listCharts.mockResolvedValue({ ...chartPage, total: 25 })
  mocks.listDashboards.mockResolvedValue({
    items: [
      dashboard(1, { filterCount: 2, crossFilterCount: 3, staleCrossFilterCount: 1 }),
      dashboard(2, { filterCount: 1, crossFilterCount: 0, staleCrossFilterCount: 0 }),
      dashboard(3, { filterCount: 0, crossFilterCount: 1, staleCrossFilterCount: 1 }),
    ],
    page: 1,
    size: 10,
    total: 12,
  })
  document.body.innerHTML = ''
})

describe('PublishedContent', () => {
  it('lists charts and dashboards of this datasource only, stopped cross-filters marked', async () => {
    const w = await mountContent()
    const params = { page: 1, size: 10, datasourceId: 7 }
    expect(mocks.listCharts).toHaveBeenCalledWith(params, expect.any(AbortSignal))
    expect(mocks.listDashboards).toHaveBeenCalledWith(params, expect.any(AbortSignal))

    expect(w.get('[data-test="published-charts"]').text()).toContain(chartPage.items[0].datasetName)
    const usage = (id: number) => w.get(`[data-test="usage-${id}"]`).text().replace(/\s+/g, ' ')
    expect(usage(1)).toBe('2 个筛选器，3 项联动 其中 1 项联动已停用')
    expect(usage(2)).toBe('1 个筛选器')
    expect(usage(3)).toBe('1 项联动 其中 1 项联动已停用')
    w.unmount()
  })

  it('both lists can be paged to the end, each on its own', async () => {
    const w = await mountContent()
    await w.get('[data-test="published-charts"] .btn-next').trigger('click')
    await flushPromises()
    expect(mocks.listCharts.mock.lastCall?.[0]).toMatchObject({ page: 2, datasourceId: 7 })
    expect(mocks.listDashboards).toHaveBeenCalledTimes(1)
    await w.get('[data-test="published-dashboards"] .btn-next').trigger('click')
    await flushPromises()
    expect(mocks.listDashboards.mock.lastCall?.[0]).toMatchObject({ page: 2, datasourceId: 7 })
    w.unmount()
  })

  it('every entry opens its page', async () => {
    const w = await mountContent()
    await w.get(`[data-test="published-chart-${chartPage.items[0].id}"]`).trigger('click')
    expect(mocks.push).toHaveBeenLastCalledWith(`/charts/${chartPage.items[0].id}`)
    await w.get('[data-test="published-dashboard-3"]').trigger('click')
    expect(mocks.push).toHaveBeenLastCalledWith('/dashboards/3')
    w.unmount()
  })

  it('empty lists say so', async () => {
    mocks.listCharts.mockResolvedValue(empty)
    mocks.listDashboards.mockResolvedValue(empty)
    const w = await mountContent()
    expect(w.get('[data-test="published-charts"]').text()).toContain('还没有用这个数据源的图表')
    expect(w.get('[data-test="published-dashboards"]').text()).toContain('还没有公开了这个数据源取值的仪表盘')
    w.unmount()
  })

  it.each([
    ['listCharts', 'published-charts'],
    ['listDashboards', 'published-dashboards'],
  ] as const)('%s failing shows an error with a retry, not an empty list', async (name, section) => {
    mocks[name].mockRejectedValueOnce(new ApiError(500, { code: 'INTERNAL_ERROR', message: 'boom' }))
    const w = await mountContent()
    expect(w.get(`[data-test="${section}-error"]`).text()).toContain('还不知道有没有公开')
    expect(w.get(`[data-test="${section}"]`).find('[data-test="list-empty"]').exists()).toBe(false)
    await w.get(`[data-test="${section}-retry"]`).trigger('click')
    await flushPromises()
    expect(w.find(`[data-test="${section}-error"]`).exists()).toBe(false)
    w.unmount()
  })
})
