// What a datasource has public already (US-95): charts, dashboard filters and cross-filters, reports.
import { beforeEach, describe, expect, it, vi } from 'vitest'
import { flushPromises, mount, type VueWrapper } from '@vue/test-utils'
import { ApiError } from '../../../api/errors'
import type { DashboardDatasourceUsage } from '../../../api/types'
import { chartPage } from '../../../test/fixtures/charts'
import { adminDashboardSummary } from '../../../test/fixtures/dashboards'
import { publishedReportSummary, reportPage, unpublishedReportSummary } from '../../../test/fixtures/reports'
import PublishedContent from '../PublishedContent.vue'

const mocks = vi.hoisted(() => ({
  listCharts: vi.fn(),
  listDashboards: vi.fn(),
  listReports: vi.fn(),
  push: vi.fn(),
  handleApiError: vi.fn(),
}))
vi.mock('../../../api/endpoints/charts', () => ({ listCharts: mocks.listCharts }))
vi.mock('../../../api/endpoints/dashboards', () => ({ listDashboards: mocks.listDashboards }))
vi.mock('../../../api/endpoints/reports', () => ({ listReports: mocks.listReports }))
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
  mocks.listReports.mockResolvedValue({ ...reportPage, size: 10, total: 15 })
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

  it('lists the reports of this datasource, unpublished ones included and marked, with their own pager', async () => {
    const w = await mountContent()
    expect(mocks.listReports).toHaveBeenCalledExactlyOnceWith({ page: 1, size: 10, datasourceId: 7 }, expect.any(AbortSignal))
    const status = (id: number) => w.get(`[data-test="report-visibility-${id}"]`).text()
    expect(status(publishedReportSummary.id)).toBe('已发布')
    expect(status(unpublishedReportSummary.id)).toBe('未发布')
    expect(w.get('[data-test="published-reports"]').text()).toContain(unpublishedReportSummary.ownerName)

    await w.get('[data-test="published-reports"] .btn-next').trigger('click')
    await flushPromises()
    expect(mocks.listReports.mock.lastCall?.[0]).toMatchObject({ page: 2, datasourceId: 7 })
    expect(mocks.listCharts).toHaveBeenCalledTimes(1)
    await w.get('[data-test="published-refresh"]').trigger('click')
    expect(mocks.listReports.mock.lastCall?.[0]).toMatchObject({ page: 1 })
    expect(w.find('[data-test="published-reports-loading"]').exists()).toBe(true)
    w.unmount()
  })

  it('every entry opens its page', async () => {
    const w = await mountContent()
    await w.get(`[data-test="published-chart-${chartPage.items[0].id}"]`).trigger('click')
    expect(mocks.push).toHaveBeenLastCalledWith(`/charts/${chartPage.items[0].id}`)
    await w.get('[data-test="published-dashboard-3"]').trigger('click')
    expect(mocks.push).toHaveBeenLastCalledWith('/dashboards/3')
    await w.get(`[data-test="published-report-${publishedReportSummary.id}"]`).trigger('click')
    expect(mocks.push).toHaveBeenLastCalledWith(`/reports/${publishedReportSummary.id}`)
    w.unmount()
  })

  it('empty lists say so', async () => {
    mocks.listCharts.mockResolvedValue(empty)
    mocks.listDashboards.mockResolvedValue(empty)
    mocks.listReports.mockResolvedValue(empty)
    const w = await mountContent()
    expect(w.get('[data-test="published-charts"]').text()).toContain('还没有用这个数据源的图表')
    expect(w.get('[data-test="published-dashboards"]').text()).toContain('还没有公开了这个数据源取值的仪表盘')
    expect(w.get('[data-test="published-reports"]').text()).toContain('还没有用这个数据源的报表')
    w.unmount()
  })

  it.each([
    ['listCharts', 'published-charts'],
    ['listDashboards', 'published-dashboards'],
    ['listReports', 'published-reports'],
  ] as const)('%s failing shows an error with a retry, not an empty list', async (name, section) => {
    mocks[name].mockRejectedValueOnce(new ApiError(500, { code: 'INTERNAL_ERROR', message: 'boom' }))
    const w = await mountContent()
    expect(w.get(`[data-test="${section}-error"]`).text()).toContain('还不知道现在公开了')
    expect(w.get(`[data-test="${section}"]`).find('[data-test="list-empty"]').exists()).toBe(false)
    await w.get(`[data-test="${section}-retry"]`).trigger('click')
    await flushPromises()
    expect(w.find(`[data-test="${section}-error"]`).exists()).toBe(false)
    w.unmount()
  })
})

