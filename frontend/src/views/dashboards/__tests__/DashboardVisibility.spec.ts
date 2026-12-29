// Who may see a dashboard and the charts on it (#644, PRD US-98, 按人可见范围设计 §6.1, §8.2): hidden charts, access that is
// taken away while the page is open, editing with hidden charts, and changing the visibility of the dashboard.
import { createPinia, setActivePinia } from 'pinia'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { reactive } from 'vue'
import type { Router } from 'vue-router'
import { flushPromises, mount, type VueWrapper } from '@vue/test-utils'
import { ApiError, fieldErrorMap } from '../../../api/errors'
import type { CurrentUser, Dashboard, DashboardChartSummary, DashboardLayoutItem, FieldError } from '../../../api/types'
import {
  AddChartDialog,
  CrossFilterDialog,
  DashboardChartCard,
  DashboardGrid,
  DashboardVisibilityNotice,
  FilterBar,
  FilterConfigDialog,
} from '../../../components/dashboard'
import ViewSqlDialog from '../../../components/chart/ViewSqlDialog.vue'
import { returnWithChart } from '../../../router/chartReturn'
import { useAuthStore } from '../../../stores/auth'
import { chartPage, savedBarChart } from '../../../test/fixtures/charts'
import { orderDateFilter, regionFilter, regionFilterValues, salesDashboard } from '../../../test/fixtures/dashboards'
import { generatedSql } from '../../../test/fixtures/generatedSql'
import { barRegionAmount } from '../../../test/fixtures/queryResults'
import { currentUsers } from '../../../test/fixtures/users'
import DashboardView from '../DashboardView.vue'

vi.mock('../../../components/chart/echarts', () => ({
  init: () => new Proxy({}, { get: (_t, key) => (key === 'getZr' ? () => ({ on: vi.fn(), setCursorStyle: vi.fn() }) : vi.fn()) }),
}))
vi.mock('gridstack', () => ({
  GridStack: { init: () => new Proxy({}, { get: (_t, key) => (key === 'isIgnoreChangeCB' ? () => false : vi.fn()) }) },
}))

const api = vi.hoisted(() => ({
  getDashboard: vi.fn(),
  updateDashboard: vi.fn(),
  deleteDashboard: vi.fn(),
  exportDashboardChart: vi.fn(),
  getDashboardChartData: vi.fn(),
  getDashboardChartSql: vi.fn(),
  listDashboardFilterValues: vi.fn(),
  getChart: vi.fn(),
  getChartData: vi.fn(),
  getChartSql: vi.fn(),
  listCharts: vi.fn(),
}))
vi.mock('../../../api/endpoints/dashboards', () => api)
vi.mock('../../../api/endpoints/charts', () => api)

const routeState = reactive<{ params: Record<string, string>; query: Record<string, string> }>({ params: {}, query: {} })
const ui = vi.hoisted(() => ({
  info: vi.fn(), success: vi.fn(), warning: vi.fn(), confirm: vi.fn(),
  handleApiError: vi.fn(), showErrorToast: vi.fn(), push: vi.fn(), replace: vi.fn(),
}))
vi.mock('element-plus', async (importOriginal) => ({
  ...(await importOriginal<typeof import('element-plus')>()),
  ElMessage: { info: ui.info, success: ui.success, warning: ui.warning },
  ElMessageBox: { confirm: ui.confirm },
}))
vi.mock('../../../utils/handleError', () => ({ handleApiError: ui.handleApiError, showErrorToast: ui.showErrorToast }))
vi.mock('vue-router', async (importOriginal) => ({
  ...(await importOriginal<typeof import('vue-router')>()),
  useRoute: () => routeState,
  useRouter: () => ({ push: ui.push, replace: ui.replace }),
}))

const chartRefused = new ApiError(403, { code: 'RESOURCE_NOT_VISIBLE', message: '你没有权限查看这张图表' })
const pageRefused = new ApiError(403, { code: 'RESOURCE_NOT_VISIBLE', message: '你没有权限查看这个仪表盘', requestId: 'req-page' })
const crossFilter: DashboardLayoutItem['crossFilter'] = { fields: [{ fieldId: 101 }], excludedChartIds: [], stale: false }

/** What the backend sends once these charts are not visible. */
function without(ids: number[], dashboard: Dashboard = salesDashboard): Dashboard {
  const hide = (c: DashboardChartSummary): DashboardChartSummary =>
    ({ id: c.id, accessible: false, name: null, chartType: null, datasetId: null, ownerId: c.ownerId, ownerName: c.ownerName })
  return {
    ...dashboard,
    layout: dashboard.layout.map((i) => (ids.includes(i.chartId) ? { ...i, crossFilter: null } : i)),
    charts: dashboard.charts.map((c) => (ids.includes(c.id) ? hide(c) : c)),
  }
}
const other: Dashboard = { ...salesDashboard, id: 20, name: '另一张', layout: [], charts: [], filters: [] }

function deferred<T>() {
  let resolve!: (value: T) => void
  let reject!: (e: unknown) => void
  const promise = new Promise<T>((res, rej) => { resolve = res; reject = rej })
  return { promise, resolve, reject }
}

const VisibilityDialogStub = {
  name: 'VisibilityDialog',
  props: ['kind', 'resource'],
  data: () => ({ hint: null }),
  template: '<div><slot name="notice" :set-refusal-hint="(t) => (hint = t)" /><p data-test="refusal-hint">{{ hint }}</p></div>',
}

let wrapper: VueWrapper
async function mountView(user: CurrentUser = currentUsers.EDITOR, query: Record<string, string> = {}): Promise<void> {
  const auth = useAuthStore()
  auth.user = user
  auth.loaded = true
  routeState.query = { ...query }
  wrapper = mount(DashboardView, {
    props: { dashboardId: 10 },
    global: { stubs: { VisibilityDialog: VisibilityDialogStub } },
    attachTo: document.body,
  })
  await flushPromises()
}
const find = (name: string) => wrapper.find(`[data-test="${name}"]`)
async function click(name: string): Promise<void> {
  await find(name).trigger('click')
  await flushPromises()
}
const mode = () => find('dashboard-view').attributes('data-mode')
const visibilityDialog = () => wrapper.findComponent({ name: 'VisibilityDialog' })
const cards = () => wrapper.findAllComponents(DashboardChartCard).map((c) => c.props('chartId'))
const requested = () => api.getDashboardChartData.mock.calls.map((c) => c[1])
const layoutShown = () => wrapper.getComponent(DashboardGrid).props('modelValue')
const refuseData = (id: number) => api.getDashboardChartData.mockImplementation((_d: number, chartId: number) =>
  chartId === id ? Promise.reject(chartRefused) : Promise.resolve(barRegionAmount))

/** Chart 7 is on the page, its next request is refused. The dashboard answers as given. */
async function revokeChart7(answer: Dashboard | Promise<Dashboard> = without([7])): Promise<void> {
  refuseData(7)
  api.getDashboard.mockReset().mockReturnValue(Promise.resolve(answer))
  api.getDashboardChartData.mockClear()
  await click('card-refresh-7')
}

beforeEach(() => {
  setActivePinia(createPinia())
  vi.clearAllMocks()
  document.body.innerHTML = ''
  ui.confirm.mockResolvedValue('confirm')
  ui.handleApiError.mockReset()
  ui.replace.mockImplementation((loc: { query?: Record<string, string> }) => {
    routeState.query = { ...(loc.query ?? {}) }
    return Promise.resolve()
  })
  api.getDashboard.mockReset().mockResolvedValue(salesDashboard)
  api.updateDashboard.mockReset().mockImplementation((_id: number, body: Partial<Dashboard> & { version: number }) =>
    Promise.resolve({ ...salesDashboard, ...body, version: body.version + 1 }))
  api.deleteDashboard.mockReset().mockResolvedValue(undefined)
  api.listDashboardFilterValues.mockResolvedValue(regionFilterValues)
  api.listCharts.mockResolvedValue(chartPage)
  api.getChart.mockImplementation((id: number) => Promise.resolve({ ...savedBarChart, id }))
  api.getDashboardChartData.mockResolvedValue(barRegionAmount)
  api.getDashboardChartSql.mockReset().mockResolvedValue({ ...generatedSql, ignoredFilterIds: [] })
})
afterEach(() => {
  wrapper?.unmount()
  expect(ui.showErrorToast).not.toHaveBeenCalled()
})

describe('DashboardView: a chart the user may not see', () => {
  it('shows a lock and the owner in its place, and nothing else about it', async () => {
    api.getDashboard.mockResolvedValue(without([7]))
    await mountView()
    const card = find('restricted-chart-7')
    expect(card.find('svg').exists()).toBe(true)
    expect(card.text()).toBe('无权查看此图表如需查看，请联系图表所有者：编辑者')
    expect(find('card-title-7').text()).toBe('无权查看的图表')
    for (const action of ['refresh', 'export', 'view-sql', 'open', 'cross-filter', 'remove']) {
      expect(find(`card-${action}-7`).exists(), action).toBe(false)
    }
    expect(requested()).toEqual([8, 9])
    expect(api.getChart).not.toHaveBeenCalledWith(7, expect.anything())
    expect(layoutShown()).toEqual(without([7]).layout)
  })

  it('"刷新" reads the dashboard again, so a chart opened meanwhile appears; without hidden charts it does not', async () => {
    await mountView()
    await click('refresh-all')
    expect(api.getDashboard).toHaveBeenCalledTimes(1)
    wrapper.unmount()

    api.getDashboard.mockResolvedValueOnce(without([7]))
    await mountView()
    await click('refresh-all')
    expect(find('restricted-chart-7').exists()).toBe(false)
    expect(cards()).toEqual([7, 8, 9])
  })
})