describe('PublishedContent: reading again (CR-007 §5)', () => {
  const chart = (id: number) => ({ ...chartPage.items[0], id, name: `图${id}` })
  const charts = (ids: number[], total = ids.length) => ({ items: ids.map(chart), page: 1, size: 10, total })
  const shown = (w: VueWrapper) =>
    w.findAll('[data-test^="published-chart-"]').map((b) => Number(b.attributes('data-test')?.split('-').at(-1)))
  const refresh = (w: VueWrapper) => w.get('[data-test="published-refresh"]').trigger('click')

  function deferred<T>() {
    let resolve!: (value: T) => void
    const promise = new Promise<T>((r) => (resolve = r))
    return { promise, resolve }
  }

  it('the button reads both lists again; the old ones are not shown meanwhile', async () => {
    mocks.listCharts.mockResolvedValueOnce(charts([1]))
    const w = await mountContent()
    const next = deferred<ReturnType<typeof charts>>()
    mocks.listCharts.mockReturnValueOnce(next.promise)
    const nextDashboards = deferred<unknown>()
    mocks.listDashboards.mockReturnValueOnce(nextDashboards.promise)
    await refresh(w)
    expect(w.find('[data-test="published-charts-loading"]').exists()).toBe(true)
    expect(w.find('[data-test="published-dashboards-loading"]').exists()).toBe(true)
    expect(shown(w)).toEqual([])

    nextDashboards.resolve({ items: [dashboard(9)], page: 1, size: 10, total: 1 })
    await flushPromises()
    expect(w.find('[data-test="published-dashboard-9"]').exists()).toBe(true)
    expect(shown(w)).toEqual([])
    next.resolve(charts([2, 1]))
    await flushPromises()
    expect(shown(w)).toEqual([2, 1])
    expect(w.find('[data-test="published-charts-loading"]').exists()).toBe(false)
    w.unmount()
  })

  it('a failed refresh says so, does not fall back to the old list, and can be retried', async () => {
    mocks.listCharts.mockResolvedValueOnce(charts([1]))
    const w = await mountContent()
    mocks.listCharts.mockRejectedValueOnce(new ApiError(500, { code: 'INTERNAL_ERROR', message: 'boom' }))
    await refresh(w)
    await flushPromises()
    expect(w.get('[data-test="published-charts-error"]').text()).toContain('还不知道现在公开了哪些图表')
    expect(shown(w)).toEqual([])
    mocks.listCharts.mockResolvedValueOnce(charts([2, 1]))
    await w.get('[data-test="published-charts-retry"]').trigger('click')
    await flushPromises()
    expect(w.find('[data-test="published-charts-error"]').exists()).toBe(false)
    expect(shown(w)).toEqual([2, 1])
    w.unmount()
  })

  it('an answer overtaken by a newer refresh is dropped, whether it arrives before or after', async () => {
    mocks.listCharts.mockResolvedValueOnce(charts([1]))
    const w = await mountContent()
    for (const oldFirst of [true, false]) {
      const older = deferred<ReturnType<typeof charts>>()
      const newer = deferred<ReturnType<typeof charts>>()
      mocks.listCharts.mockReturnValueOnce(older.promise).mockReturnValueOnce(newer.promise)
      await refresh(w)
      await refresh(w)
      if (oldFirst) {
        older.resolve(charts([1]))
        await flushPromises()
        expect(shown(w)).toEqual([])
        newer.resolve(charts([3, 1]))
      } else {
        newer.resolve(charts([3, 1]))
        await flushPromises()
        older.resolve(charts([1]))
      }
      await flushPromises()
      expect(shown(w)).toEqual([3, 1])
    }
    w.unmount()
  })

  it('goes back to page 1, so a page that is gone by then does not matter', async () => {
    mocks.listCharts.mockResolvedValueOnce(charts([1], 25)).mockResolvedValueOnce(charts([2], 25))
    const w = await mountContent()
    await w.get('[data-test="published-charts"] .btn-next').trigger('click')
    await flushPromises()
    expect(shown(w)).toEqual([2])
    mocks.listCharts.mockResolvedValueOnce(charts([1]))
    await refresh(w)
    await flushPromises()
    expect(mocks.listCharts.mock.lastCall?.[0]).toMatchObject({ page: 1 })
    expect(shown(w)).toEqual([1])
    w.unmount()
  })

  it('paging to a page that is gone by then ends on the last one', async () => {
    mocks.listCharts.mockImplementation(({ page }) => Promise.resolve(page === 1 ? charts([1], 25) : charts([], 5)))
    const w = await mountContent()
    await w.get('[data-test="published-charts"] .btn-next').trigger('click')
    await flushPromises()
    expect(mocks.listCharts.mock.lastCall?.[0]).toMatchObject({ page: 1 })
    expect(shown(w)).toEqual([1])
    w.unmount()
  })
})