describe('DashboardView: access to a chart taken away while the page is open', () => {
  it('changes only that card, without a toast; the others are not read again', async () => {
    await mountView()
    await revokeChart7()
    expect(find('restricted-chart-7').exists()).toBe(true)
    expect(wrapper.text()).not.toContain(salesDashboard.charts[0].name)
    expect(cards()).toEqual([8, 9])
    expect(requested()).toEqual([7])
    expect(api.getDashboard).toHaveBeenCalledTimes(1)
    expect(ui.handleApiError).not.toHaveBeenCalled()
    expect(ui.info).not.toHaveBeenCalled()
  })

  it('changes the card and cancels its selection at once, before the dashboard answers', async () => {
    // Chart 8 keeps the bar with the tags on the page.
    const layout = salesDashboard.layout.map((i) => (i.chartId === 9 ? i : { ...i, crossFilter }))
    api.getDashboard.mockResolvedValue({ ...salesDashboard, layout })
    await mountView()
    wrapper.findComponent(DashboardChartCard).vm.$emit('point-select', [{ fieldId: 101, value: '华北' }])
    await flushPromises()
    expect(find('cross-filter-tag-7').exists()).toBe(true)
    await revokeChart7(new Promise(() => {}))
    expect(find('cross-filter-tag-7').exists()).toBe(false)
    expect(find('restricted-chart-7').exists()).toBe(true)
    expect(cards()).toEqual([8, 9])
  })

  it('refused when exporting', async () => {
    await mountView()
    api.exportDashboardChart.mockRejectedValue(chartRefused)
    api.getDashboard.mockResolvedValue(without([7]))
    await click('card-export-7')
    expect(find('restricted-chart-7').exists()).toBe(true)
    expect(cards()).toEqual([8, 9])
  })

  it('refused when viewing the SQL: the dialog closes', async () => {
    await mountView()
    api.getDashboardChartSql.mockRejectedValue(chartRefused)
    api.getDashboard.mockResolvedValue(without([7]))
    await click('card-view-sql-7')
    expect(find('restricted-chart-7').exists()).toBe(true)
    expect(document.body.querySelector('[data-test="view-sql-error"]')).toBeNull()
    expect(cards()).toEqual([8, 9])
  })

  it('a dialog closed before the SQL was refused changes nothing', async () => {
    await mountView()
    const sql = deferred<never>()
    api.getDashboardChartSql.mockReturnValue(sql.promise)
    await click('card-view-sql-7')
    document.body.querySelector<HTMLElement>('[data-test="view-sql-close"]')!.click()
    await flushPromises()
    sql.reject(chartRefused)
    await flushPromises()
    expect(api.getDashboard).toHaveBeenCalledTimes(1)
    expect(cards()).toEqual([7, 8, 9])
  })

  it('its selection goes, and the filter that acted on it only', async () => {
    const [first, ...rest] = salesDashboard.layout
    const onlyOn7 = { ...regionFilter, id: 'f_only', excludedChartIds: [8] }
    const dashboard = { ...salesDashboard, filters: [regionFilter, onlyOn7], layout: [{ ...first, crossFilter }, ...rest] }
    api.getDashboard.mockResolvedValue(dashboard)
    await mountView()
    wrapper.findComponent(DashboardChartCard).vm.$emit('point-select', [{ fieldId: 101, value: '华北' }])
    await flushPromises()
    expect(api.getDashboardChartData.mock.lastCall![2].crossFilters).toHaveLength(1)
    await revokeChart7(without([7], dashboard))
    expect(find('cross-filter-tag-7').exists()).toBe(false)
    // Chart 8 was filtered by it.
    expect(requested()).toEqual([7, 8])
    expect(api.getDashboardChartData.mock.lastCall![2].crossFilters).toBeUndefined()
    expect(wrapper.getComponent(FilterBar).props('filters')).toEqual([regionFilter])
  })

  it('reads once more when something else is refused before the answer', async () => {
    await mountView()
    const first = deferred<Dashboard>()
    await revokeChart7(first.promise)
    api.getDashboard.mockResolvedValue(without([7, 8]))
    refuseData(8)
    await click('card-refresh-8')
    expect(api.getDashboard).toHaveBeenCalledTimes(1)
    first.resolve(without([7]))
    await flushPromises()
    expect(api.getDashboard).toHaveBeenCalledTimes(2)
    expect(cards()).toEqual([9])
  })

  it('does not ask forever when the dashboard still shows the chart', async () => {
    await mountView()
    await revokeChart7(salesDashboard)
    expect(api.getDashboard).toHaveBeenCalledTimes(1)
    expect(find('restricted-chart-7').exists()).toBe(true)
  })

  it('a failure to read the dashboard again is reported, the card stays hidden', async () => {
    await mountView()
    const down = new ApiError(500, { code: 'INTERNAL_ERROR', message: 'boom' })
    await revokeChart7(Promise.reject(down))
    expect(ui.handleApiError).toHaveBeenCalledExactlyOnceWith(down)
    expect(find('restricted-chart-7').exists()).toBe(true)
    expect(cards()).toEqual([8, 9])
  })

  it.each([
    ['answered', () => Promise.resolve(without([7]))],
    ['failed', () => Promise.reject(new ApiError(500, { code: 'INTERNAL_ERROR', message: 'boom' }))],
  ])('given back: "刷新" shows the card again, after the read that %s', async (_name, answer) => {
    await mountView()
    await revokeChart7(answer())
    expect(find('restricted-chart-7').exists()).toBe(true)
    api.getDashboardChartData.mockResolvedValue(barRegionAmount)
    api.getDashboard.mockResolvedValue(salesDashboard)
    await click('refresh-all')
    expect(find('restricted-chart-7').exists()).toBe(false)
    expect(cards()).toEqual([7, 8, 9])
  })

  it('does not hide the chart on another dashboard, where it may be seen, once something is refused there', async () => {
    await mountView()
    await revokeChart7(new Promise(() => {}))
    const second = { ...salesDashboard, id: 20 }
    api.getDashboardChartData.mockResolvedValue(barRegionAmount)
    api.getDashboard.mockResolvedValue(second)
    await wrapper.setProps({ dashboardId: 20 })
    await flushPromises()
    expect(cards()).toEqual([7, 8, 9])
    refuseData(8)
    api.getDashboard.mockResolvedValue(without([8], second))
    await click('card-refresh-8')
    expect(cards()).toEqual([7, 9])
  })

  it('the dashboard was changed meanwhile: the other cards are read again', async () => {
    await mountView()
    await revokeChart7({ ...without([7]), version: salesDashboard.version + 1 })
    expect(requested()).toEqual([7, 8, 9])
  })

  it('the SQL of another chart stays open', async () => {
    await mountView()
    await click('card-view-sql-8')
    const sql = () => document.body.querySelector('[data-test="view-sql-close"]')
    expect(sql()).not.toBeNull()
    await revokeChart7()
    expect(find('restricted-chart-7').exists()).toBe(true)
    expect(sql()).not.toBeNull()
    expect(wrapper.getComponent(ViewSqlDialog).props('request')).toMatchObject({ chartId: 8 })
  })
})

describe('DashboardView: the whole dashboard is not visible', () => {
  function expectRefusedPage(): void {
    expect(find('not-visible').text()).toContain('无权查看此仪表盘')
    expect(find('not-visible').text()).toContain('req-page')
    for (const name of ['title', 'visibility', 'filter-bar', 'save-dashboard', 'refresh-all', 'hidden-charts-notice']) {
      expect(find(name).exists(), name).toBe(false)
    }
    expect(wrapper.text()).not.toContain(salesDashboard.name)
    expect(wrapper.findComponent(DashboardGrid).exists()).toBe(false)
    expect(ui.handleApiError).not.toHaveBeenCalled()
  }

  it.each<Record<string, string>>([{}, { mode: 'edit' }])('from the start: in place, with a way back: %o', async (query) => {
    api.getDashboard.mockRejectedValue(pageRefused)
    await mountView(currentUsers.EDITOR, query)
    expectRefusedPage()
    expect(ui.replace).not.toHaveBeenCalled()
    await click('not-visible-back')
    expect(ui.push).toHaveBeenCalledWith('/dashboards')
  })

  it('found out by a card, which is refused in the same way', async () => {
    await mountView()
    await revokeChart7(Promise.reject(pageRefused))
    expectRefusedPage()
  })

  it('found out by the values of a filter', async () => {
    await mountView()
    api.getDashboard.mockRejectedValue(pageRefused)
    wrapper.getComponent(FilterBar).vm.$emit('not-visible')
    await flushPromises()
    expectRefusedPage()
  })

  it('found out by the reload after a changed filter', async () => {
    await mountView()
    api.getDashboard.mockRejectedValue(pageRefused)
    wrapper.getComponent(FilterBar).vm.$emit('stale-filter', 'f_region')
    await flushPromises()
    expectRefusedPage()
  })

  it('found out by saving: the draft does not hold the user back', async () => {
    await mountView(currentUsers.EDITOR, { mode: 'edit' })
    await find('edit-name-input').setValue('改名')
    api.updateDashboard.mockRejectedValue(pageRefused)
    await click('save-dashboard')
    expectRefusedPage()
    expect(find('draft-discarded').text()).toBe('你未保存的修改已丢弃。')
    await click('back')
    expect(ui.push).toHaveBeenCalledWith('/dashboards')
  })

  it.each([['with', true], ['without', false]])('found out by a card while editing, %s unsaved changes: says when they are gone', async (_name, changed) => {
    await mountView(currentUsers.EDITOR, { mode: 'edit' })
    if (changed) await find('edit-name-input').setValue('改名')
    await revokeChart7(Promise.reject(pageRefused))
    expectRefusedPage()
    expect(find('draft-discarded').exists()).toBe(changed)
    // It is about this dashboard only.
    api.getDashboard.mockRejectedValue(pageRefused)
    await wrapper.setProps({ dashboardId: 20 })
    await flushPromises()
    expectRefusedPage()
    expect(find('draft-discarded').exists()).toBe(false)
  })

  it('found out by deleting', async () => {
    await mountView()
    api.deleteDashboard.mockRejectedValue(pageRefused)
    await click('delete-dashboard')
    expectRefusedPage()
    expect(ui.push).not.toHaveBeenCalled()
  })

  describe('before the answer to something sent earlier', () => {
    const failures = [
      ['a conflict', new ApiError(409, { code: 'VERSION_CONFLICT', message: 'x' })],
      ['not found', new ApiError(404, { code: 'NOT_FOUND', message: 'x' })],
      ['not visible', pageRefused],
    ] as const

    async function saveThenRefuse() {
      const late = deferred<Dashboard>()
      api.updateDashboard.mockReturnValue(late.promise)
      await mountView(currentUsers.EDITOR, { mode: 'edit' })
      await find('edit-name-input').setValue('改名')
      await click('save-dashboard')
      await revokeChart7(Promise.reject(pageRefused))
      expectRefusedPage()
      return late
    }

    it('saved: the page stays as it is, and does not say that the changes are gone', async () => {
      const late = await saveThenRefuse()
      late.resolve({ ...salesDashboard, name: '改名', version: 5 })
      await flushPromises()
      expectRefusedPage()
      expect(find('set-visibility').exists()).toBe(false)
      expect(ui.success).not.toHaveBeenCalled()
      expect(find('draft-discarded').exists()).toBe(false)
      await click('not-visible-back')
      expect(ui.push).toHaveBeenCalledWith('/dashboards')
    })

    it.each(failures)('not saved, %s: the changes are gone, nothing else happens', async (_name, error) => {
      const late = await saveThenRefuse()
      late.reject(error)
      await flushPromises()
      expectRefusedPage()
      expect(find('draft-discarded').exists()).toBe(true)
      expect(ui.replace).not.toHaveBeenCalled()
    })

    async function append() {
      const late = deferred<Dashboard>()
      api.updateDashboard.mockReturnValue(late.promise)
      const replace = async ({ state }: { state: unknown }) => {
        history.replaceState(state, '')
        await mountView(currentUsers.EDITOR, { mode: 'edit' })
      }
      await returnWithChart({ replace } as unknown as Router, 10, 30)
      expect(api.updateDashboard).toHaveBeenCalledTimes(1)
      return late
    }

    async function appendThenRefuse() {
      const late = await append()
      await revokeChart7(Promise.reject(pageRefused))
      expectRefusedPage()
      return late
    }

    it('a new chart added: the page stays as it is', async () => {
      const late = await appendThenRefuse()
      late.resolve({ ...salesDashboard, version: 5 })
      await flushPromises()
      expectRefusedPage()
      expect(ui.success).not.toHaveBeenCalled()
      expect(find('draft-discarded').exists()).toBe(false)
    })

    it.each(failures)('a new chart not added, %s: nothing else happens', async (_name, error) => {
      const late = await appendThenRefuse()
      late.reject(error)
      await flushPromises()
      expectRefusedPage()
      expect(find('draft-discarded').exists()).toBe(true)
    })

    it('a new chart refused, while the page asks whether it can stay in the draft: nothing else happens', async () => {
      const late = await append()
      const chart = deferred<never>()
      api.getChart.mockImplementation((id: number) => (id === 30 ? chart.promise : Promise.resolve({ ...savedBarChart, id })))
      ui.handleApiError.mockImplementationOnce((e: ApiError, options) => options.onFieldErrors(fieldErrorMap(e.fieldErrors), e))
      late.reject(new ApiError(400, {
        code: 'VALIDATION_FAILED', message: 'x', fieldErrors: [{ field: 'layout[3].chartId', code: 'NOT_VISIBLE', message: 'x' }],
      }))
      await flushPromises()
      expect(api.getChart).toHaveBeenLastCalledWith(30)
      ui.handleApiError.mockClear()
      await revokeChart7(Promise.reject(pageRefused))
      chart.reject(chartRefused)
      await flushPromises()
      expectRefusedPage()
      expect(find('draft-discarded').exists()).toBe(true)
    })

    it.each([['deleted', null], ['refused in the same way', pageRefused]])('deleting, %s: the page stays, only success is told', async (_name, error) => {
      await mountView()
      const late = deferred<undefined>()
      api.deleteDashboard.mockReturnValue(late.promise)
      await click('delete-dashboard')
      await revokeChart7(Promise.reject(pageRefused))
      if (error) late.reject(error)
      else late.resolve(undefined)
      await flushPromises()
      expectRefusedPage()
      expect(ui.push).not.toHaveBeenCalled()
      expect(ui.success.mock.calls).toEqual(error ? [] : [['已删除「销售总览」']])
    })
  })

  it('goes when another dashboard is opened', async () => {
    api.getDashboard.mockRejectedValueOnce(pageRefused).mockResolvedValueOnce(other)
    await mountView()
    await wrapper.setProps({ dashboardId: 20 })
    await flushPromises()
    expect(find('not-visible').exists()).toBe(false)
    expect(find('title').text()).toBe('另一张')
  })
})

describe('DashboardView: answers that arrive after another dashboard was opened', () => {
  async function openOther(): Promise<void> {
    api.getDashboard.mockResolvedValueOnce(other)
    await wrapper.setProps({ dashboardId: 20 })
    await flushPromises()
    expect(find('title').text()).toBe('另一张')
  }
  function expectOther(): void {
    expect(find('title').text()).toBe('另一张')
    expect(find('not-visible').exists()).toBe(false)
    expect(ui.push).not.toHaveBeenCalled()
  }

  it('the first read, refused', async () => {
    const late = deferred<Dashboard>()
    api.getDashboard.mockReturnValueOnce(late.promise)
    await mountView()
    await openOther()
    late.reject(pageRefused)
    await flushPromises()
    expectOther()
  })

  it.each([['refused', true], ['answered', false]])('the read after a refused card, %s', async (_name, refused) => {
    await mountView()
    const late = deferred<Dashboard>()
    await revokeChart7(late.promise)
    await openOther()
    if (refused) late.reject(pageRefused)
    else late.resolve(without([7]))
    await flushPromises()
    expectOther()
  })

  it.each([['refused as not visible', pageRefused], ['done', null]])('deleting, %s', async (_name, error) => {
    await mountView()
    const late = deferred<undefined>()
    api.deleteDashboard.mockReturnValue(late.promise)
    await click('delete-dashboard')
    await openOther()
    if (error) late.reject(error)
    else late.resolve(undefined)
    await flushPromises()
    expectOther()
  })

  it('saving, refused', async () => {
    await mountView(currentUsers.EDITOR, { mode: 'edit' })
    const late = deferred<Dashboard>()
    api.updateDashboard.mockReturnValue(late.promise)
    await click('save-dashboard')
    routeState.query = {}
    await openOther()
    late.reject(pageRefused)
    await flushPromises()
    expectOther()
  })
})

describe('DashboardView: filters without a chart the user may see', () => {
  const shown = () => wrapper.getComponent(FilterBar).props('filters').map((f: { id: string }) => f.id)

  it('are not in the bar and not in the SQL request while viewing; editing shows all', async () => {
    // f_region acts on 7 and 8, f_order_date on 7 only.
    api.getDashboard.mockResolvedValue(without([7]))
    await mountView()
    expect(shown()).toEqual(['f_region'])
    await click('card-view-sql-8')
    expect(api.getDashboardChartSql.mock.lastCall![2].filterValues).toEqual([])
    await click('enter-edit')
    expect(shown()).toEqual(['f_region', 'f_order_date'])
    expect(wrapper.getComponent(FilterConfigDialog).props('filters')).toHaveLength(2)
  })

  it('nor do filters on another dataset or an empty dashboard show, for ADMIN either', async () => {
    api.getDashboard.mockResolvedValue({ ...salesDashboard, filters: [{ ...orderDateFilter, datasetId: 5 }, regionFilter] })
    await mountView(currentUsers.ADMIN)
    expect(shown()).toEqual(['f_region'])
    wrapper.unmount()
    api.getDashboard.mockResolvedValue({ ...other, id: 10, filters: [regionFilter] })
    await mountView(currentUsers.ADMIN)
    expect(find('filter-bar').exists()).toBe(false)
  })
})

describe('DashboardView: editing with a chart the owner may not see', () => {
  const [first, ...rest] = salesDashboard.layout
  const crossFiltered = { ...salesDashboard, layout: [{ ...first, crossFilter }, ...rest] }
  const sent = () => api.updateDashboard.mock.lastCall![1]
  const refusedItems = () => wrapper.findAll('[data-test="refused-item"]').map((n) => n.text())
  function refuseSave(...fieldErrors: FieldError[]): void {
    api.updateDashboard.mockRejectedValueOnce(new ApiError(400, { code: 'VALIDATION_FAILED', message: 'x', fieldErrors }))
    ui.handleApiError.mockImplementationOnce(
      (e: ApiError, options?: { onFieldErrors?: (errors: Record<string, string>, e: ApiError) => void }) =>
        options?.onFieldErrors?.(fieldErrorMap(e.fieldErrors), e))
  }

  it('says on top and in the card what saving clears, only while editing', async () => {
    api.getDashboard.mockResolvedValue(without([7]))
    await mountView()
    expect(find('hidden-charts-notice').exists()).toBe(false)
    await click('enter-edit')
    expect(find('hidden-charts-notice').text()).toBe(
      '当前仪表盘包含你无权查看的图表，你可以调整位置或将其移除；保存仪表盘将一并清除不可见图表的联动配置（如有），如需保留请联系管理员操作。',
    )
    expect(find('restricted-chart-7').text()).toContain('可调整位置或移除')
    expect(find('restricted-chart-notice-7').text()).toContain('保存仪表盘将一并清除不可见图表的联动配置（如有）')
    expect(find('card-cross-filter-7').exists()).toBe(false)
    expect(find('card-cross-filter-8').exists()).toBe(true)
  })

  it('moves it and saves, keeping it excluded from the filters', async () => {
    const filters = [{ ...regionFilter, excludedChartIds: [7] }]
    api.getDashboard.mockResolvedValue(without([7], { ...salesDashboard, filters }))
    await mountView(currentUsers.EDITOR, { mode: 'edit' })
    wrapper.getComponent(DashboardGrid).vm.$emit('update:modelValue', layoutShown().map((i) => (i.chartId === 7 ? { ...i, y: 9 } : i)))
    await click('save-dashboard')
    expect(sent().layout[0]).toMatchObject({ chartId: 7, y: 9 })
    expect(sent().layout[0].crossFilter ?? null).toBeNull()
    expect(sent().filters[0].excludedChartIds).toEqual([7])
  })

  it('removes it, and the notice goes', async () => {
    api.getDashboard.mockResolvedValue(without([7]))
    await mountView(currentUsers.EDITOR, { mode: 'edit' })
    await click('card-remove-7')
    expect(find('hidden-charts-notice').exists()).toBe(false)
    await click('save-dashboard')
    expect(sent().layout.map((i: DashboardLayoutItem) => i.chartId)).toEqual([8, 9])
  })

  it('may see it again after all: removed and added, it is a normal card', async () => {
    api.getDashboard.mockResolvedValue(without([7]))
    await mountView(currentUsers.EDITOR, { mode: 'edit' })
    await click('card-remove-7')
    wrapper.getComponent(AddChartDialog).vm.$emit('add', chartPage.items.find((c) => c.id === 7))
    await flushPromises()
    expect(cards()).toContain(7)
    expect(find('restricted-chart-7').exists()).toBe(false)
  })

  it('access taken away while editing: the draft stays, without the cross filter that saving would refuse', async () => {
    api.getDashboard.mockResolvedValue(crossFiltered)
    await mountView(currentUsers.EDITOR, { mode: 'edit' })
    await find('edit-name-input').setValue('改到一半')
    await click('card-cross-filter-7')
    expect(wrapper.getComponent(CrossFilterDialog).props('chart')).not.toBeNull()
    await revokeChart7({ ...without([7], crossFiltered), name: '别人改的', version: 9 })
    expect(wrapper.getComponent(CrossFilterDialog).props('chart')).toBeNull()
    expect(mode()).toBe('edit')
    expect((find('edit-name-input').element as HTMLInputElement).value).toBe('改到一半')
    expect(find('hidden-charts-notice').exists()).toBe(true)
    await click('save-dashboard')
    // The content on the page is still that of version 4.
    expect(sent()).toMatchObject({ name: '改到一半', version: 4 })
    expect(sent().layout[0].crossFilter ?? null).toBeNull()
  })

  it('access taken away while editing does not count as a change of the draft', async () => {
    api.getDashboard.mockResolvedValue(crossFiltered)
    await mountView(currentUsers.EDITOR, { mode: 'edit' })
    await revokeChart7(without([7], crossFiltered))
    await click('exit-edit')
    expect(ui.confirm).not.toHaveBeenCalled()
    expect(mode()).toBe('view')
  })

  it('a new chart refused as NOT_VISIBLE, with the filter that would act on it: both are listed, no name', async () => {
    await mountView(currentUsers.EDITOR, { mode: 'edit' })
    wrapper.getComponent(AddChartDialog).vm.$emit('add', { ...chartPage.items[0], id: 30, name: '别人的机密' })
    await flushPromises()
    refuseSave(
      { field: 'layout[3].chartId', code: 'NOT_VISIBLE', message: '你无权查看这张图表，不能添加到仪表盘' },
      { field: 'filters[0].excludedChartIds', code: 'NOT_GRANTED', message: '不能让筛选器作用到更多图表，请排除新加的图表' },
    )
    await click('save-dashboard')
    expect(refusedItems()).toEqual([
      '第 4 张图表「无权查看的图表」：你无权查看这张图表，不能添加到仪表盘',
      '第 1 个筛选器「区域」：不能让筛选器作用到更多图表，请排除新加的图表',
    ])
    expect(find('restricted-chart-30').text()).toContain('请移除后再保存仪表盘')
    // Nothing on the saved dashboard is hidden, so saving clears nothing.
    expect(find('hidden-charts-notice').exists()).toBe(false)
    expect(find('restricted-chart-notice-30').exists()).toBe(false)
    expect(wrapper.text()).not.toContain('别人的机密')
    await click('card-remove-30')
    await click('save-dashboard')
    expect(mode()).toBe('view')
  })

  it('a cross filter refused as NOT_VISIBLE: says so, and the next save goes without it', async () => {
    api.getDashboard.mockResolvedValue(crossFiltered)
    await mountView(currentUsers.EDITOR, { mode: 'edit' })
    refuseSave({ field: 'layout[0].crossFilter', code: 'NOT_VISIBLE', message: '你无权查看这张图表，不能为其配置联动' })
    await click('save-dashboard')
    expect(refusedItems()).toEqual(['第 1 张图表「无权查看的图表」的联动：你无权查看这张图表，不能为其配置联动'])
    expect(find('hidden-charts-notice').exists()).toBe(true)
    await click('save-dashboard')
    expect(sent().layout[0].crossFilter ?? null).toBeNull()
    expect(mode()).toBe('view')
  })
})

describe('DashboardView: a new chart on the way back from the editor', () => {
  it('not visible to the user: taken out again, said once', async () => {
    api.updateDashboard.mockRejectedValueOnce(new ApiError(400, {
      code: 'VALIDATION_FAILED', message: 'x',
      fieldErrors: [{ field: 'layout[3].chartId', code: 'NOT_VISIBLE', message: '你无权查看这张图表，不能添加到仪表盘' }],
    }))
    ui.handleApiError.mockImplementationOnce((e: ApiError, options) => options.onFieldErrors(fieldErrorMap(e.fieldErrors), e))
    api.getChart.mockImplementation((id: number) => (id === 30 ? Promise.reject(chartRefused) : Promise.resolve({ ...savedBarChart, id })))
    const replace = async ({ state }: { state: unknown }) => {
      history.replaceState(state, '')
      await mountView(currentUsers.EDITOR, { mode: 'edit' })
    }
    await returnWithChart({ replace } as unknown as Router, 10, 30)
    expect(ui.showErrorToast).toHaveBeenCalledExactlyOnceWith(expect.objectContaining({
      message: '新图表没有加到仪表盘。第 4 张图表「图表 #30」：你无权查看这张图表，不能添加到仪表盘',
    }))
    ui.showErrorToast.mockClear()
    expect(ui.handleApiError).toHaveBeenCalledTimes(1)
    expect(layoutShown().map((i) => i.chartId)).toEqual([7, 8, 9])
  })
})

describe('DashboardView: charts that not everybody may see, while editing (#664)', () => {
  const notice = () => find('limited-charts-notice')
  const own = { ...chartPage.items[0], id: 30, name: '新图表', visibility: 'SPECIFIC_USERS' as const, visibleUserCount: 0, ownerId: 2 }
  const toCharts = (c: typeof own): DashboardChartSummary =>
    ({ id: c.id, accessible: true, visibility: c.visibility, name: c.name, chartType: c.chartType, datasetId: c.datasetId, ownerId: c.ownerId, ownerName: c.ownerName })
  const saveAnswers = (dashboard: Dashboard, added: DashboardChartSummary) =>
    api.updateDashboard.mockImplementation((_id: number, body: Partial<Dashboard> & { version: number }) =>
      Promise.resolve({ ...dashboard, ...body, charts: [...dashboard.charts, added], version: body.version + 1 }))
  async function returnWithNewChart(): Promise<void> {
    const replace = async ({ state }: { state: unknown }) => {
      history.replaceState(state, '')
      await mountView(currentUsers.EDITOR, { mode: 'edit' })
    }
    await returnWithChart({ replace } as unknown as Router, 10, 30)
  }
  async function add(chart: object): Promise<void> {
    wrapper.getComponent(AddChartDialog).vm.$emit('add', chart)
    await flushPromises()
  }

  it('a new chart, back from the editor: added and saved as before, with the notice', async () => {
    saveAnswers(salesDashboard, toCharts(own))
    await returnWithNewChart()
    expect(ui.success).toHaveBeenCalledWith('已创建图表并添加到仪表盘')
    expect(api.updateDashboard).toHaveBeenCalledTimes(1)
    expect(notice().text()).toContain('以下图表还没有对同一批人开放，不在图表可见范围里的人打开仪表盘会看到“无权查看”')
    expect(find('limited-chart-30').text()).toBe('「新图表」到图表页点“可见范围”修改')
  })

  it('an existing chart: named as soon as it is in the draft, not in the way of saving, gone with the chart', async () => {
    await mountView(currentUsers.EDITOR, { mode: 'edit' })
    expect(notice().exists()).toBe(false)
    await add({ ...chartPage.items[0], id: 31, name: '公开的', visibility: 'ALL_USERS' })
    expect(notice().exists()).toBe(false)
    await add(own)
    await add({ ...own, id: 32, name: '别人的', ownerId: 1, ownerName: '管理员' })
    expect(find('limited-chart-32').text()).toBe('「别人的」请联系所有者 管理员 修改')
    expect(notice().findAll('li')).toHaveLength(2)
    await click('card-remove-30')
    expect(notice().findAll('li')).toHaveLength(1)
    await click('save-dashboard')
    expect(api.updateDashboard.mock.lastCall![1].layout.map((i: DashboardLayoutItem) => i.chartId)).toEqual([7, 8, 9, 31, 32])
    expect(mode()).toBe('view')
    expect(notice().exists()).toBe(false)
  })

  it('a chart that has long been on the dashboard: only while editing', async () => {
    const [first, ...others] = salesDashboard.charts
    api.getDashboard.mockResolvedValue({ ...salesDashboard, charts: [{ ...first, visibility: 'SPECIFIC_USERS' }, ...others] })
    await mountView()
    expect(notice().exists()).toBe(false)
    await click('enter-edit')
    expect(find('limited-chart-7').exists()).toBe(true)
  })

  it('nobody else may see the dashboard: nothing is said until that changes', async () => {
    const mine: Dashboard = { ...salesDashboard, visibility: 'SPECIFIC_USERS', visibleUserCount: 0 }
    api.getDashboard.mockResolvedValue(mine)
    saveAnswers(mine, toCharts(own))
    await returnWithNewChart()
    await add({ ...own, id: 31 })
    expect(notice().exists()).toBe(false)
    await click('set-visibility')
    visibilityDialog().vm.$emit('saved', {
      settings: { visibility: 'SPECIFIC_USERS', users: [{}], version: 6 }, previousVersion: 5,
    })
    await flushPromises()
    // There may be the same people on both lists.
    expect(notice().text()).toContain('以下图表可能还没有对同一批人开放，不在图表可见范围里的人打开仪表盘会看到“无权查看”')
    expect(notice().findAll('li')).toHaveLength(2)
  })

  it('another dashboard was opened before the new chart was saved: nothing about it there', async () => {
    const late = deferred<Dashboard>()
    api.updateDashboard.mockReturnValue(late.promise)
    const back = returnWithNewChart()
    await flushPromises()
    api.getDashboard.mockResolvedValue({ ...other, id: 20 })
    await wrapper.setProps({ dashboardId: 20 })
    await flushPromises()
    late.resolve({ ...salesDashboard, layout: [{ chartId: 30, x: 0, y: 0, w: 6, h: 4 }], charts: [toCharts(own)] })
    await back
    await flushPromises()
    expect(mode()).toBe('edit')
    expect(notice().exists()).toBe(false)
    expect(layoutShown()).toEqual([])
  })
})

describe('DashboardView: the visibility of the dashboard', () => {
  const change = (previousVersion: number, version = previousVersion + 1) =>
    ({ settings: { visibility: 'SPECIFIC_USERS', users: [{}, {}], version }, previousVersion })
  async function saveVisibility(previousVersion: number): Promise<void> {
    await click('set-visibility')
    visibilityDialog().vm.$emit('saved', change(previousVersion))
    await flushPromises()
  }

  it('everybody sees the label, ADMIN and the EDITOR who owns it can change it', async () => {
    for (const [user, allowed] of [
      [currentUsers.ADMIN, true], [currentUsers.EDITOR, true], [{ ...currentUsers.EDITOR, id: 99 }, false],
      [currentUsers.VIEWER, false], [{ ...currentUsers.VIEWER, id: 2 }, false],
    ] as const) {
      await mountView(user)
      expect(find('visibility').text()).toBe('所有人')
      expect(find('set-visibility').exists()).toBe(allowed)
      wrapper.unmount()
    }
  })

  it('opens with the notice; the draft counts only while editing', async () => {
    await mountView()
    await click('set-visibility')
    expect(visibilityDialog().props()).toMatchObject({ kind: 'DASHBOARD', resource: { id: 10, name: '销售总览', ownerId: 2 } })
    expect(wrapper.getComponent(DashboardVisibilityNotice).props()).toMatchObject({ dashboardId: 10, draft: undefined })
    visibilityDialog().vm.$emit('close')
    await click('enter-edit')
    await click('set-visibility')
    expect(wrapper.getComponent(DashboardVisibilityNotice).props('draft')).toEqual({
      charts: salesDashboard.charts, publishesConditions: true,
    })
  })

  it('hands on to the dialog that a refusal may come from a chart the user may not see', async () => {
    api.getDashboard.mockResolvedValue(without([7]))
    await mountView()
    await click('set-visibility')
    expect(find('refusal-hint').text()).toContain('原因可能来自仪表盘里你无权查看的图表')
  })

  it('while editing: the draft stays, and the next save uses the new version', async () => {
    await mountView(currentUsers.EDITOR, { mode: 'edit' })
    await find('edit-name-input').setValue('改到一半')
    await saveVisibility(4)
    expect(visibilityDialog().exists()).toBe(false)
    expect(find('visibility').text()).toBe('指定 2 人')
    expect(mode()).toBe('edit')
    expect((find('edit-name-input').element as HTMLInputElement).value).toBe('改到一半')
    await click('save-dashboard')
    expect(api.updateDashboard.mock.lastCall![1]).toMatchObject({ name: '改到一半', version: 5 })
  })

  it('somebody saved the content before the dialog was opened: the page keeps its version, so its save conflicts', async () => {
    await mountView(currentUsers.EDITOR, { mode: 'edit' })
    await saveVisibility(6)
    expect(find('visibility').text()).toBe('指定 2 人')
    await click('save-dashboard')
    expect(api.updateDashboard.mock.lastCall![1].version).toBe(4)
  })

  it('an answer from before the change does not bring the old version back', async () => {
    await mountView()
    const late = deferred<Dashboard>()
    await revokeChart7(late.promise)
    await saveVisibility(4)
    late.resolve(without([7, 8]))
    await flushPromises()
    expect(find('visibility').text()).toBe('指定 2 人')
    // What it says about the charts still counts.
    expect(cards()).toEqual([9])
    await click('enter-edit')
    await click('save-dashboard')
    expect(api.updateDashboard.mock.lastCall![1].version).toBe(5)
  })

  it('cannot be opened while the dashboard is being saved or deleted', async () => {
    await mountView()
    api.deleteDashboard.mockReturnValue(new Promise(() => {}))
    expect(find('set-visibility').attributes('disabled')).toBeUndefined()
    await click('delete-dashboard')
    expect(find('set-visibility').attributes('disabled')).toBeDefined()
    wrapper.unmount()

    await mountView(currentUsers.EDITOR, { mode: 'edit' })
    api.updateDashboard.mockReturnValue(new Promise(() => {}))
    expect(find('set-visibility').attributes('disabled')).toBeUndefined()
    await click('save-dashboard')
    expect(find('set-visibility').attributes('disabled')).toBeDefined()
  })

  it('refused: not visible changes the page, a missing dashboard leads to the list, the rest is a toast', async () => {
    const refuse = async (e: ApiError) => {
      await mountView(currentUsers.EDITOR, { mode: 'edit' })
      await find('edit-name-input').setValue('改到一半')
      await click('set-visibility')
      visibilityDialog().vm.$emit('refused', e)
      await flushPromises()
      expect(visibilityDialog().exists()).toBe(false)
    }
    await refuse(pageRefused)
    expect(find('not-visible').exists()).toBe(true)
    expect(ui.handleApiError).not.toHaveBeenCalled()
    wrapper.unmount()

    const forbidden = new ApiError(403, { code: 'FORBIDDEN', message: 'x' })
    await refuse(forbidden)
    expect(ui.handleApiError).toHaveBeenLastCalledWith(forbidden)
    expect((find('edit-name-input').element as HTMLInputElement).value).toBe('改到一半')
    expect(ui.replace).not.toHaveBeenCalled()
    wrapper.unmount()

    await refuse(new ApiError(404, { code: 'NOT_FOUND', message: 'x' }))
    expect(ui.replace).toHaveBeenCalledWith('/dashboards')
  })

  it('closes when another dashboard is opened', async () => {
    await mountView()
    await click('set-visibility')
    api.getDashboard.mockResolvedValue(other)
    await wrapper.setProps({ dashboardId: 20 })
    await flushPromises()
    expect(visibilityDialog().exists()).toBe(false)
  })
})
