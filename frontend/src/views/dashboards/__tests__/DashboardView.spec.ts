// Unit tests for DashboardView.vue (PRD US-60～63, US-35, US-47, US-73, AC-01):
// view/edit modes & permission fallback, independent chart loading & error isolation,
// DashboardGrid layout save + 409 VERSION_CONFLICT + useUnsavedGuard, add/duplicate/remove/create
// chart flows (US-62), selective filter re-query, reset without URL mutation, and stale filter recovery.
import { createPinia, setActivePinia } from 'pinia'
import { returnWithChart } from '../../../router/chartReturn'
import type { Router } from 'vue-router'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { reactive } from 'vue'
import { flushPromises, mount, type VueWrapper } from '@vue/test-utils'
import { ElDatePicker, ElInput, ElSelect } from 'element-plus'
import { ApiError, fieldErrorMap } from '../../../api/errors'
import { AddChartDialog, CrossFilterDialog, DashboardGrid, FilterConfigDialog } from '../../../components/dashboard'
import type { ChartSummary, CurrentUser, Dashboard, DashboardLayoutItem, FieldError } from '../../../api/types'
import { useAuthStore } from '../../../stores/auth'
import { useUiStore } from '../../../stores/ui'
import { chartPage, savedBarChart, savedTableChart } from '../../../test/fixtures/charts'
import {
  orderDateFilter,
  regionFilter,
  regionFilterValues,
  salesDashboard,
  savedCustomersKpiChart,
} from '../../../test/fixtures/dashboards'
import { dashboardGeneratedSql, generatedSql } from '../../../test/fixtures/generatedSql'
import { barRegionAmount, kpiTarget, tableDetailTruncated } from '../../../test/fixtures/queryResults'
import { currentUsers } from '../../../test/fixtures/users'
import { DASHBOARD_PUBLISH_NOTICE } from '../../../utils/datasourceAccess'
import DashboardView from '../DashboardView.vue'

// Mock ECharts so ChartContainer can reach `ready` deterministically.
vi.mock('../../../components/chart/echarts', () => ({
  init: () => {
    const handlers: Record<string, (() => void)[]> = {}
    return {
      setOption: () => {
        handlers.finished?.forEach((fn) => fn())
      },
      resize: vi.fn(),
      dispose: vi.fn(),
      on: (event: string, fn: () => void) => {
        ;(handlers[event] ??= []).push(fn)
      },
    }
  },
}))

// Stub GridStack so DashboardGrid mounts cleanly in jsdom without layout engine quirks.
vi.mock('gridstack', () => ({
  GridStack: {
    init: () => ({
      on: vi.fn(),
      offAll: vi.fn(),
      destroy: vi.fn(),
      batchUpdate: vi.fn(),
      makeWidget: vi.fn(),
      removeWidget: vi.fn(),
      load: vi.fn(),
      update: vi.fn(),
      setStatic: vi.fn(),
      cellHeight: vi.fn(),
      margin: vi.fn(),
      mode: vi.fn(),
      isIgnoreChangeCB: () => false,
    }),
  },
}))

const api = vi.hoisted(() => ({
  getDashboard: vi.fn(),
  updateDashboard: vi.fn(),
  deleteDashboard: vi.fn(),
  getDashboardChartData: vi.fn(),
  getDashboardChartSql: vi.fn(),
  listDashboardFilterValues: vi.fn(),
  getChart: vi.fn(),
  getChartData: vi.fn(),
  getChartSql: vi.fn(),
  listCharts: vi.fn(),
  deleteChart: vi.fn(),
}))
vi.mock('../../../api/endpoints/dashboards', () => ({
  getDashboard: api.getDashboard,
  updateDashboard: api.updateDashboard,
  deleteDashboard: api.deleteDashboard,
  getDashboardChartData: api.getDashboardChartData,
  getDashboardChartSql: api.getDashboardChartSql,
  listDashboardFilterValues: api.listDashboardFilterValues,
}))
vi.mock('../../../api/endpoints/charts', () => ({
  getChart: api.getChart,
  getChartData: api.getChartData,
  getChartSql: api.getChartSql,
  listCharts: api.listCharts,
  deleteChart: api.deleteChart,
}))

const routeState = reactive<{ params: Record<string, string>; query: Record<string, string> }>({
  params: { id: '10' },
  query: {},
})

const ui = vi.hoisted(() => ({
  info: vi.fn(),
  success: vi.fn(),
  warning: vi.fn(),
  confirm: vi.fn(),
  handleApiError: vi.fn(),
  showErrorToast: vi.fn(),
  push: vi.fn(),
  replace: vi.fn(),
}))
vi.mock('element-plus', async (importOriginal) => ({
  ...(await importOriginal<typeof import('element-plus')>()),
  ElMessage: { info: ui.info, success: ui.success, warning: ui.warning },
  ElMessageBox: { confirm: ui.confirm },
}))
vi.mock('../../../utils/handleError', () => ({
  handleApiError: ui.handleApiError,
  showErrorToast: ui.showErrorToast,
}))
vi.mock('vue-router', async (importOriginal) => ({
  ...(await importOriginal<typeof import('vue-router')>()),
  useRoute: () => routeState,
  useRouter: () => ({
    push: ui.push,
    replace: ui.replace,
  }),
}))

let wrapper: VueWrapper

function setUser(user: CurrentUser): void {
  const auth = useAuthStore()
  auth.user = user
  auth.loaded = true
}

function setupDefaultMocks(dash: Dashboard = salesDashboard): void {
  api.getDashboard.mockResolvedValue(dash)
  api.updateDashboard.mockImplementation((_id: number, body: { name: string; description?: string | null; layout: DashboardLayoutItem[]; filters: Dashboard['filters']; version: number }) =>
    Promise.resolve({
      ...dash,
      name: body.name,
      description: body.description ?? null,
      layout: body.layout,
      filters: body.filters,
      version: body.version + 1,
    }),
  )
  api.deleteDashboard.mockResolvedValue(undefined)
  api.listDashboardFilterValues.mockResolvedValue(regionFilterValues)
  api.listCharts.mockResolvedValue(chartPage)
  api.getChart.mockImplementation((chartId: number) => {
    if (chartId === 7) return Promise.resolve(savedBarChart)
    if (chartId === 8) return Promise.resolve(savedTableChart)
    return Promise.resolve(savedCustomersKpiChart)
  })
  api.getChartData.mockResolvedValue(barRegionAmount)
  api.getChartSql.mockResolvedValue(generatedSql)
  api.getDashboardChartSql.mockResolvedValue({ ...generatedSql, ignoredFilterIds: [] })
  api.getDashboardChartData.mockImplementation((_dashId: number, chartId: number) => {
    if (chartId === 7) return Promise.resolve(barRegionAmount)
    if (chartId === 8) return Promise.resolve(tableDetailTruncated)
    return Promise.resolve(kpiTarget)
  })
}

async function mountView(
  user: CurrentUser = currentUsers.EDITOR,
  query: Record<string, string> = {},
): Promise<VueWrapper> {
  setUser(user)
  routeState.query = { ...query }
  wrapper = mount(DashboardView, {
    props: { dashboardId: 10 },
    attachTo: document.body,
  })
  await flushPromises()
  return wrapper
}

beforeEach(() => {
  setActivePinia(createPinia())
  vi.clearAllMocks()
  routeState.params = { id: '10' }
  routeState.query = {}
  ui.confirm.mockResolvedValue('confirm')
  ui.replace.mockImplementation((loc: { query?: Record<string, string> }) => {
    routeState.query = { ...(loc.query ?? {}) }
    return Promise.resolve()
  })
  setupDefaultMocks()
})

afterEach(() => {
  wrapper?.unmount()
  document.body.innerHTML = ''
})

async function mountReturn(user = currentUsers.EDITOR, dashboardId = 10) {
  const replace = async ({ state }: { state: unknown }) => {
    history.replaceState(state, '')
    await mountView(user, { mode: 'edit' })
  }
  await returnWithChart({ replace } as unknown as Router, dashboardId, 30)
}

describe('DashboardView', () => {
  it('keeps redacted cards in the layout without querying or offering chart actions', async () => {
    const charts = salesDashboard.charts.map((c) => c.id === 7
      ? { ...c, accessible: false, name: null, chartType: null, datasetId: null }
      : c)
    setupDefaultMocks({ ...salesDashboard, charts })
    await mountView(currentUsers.EDITOR)
    expect(wrapper.text()).toContain('无权查看')
    expect(wrapper.find('[data-test="card-view-sql-7"]').exists()).toBe(false)
    expect(wrapper.find('[data-test="card-open-7"]').exists()).toBe(false)
    expect(api.getDashboardChartData.mock.calls.map((c) => c[1])).toEqual([8, 9])
  })

  it('still loads cards when an older server omits visibility and accessible', async () => {
    const charts = salesDashboard.charts.map((chart) => ({ ...chart, accessible: undefined }))
    api.getDashboard.mockResolvedValue({ ...salesDashboard, visibility: undefined, charts })
    await mountView()
    expect(api.getDashboardChartData).toHaveBeenCalledTimes(3)
    expect(wrapper.text()).not.toContain('无权查看')
  })

  it('renders charts independently in view mode and isolates single-chart errors (US-60, US-47)', async () => {
    api.getDashboardChartData.mockImplementation((_dashId: number, chartId: number) => {
      if (chartId === 7) {
        return Promise.reject(
          new ApiError(504, { code: 'QUERY_TIMEOUT', message: '查询超时', requestId: 'req-timeout-7' }),
        )
      }
      if (chartId === 8) return Promise.resolve(tableDetailTruncated)
      return Promise.resolve(kpiTarget)
    })

    await mountView(currentUsers.VIEWER)

    expect(wrapper.get('[data-test="dashboard-view"]').attributes('data-mode')).toBe('view')
    expect(wrapper.find('[data-test="enter-edit"]').exists()).toBe(false)
    expect(wrapper.find('[data-test="delete-dashboard"]').exists()).toBe(false)

    // Chart 7 errored, while Chart 8 and Chart 9 rendered independently!
    const card7 = wrapper.get('[data-test="dashboard-chart-card-7"] [data-testid="chart-container"]')
    const card8 = wrapper.get('[data-test="dashboard-chart-card-8"] [data-testid="chart-container"]')
    const card9 = wrapper.get('[data-test="dashboard-chart-card-9"] [data-testid="chart-container"]')
    expect(card7.attributes('data-render-state')).toBe('error')
    expect(card7.text()).toContain('查询超时')
    expect(card8.attributes('data-render-state')).toBe('ready')
    expect(card9.attributes('data-render-state')).toBe('ready')
  })

  it('leaves the login redirect to the global handler if loading the dashboard returns 401', async () => {
    api.getDashboard.mockRejectedValueOnce(new ApiError(401, {
      code: 'UNAUTHENTICATED',
      message: '请重新登录',
    }))
    await mountView()
    expect(ui.replace).not.toHaveBeenCalled()
    expect(ui.handleApiError).not.toHaveBeenCalled()
  })

  it('rejects ?mode=edit for VIEWER and non-owner EDITOR and falls back to view mode (AC-01)', async () => {
    await mountView(currentUsers.VIEWER, { mode: 'edit' })
    expect(wrapper.get('[data-test="dashboard-view"]').attributes('data-mode')).toBe('view')
    expect(ui.warning).toHaveBeenCalledWith('无权编辑该仪表盘，已切换为查看模式')
    expect(ui.replace).toHaveBeenCalledWith({ path: '/dashboards/10', query: {} })
    wrapper.unmount()

    // Non-owner EDITOR (id 99) opening EDITOR(id 2)'s dashboard with ?mode=edit
    vi.clearAllMocks()
    setupDefaultMocks()
    await mountView({ ...currentUsers.EDITOR, id: 99 }, { mode: 'edit' })
    expect(wrapper.get('[data-test="dashboard-view"]').attributes('data-mode')).toBe('view')
    expect(ui.warning).toHaveBeenCalledWith('无权编辑该仪表盘，已切换为查看模式')
  })

  it('guards unsaved changes when leaving edit mode and saves with optimistic version (US-61, US-73)', async () => {
    await mountView(currentUsers.EDITOR, { mode: 'edit' })
    expect(wrapper.get('[data-test="dashboard-view"]').attributes('data-mode')).toBe('edit')

    // Modify name so draft becomes dirty
    await wrapper.get('[data-test="edit-name-input"]').setValue('销售总览（新版）')
    await flushPromises()

    // Cancel leaving edit mode keeps user in edit mode
    ui.confirm.mockRejectedValueOnce('cancel')
    await wrapper.get('[data-test="exit-edit"]').trigger('click')
    await flushPromises()
    expect(ui.confirm).toHaveBeenCalledWith('有未保存的修改，确定要离开吗？', '未保存的修改', expect.any(Object))
    expect(wrapper.get('[data-test="dashboard-view"]').attributes('data-mode')).toBe('edit')

    // Save sends PUT with version=4 and exits edit mode
    await wrapper.get('[data-test="save-dashboard"]').trigger('click')
    await flushPromises()
    expect(api.updateDashboard).toHaveBeenCalledWith(
      10,
      expect.objectContaining({
        name: '销售总览（新版）',
        version: 4,
      }),
    )
    expect(wrapper.get('[data-test="dashboard-view"]').attributes('data-mode')).toBe('view')
    expect(wrapper.get('[data-test="title"]').text()).toBe('销售总览（新版）')
  })

  it('saves a dashboard whose layout items carry crossFilter: null, sending no cross filter (#434)', async () => {
    const layout = salesDashboard.layout.map((item) => ({ ...item, crossFilter: null }))
    setupDefaultMocks({ ...salesDashboard, layout })
    await mountView(currentUsers.EDITOR, { mode: 'edit' })
    await wrapper.get('[data-test="edit-name-input"]').setValue('改名')
    await wrapper.get('[data-test="save-dashboard"]').trigger('click')
    await flushPromises()

    const sent: DashboardLayoutItem[] = api.updateDashboard.mock.calls[0][1].layout
    expect(sent.map((i) => i.chartId)).toEqual([7, 8, 9])
    expect(sent.every((i) => (i.crossFilter ?? null) === null)).toBe(true)
    expect(wrapper.get('[data-test="dashboard-view"]').attributes('data-mode')).toBe('view')
  })

  it('handles 409 VERSION_CONFLICT on save and reloads latest dashboard via useConflictReload (US-73)', async () => {
    const conflictErr = new ApiError(409, {
      code: 'VERSION_CONFLICT',
      message: '已被他人修改',
      details: { currentVersion: 5 },
    })
    api.updateDashboard.mockRejectedValueOnce(conflictErr)

    await mountView(currentUsers.EDITOR, { mode: 'edit' })
    await wrapper.get('[data-test="edit-name-input"]').setValue('冲突标题')
    await wrapper.get('[data-test="save-dashboard"]').trigger('click')
    await flushPromises()

    expect(ui.handleApiError).toHaveBeenCalledWith(conflictErr, expect.any(Object))

    // Trigger shared conflict reload callback ("重新加载（放弃我的修改）")
    api.getDashboard.mockResolvedValueOnce({ ...salesDashboard, name: '服务端最新标题', version: 5 })
    const uiStore = useUiStore()
    uiStore.openConflict(conflictErr)
    await uiStore.conflict?.reload()
    await flushPromises()

    expect((wrapper.get('[data-test="edit-name-input"]').element as HTMLInputElement).value).toBe('服务端最新标题')
  })

  it('locks the draft while saving and restores edit controls if the request fails', async () => {
    await mountView(currentUsers.EDITOR, { mode: 'edit' })
    const name = wrapper.get('[data-test="edit-name-input"]')
    const description = wrapper.get('[data-test="edit-description-input"]')
    const grid = wrapper.getComponent(DashboardGrid)
    await name.setValue('正在保存的标题')

    let rejectSave!: (error: ApiError) => void
    api.updateDashboard.mockReturnValueOnce(new Promise((_resolve, reject) => { rejectSave = reject }))
    const save = wrapper.get('[data-test="save-dashboard"]')
    await save.trigger('click')
    await flushPromises()

    expect(name.attributes('disabled')).toBeDefined()
    expect(description.attributes('disabled')).toBeDefined()
    expect(grid.props('editable')).toBe(false)
    for (const action of ['add-chart', 'new-chart', 'config-filters', 'exit-edit', 'card-remove-7']) {
      expect(wrapper.get(`[data-test="${action}"]`).attributes('disabled')).toBeDefined()
    }

    // Reject delayed component events as well as new user input while the request is pending.
    wrapper.getComponent(ElInput).vm.$emit('update:modelValue', '上次请求待回包时的标题')
    grid.vm.$emit('update:modelValue', [])
    grid.vm.$emit('remove', 7)
    wrapper.getComponent(AddChartDialog).vm.$emit('add', chartPage.items[0])
    wrapper.getComponent(FilterConfigDialog).vm.$emit('save', [])
    rejectSave(new ApiError(503, { code: 'QUERY_BUSY', message: '服务暂不可用' }))
    await flushPromises()

    expect(name.attributes('disabled')).toBeUndefined()
    expect(description.attributes('disabled')).toBeUndefined()
    expect(grid.props('editable')).toBe(true)
    expect((name.element as HTMLInputElement).value).toBe('正在保存的标题')
    await save.trigger('click')
    await flushPromises()
    expect(api.updateDashboard).toHaveBeenLastCalledWith(10, expect.objectContaining({
      name: '正在保存的标题',
      layout: salesDashboard.layout,
      filters: salesDashboard.filters,
      version: salesDashboard.version,
    }))
    expect(wrapper.get('[data-test="title"]').text()).toBe('正在保存的标题')
  })

  it('adds existing chart to bottom, prevents duplicate addition, removes block without deleting chart (US-62)', async () => {
    const newChartSummary: ChartSummary = {
      id: 20,
      name: '他人创建的折线图',
      description: null,
      chartType: 'LINE' as const,
      datasetId: 1,
      datasetName: '订单',
      visibility: 'SPECIFIC_USERS',
      visibleUserCount: 0,
      ownerId: 1,
      ownerName: '管理员',
      version: 1,
      createdAt: '2026-12-01T00:00:00Z',
      updatedAt: '2026-12-02T00:00:00Z',
    }
    api.listCharts.mockResolvedValue({
      items: [...chartPage.items, newChartSummary],
      page: 1,
      size: 10,
      total: 3,
    })

    await mountView(currentUsers.EDITOR, { mode: 'edit' })

    // Open AddChartDialog
    await wrapper.get('[data-test="add-chart"]').trigger('click')
    await flushPromises()

    // Duplicate click on chart 7 warns and does NOT duplicate
    await wrapper.get('[data-test="add-chart-btn-7"]').trigger('click')
    await flushPromises()
    expect(ui.warning).toHaveBeenCalledWith('该图表已在仪表盘中，不能重复添加')

    // Click chart 20 appends at bottom (y = max(y+h) = 7)
    await wrapper.get('[data-test="add-chart-btn-20"]').trigger('click')
    await flushPromises()
    expect(ui.success).toHaveBeenCalledWith('已添加「他人创建的折线图」')

    // Remove chart 8 (was in orderDateFilter.excludedChartIds) — does NOT delete chart itself
    await wrapper.get('[data-test="card-remove-8"]').trigger('click')
    await flushPromises()
    expect(api.deleteChart).not.toHaveBeenCalled()

    // Save verifies chart 20 is at y=7 and chart 8 was pruned from excludedChartIds!
    await wrapper.get('[data-test="save-dashboard"]').trigger('click')
    await flushPromises()
    const payload = api.updateDashboard.mock.calls[0][1]
    expect(payload.layout.find((i: DashboardLayoutItem) => i.chartId === 20)).toEqual({
      chartId: 20,
      x: 0,
      y: 7,
      w: 6,
      h: 4,
    })
    expect(payload.layout.find((i: DashboardLayoutItem) => i.chartId === 8)).toBeUndefined()
    const dateFilterPayload = payload.filters.find((f: Dashboard['filters'][number]) => f.id === 'f_order_date')
    expect(dateFilterPayload.excludedChartIds).toEqual([])
  })

  it('ignores arbitrary append links and mismatched dashboard returns', async () => {
    await mountView(currentUsers.EDITOR, { mode: 'edit', appendChartId: '30' })
    wrapper.unmount()
    await mountReturn(currentUsers.EDITOR, 11)
    expect(api.updateDashboard).not.toHaveBeenCalled()
  })

  it('consumes a return without writing when edit permission was lost', async () => {
    await mountReturn({ ...currentUsers.EDITOR, id: 99 })
    expect(api.updateDashboard).not.toHaveBeenCalled()
    expect(ui.warning).toHaveBeenCalledWith('无权编辑该仪表盘，图表已保存至图表列表')
  })

  it('rolls back the appended draft after a failed write and does not retry on remount', async () => {
    const error = new Error('network error')
    api.updateDashboard.mockRejectedValueOnce(error)
    await mountReturn()
    expect(ui.handleApiError).toHaveBeenCalledWith(error, expect.anything())
    expect(wrapper.getComponent(DashboardGrid).props('modelValue')).toEqual(salesDashboard.layout)
    wrapper.unmount()
    await mountView(currentUsers.EDITOR, { mode: 'edit' })
    expect(api.updateDashboard).toHaveBeenCalledTimes(1)
  })

  it('navigates to /charts/new?dashboardId= and auto-appends once on save (US-62)', async () => {
    await mountView(currentUsers.EDITOR, { mode: 'edit' })
    await wrapper.get('[data-test="new-chart"]').trigger('click')
    expect(ui.push).toHaveBeenCalledWith({ path: '/charts/new', query: { dashboardId: '10' } })
    wrapper.unmount()

    vi.clearAllMocks()
    setupDefaultMocks()
    await mountReturn()

    expect(api.updateDashboard).toHaveBeenCalledTimes(1)
    expect(api.updateDashboard).toHaveBeenCalledWith(
      10,
      expect.objectContaining({
        version: 4,
        layout: expect.arrayContaining([{ chartId: 30, x: 0, y: 7, w: 6, h: 4 }]),
      }),
    )
    // Replaying the same history entry cannot append again.
    expect(routeState.query).toEqual({ mode: 'edit' })
    expect(ui.success).toHaveBeenCalledWith('已创建图表并添加到仪表盘')
    wrapper.unmount()

    await mountView(currentUsers.EDITOR, { mode: 'edit' })
    expect(api.updateDashboard).toHaveBeenCalledTimes(1)
    wrapper.unmount()

    // 409 VERSION_CONFLICT during append auto-save triggers conflict handler cleanly without looping
    vi.clearAllMocks()
    setupDefaultMocks()
    const conflictErr = new ApiError(409, {
      code: 'VERSION_CONFLICT',
      message: '已被他人修改',
      details: { currentVersion: 5 },
    })
    api.updateDashboard.mockRejectedValueOnce(conflictErr)
    await mountReturn()
    expect(ui.handleApiError).toHaveBeenCalledWith(conflictErr)
    expect(wrapper.getComponent(DashboardGrid).props('modelValue')).toContainEqual(
      expect.objectContaining({ chartId: 30 }),
    )
    expect(routeState.query).toEqual({ mode: 'edit' })
  })

  it('keeps the cross filters of the other charts when a new chart is appended automatically (US-64)', async () => {
    const crossFilter = { fields: [{ fieldId: 101 }], excludedChartIds: [8] }
    const [first, ...rest] = salesDashboard.layout
    setupDefaultMocks({ ...salesDashboard, layout: [{ ...first, crossFilter: { ...crossFilter, stale: true } }, ...rest] })
    await mountReturn()
    const sent: DashboardLayoutItem[] = api.updateDashboard.mock.calls[0][1].layout
    expect(sent.map((i) => i.chartId)).toEqual([7, 8, 9, 30])
    expect(sent[0].crossFilter).toStrictEqual(crossFilter)
  })

  it('global filter changes re-query ONLY affected charts and reset restores defaultValues without touching URL (US-63)', async () => {
    await mountView(currentUsers.VIEWER)
    // Initial mount fetched 3 charts: 7, 8, 9
    expect(api.getDashboardChartData).toHaveBeenCalledTimes(3)
    api.getDashboardChartData.mockClear()

    // Change `f_region` (dataset 1, applies to chart 7 & 8, NOT chart 9 on dataset 2)
    wrapper.findComponent(ElSelect).vm.$emit('update:modelValue', ['华东'])
    await flushPromises()

    const queriedAfterRegion = api.getDashboardChartData.mock.calls.map((c) => c[1])
    expect(queriedAfterRegion.sort()).toEqual([7, 8])
    // Filter values are NEVER written to URL
    expect(ui.replace).not.toHaveBeenCalled()
    expect(routeState.query).toEqual({})

    api.getDashboardChartData.mockClear()

    // Change `f_order_date` (dataset 1, excludes chart 8 → applies ONLY to chart 7!)
    const datePickers = wrapper.findAllComponents(ElDatePicker)
    datePickers[0].vm.$emit('update:modelValue', '2026-03-01')
    await flushPromises()

    const queriedAfterDate = api.getDashboardChartData.mock.calls.map((c) => c[1])
    expect(queriedAfterDate).toEqual([7])

    api.getDashboardChartData.mockClear()

    // Click reset → restores defaultValues (`f_region: []`, `f_order_date: ['2026-01-01', '2026-12-31']`)
    await wrapper.get('[data-test="filter-bar-reset"]').trigger('click')
    await flushPromises()
    const queriedAfterReset = api.getDashboardChartData.mock.calls.map((c) => c[1])
    expect(queriedAfterReset.sort()).toEqual([7, 8])
  })

  it('uses saved filter definitions for chart requests until the dashboard is saved', async () => {
    await mountView(currentUsers.EDITOR, { mode: 'edit' })

    const reboundFilter = {
      ...orderDateFilter,
      name: '仅表格的渠道',
      type: 'SELECT' as const,
      fieldId: 103,
      excludedChartIds: [7],
      defaultValues: ['线上'],
    }
    const newFilter = {
      ...regionFilter,
      id: 'f_new',
      excludedChartIds: [8],
      defaultValues: ['华北'],
    }
    api.getDashboardChartData.mockClear()
    wrapper.getComponent(FilterConfigDialog).vm.$emit('save', [regionFilter, reboundFilter, newFilter])
    await flushPromises()

    expect(wrapper.get('[data-test="draft-filter-notice"]').text()).toContain('保存仪表盘后生效')
    expect(wrapper.find('[data-test="filter-select-f_new"]').exists()).toBe(false)
    expect(api.getDashboardChartData).not.toHaveBeenCalled()

    await wrapper.get('[data-test="card-refresh-7"]').trigger('click')
    await wrapper.get('[data-test="card-refresh-8"]').trigger('click')
    await flushPromises()
    expect(api.getDashboardChartData).toHaveBeenCalledWith(
      10, 7, { filterValues: [{ filterId: orderDateFilter.id, values: orderDateFilter.defaultValues }] }, expect.any(AbortSignal),
    )
    expect(api.getDashboardChartData).toHaveBeenCalledWith(10, 8, { filterValues: [] }, expect.any(AbortSignal))

    api.getDashboardChartData.mockClear()
    await wrapper.get('[data-test="save-dashboard"]').trigger('click')
    await flushPromises()
    expect(wrapper.find('[data-test="draft-filter-notice"]').exists()).toBe(false)
    expect(wrapper.find('[data-test="filter-select-f_new"]').exists()).toBe(true)
    expect(api.getDashboardChartData).toHaveBeenCalledWith(
      10, 7, { filterValues: [{ filterId: newFilter.id, values: newFilter.defaultValues }] }, expect.any(AbortSignal),
    )
    expect(api.getDashboardChartData).toHaveBeenCalledWith(
      10, 8, { filterValues: [{ filterId: reboundFilter.id, values: reboundFilter.defaultValues }] }, expect.any(AbortSignal),
    )
  })

  it('preserves a new edit draft when a stale-filter reload finishes and allows a later retry', async () => {
    await mountView(currentUsers.EDITOR, { mode: 'edit' })

    let finishReload!: (dashboard: Dashboard) => void
    const pendingReload = new Promise<Dashboard>((resolve) => { finishReload = resolve })
    api.getDashboard.mockReturnValueOnce(pendingReload)
    const staleResult = { ...barRegionAmount, ignoredFilterIds: ['f_order_date'] }
    api.getDashboardChartData.mockResolvedValueOnce(staleResult)
    await wrapper.get('[data-test="card-refresh-7"]').trigger('click')
    await flushPromises()
    expect(api.getDashboard).toHaveBeenCalledTimes(2)

    await wrapper.get('[data-test="edit-name-input"]').setValue('慢请求期间的编辑')
    const latest = { ...salesDashboard, name: '服务端标题', version: 5 }
    finishReload(latest)
    await flushPromises()
    expect((wrapper.get('[data-test="edit-name-input"]').element as HTMLInputElement).value).toBe('慢请求期间的编辑')

    await wrapper.get('[data-test="exit-edit"]').trigger('click')
    await flushPromises()
    api.getDashboard.mockResolvedValueOnce(latest)
    api.getDashboardChartData.mockResolvedValueOnce(staleResult)
    await wrapper.get('[data-test="card-refresh-7"]').trigger('click')
    await flushPromises()
    expect(api.getDashboard).toHaveBeenCalledTimes(3)
    expect(wrapper.get('[data-test="title"]').text()).toBe('服务端标题')
  })

  it('discards a stale-filter response after a newer save has succeeded', async () => {
    await mountView(currentUsers.EDITOR, { mode: 'edit' })

    let finishReload!: (dashboard: Dashboard) => void
    const pendingReload = new Promise<Dashboard>((resolve) => { finishReload = resolve })
    api.getDashboard.mockReturnValueOnce(pendingReload)
    api.getDashboardChartData.mockResolvedValueOnce({ ...barRegionAmount, ignoredFilterIds: ['f_order_date'] })
    await wrapper.get('[data-test="card-refresh-7"]').trigger('click')
    await flushPromises()
    const signal = api.getDashboard.mock.calls[1][1] as AbortSignal

    await wrapper.get('[data-test="edit-name-input"]').setValue('已保存的新标题')
    await wrapper.get('[data-test="save-dashboard"]').trigger('click')
    await flushPromises()
    expect(signal.aborted).toBe(true)
    finishReload({ ...salesDashboard, name: '旧标题', version: 4 })
    await flushPromises()

    expect(wrapper.get('[data-test="title"]').text()).toBe('已保存的新标题')
  })

  it('allows another refresh to recover if the previous stale-filter reload failed', async () => {
    const staleResult = { ...barRegionAmount, ignoredFilterIds: ['f_order_date'] }
    const unavailable = new ApiError(503, { code: 'QUERY_BUSY', message: '服务暂不可用' })
    await mountView(currentUsers.VIEWER)
    api.getDashboard.mockRejectedValueOnce(unavailable)
    api.getDashboardChartData.mockResolvedValueOnce(staleResult)
    await wrapper.get('[data-test="card-refresh-7"]').trigger('click')
    await flushPromises()
    expect(ui.handleApiError).toHaveBeenCalledWith(unavailable)

    const latest = { ...salesDashboard, name: '重新加载后的标题', version: 5 }
    api.getDashboard.mockResolvedValueOnce(latest)
    api.getDashboardChartData.mockResolvedValueOnce(staleResult)
    await wrapper.get('[data-test="card-refresh-7"]').trigger('click')
    await flushPromises()
    expect(api.getDashboard).toHaveBeenCalledTimes(3)
    expect(wrapper.get('[data-test="title"]').text()).toBe('重新加载后的标题')
  })

  it('auto-reloads dashboard on ignoredFilterIds / stale 400 and stops looping if version stays unchanged', async () => {
    // First data fetch returns ignoredFilterIds on chart 7
    api.getDashboardChartData.mockImplementationOnce(() =>
      Promise.resolve({ ...barRegionAmount, ignoredFilterIds: ['f_order_date'] }),
    )
    // Server reload returns same version 4 (simulating persistent mismatch to verify loop guard)
    api.getDashboard
      .mockResolvedValueOnce(salesDashboard) // initial load (v4)
      .mockResolvedValueOnce(salesDashboard) // auto-reload #1 (still v4)

    await mountView(currentUsers.VIEWER)
    expect(api.getDashboard).toHaveBeenCalledTimes(2)
    expect(ui.info).toHaveBeenCalledWith('筛选配置已变化，正在刷新仪表盘')

    // Even if another chart returns stale 400 on the same version 4, loop guard prevents infinite reload!
    api.getDashboardChartData.mockRejectedValueOnce(
      new ApiError(400, {
        code: 'VALIDATION_FAILED',
        message: '参数错误',
        fieldErrors: [{ field: 'filterValues[0].filterId', code: 'NOT_FOUND', message: '不存在' }],
      }),
    )
    await wrapper.get('[data-test="card-refresh-7"]').trigger('click')
    await flushPromises()
    expect(api.getDashboard).toHaveBeenCalledTimes(2)
  })
})

describe('DashboardView: view SQL (#374, US-94, 架构 §3.4)', () => {
  const inDialog = (name: string) => document.body.querySelector<HTMLElement>(`[data-test="${name}"]`)
  /** Closing only hides the dialog (v-show on the overlay); its DOM stays. */
  const dialogOpen = () => {
    const overlay = inDialog('view-sql-dialog')?.closest<HTMLElement>('.el-overlay')
    return overlay != null && overlay.style.display !== 'none'
  }
  const viewSql = async (chartId: number) => {
    await wrapper.get(`[data-test="card-view-sql-${chartId}"]`).trigger('click')
    await flushPromises()
  }
  // Region applies to charts 7 and 8, order date to chart 7 only; both have a value.
  const dash: Dashboard = {
    ...salesDashboard,
    filters: [{ ...regionFilter, defaultValues: ['华东'] }, orderDateFilter],
  }
  const allValues = [
    { filterId: 'f_region', values: ['华东'] },
    { filterId: 'f_order_date', values: ['2026-01-01', '2026-12-31'] },
  ]

  it('has no button for VIEWER and one per card for ADMIN and any EDITOR', async () => {
    await mountView(currentUsers.VIEWER)
    expect(wrapper.findAll('[data-test^="card-view-sql-"]')).toHaveLength(0)
    wrapper.unmount()
    await mountView(currentUsers.ADMIN)
    expect(wrapper.findAll('[data-test^="card-view-sql-"]')).toHaveLength(3)
    wrapper.unmount()
    await mountView({ ...currentUsers.EDITOR, id: 99 })
    expect(wrapper.findAll('[data-test^="card-view-sql-"]')).toHaveLength(3)
  })

  it('sends all filters with a value, names the ignored ones and does not reload the dashboard', async () => {
    setupDefaultMocks(dash)
    api.getDashboardChartSql.mockResolvedValue(dashboardGeneratedSql)
    await mountView()
    // Data requests still carry applicable filters only.
    expect(api.getDashboardChartData).toHaveBeenCalledWith(
      10, 8, { filterValues: [allValues[0]] }, expect.any(AbortSignal),
    )
    const dataRequests = api.getDashboardChartData.mock.calls.length

    await viewSql(8)
    expect(api.getDashboardChartSql).toHaveBeenCalledTimes(1)
    expect(api.getDashboardChartSql).toHaveBeenCalledWith(
      10, 8, { filterValues: allValues }, expect.any(AbortSignal),
    )
    expect(inDialog('view-sql-ignored-filters')?.textContent?.trim()).toBe('这些筛选器不作用于本图表：下单日期')
    expect(api.getDashboard).toHaveBeenCalledTimes(1)
    expect(api.getDashboardChartData).toHaveBeenCalledTimes(dataRequests)
    expect(ui.info).not.toHaveBeenCalled()
  })

  it('shows a deleted filter 400 in the dialog only, without reloading the dashboard', async () => {
    api.getDashboardChartSql.mockRejectedValue(
      new ApiError(400, {
        code: 'VALIDATION_FAILED',
        message: '请求参数不合法',
        fieldErrors: [{ field: 'filterValues[0].filterId', code: 'NOT_FOUND', message: '筛选器不属于该仪表盘' }],
      }),
    )
    await mountView()
    await viewSql(7)
    expect(inDialog('view-sql-error')?.textContent).toContain('筛选器不属于该仪表盘')
    expect(api.getDashboard).toHaveBeenCalledTimes(1)
    expect(ui.info).not.toHaveBeenCalled()
    expect(ui.handleApiError).not.toHaveBeenCalled()
  })

  it('explains the 403 of a SQL dataset inside the dialog', async () => {
    api.getDashboardChartSql.mockRejectedValue(
      new ApiError(403, { code: 'FORBIDDEN', message: 'SQL 数据集的查询语句只有管理员能查看' }),
    )
    await mountView()
    await viewSql(7)
    expect(inDialog('view-sql-error')?.textContent).toContain('SQL 数据集的查询语句只有管理员能查看')
  })

  it('edit mode: unsaved cards use the chart endpoint, saved cards the saved filters', async () => {
    setupDefaultMocks(dash)
    await mountView(currentUsers.EDITOR, { mode: 'edit' })
    wrapper.getComponent(AddChartDialog).vm.$emit('add', { ...chartPage.items[0], id: 20, name: '新加的图表' })
    wrapper.getComponent(FilterConfigDialog).vm.$emit('save', [])
    await flushPromises()

    await viewSql(20)
    expect(api.getChartSql).toHaveBeenCalledWith(20, expect.any(AbortSignal))
    expect(api.getDashboardChartSql).not.toHaveBeenCalled()
    expect(inDialog('view-sql-ignored-filters')).toBeNull()

    await viewSql(7)
    expect(api.getChartSql).toHaveBeenCalledTimes(1)
    expect(api.getDashboardChartSql).toHaveBeenCalledWith(
      10, 7, { filterValues: allValues }, expect.any(AbortSignal),
    )
  })

  it('closes the dialog and requests the SQL again when reopened', async () => {
    await mountView()
    await viewSql(7)
    expect(dialogOpen()).toBe(true)

    inDialog('view-sql-close')?.click()
    await flushPromises()
    expect(dialogOpen()).toBe(false)

    await viewSql(7)
    expect(dialogOpen()).toBe(true)
    expect(api.getDashboardChartSql).toHaveBeenCalledTimes(2)
  })

  it('closes the dialog when switching to another dashboard', async () => {
    await mountView()
    await viewSql(7)
    expect(dialogOpen()).toBe(true)

    api.getDashboard.mockResolvedValue({ ...salesDashboard, id: 11, name: '另一个仪表盘' })
    await wrapper.setProps({ dashboardId: 11 })
    await flushPromises()
    // The dialog is rendered with the dashboard, so check after the new one has loaded.
    expect(wrapper.text()).toContain('另一个仪表盘')
    expect(dialogOpen()).toBe(false)
  })
})

describe('DashboardView: publishing filters and cross filters, no usage grant (US-95)', () => {
  const crossFilter = { fields: [{ fieldId: 101 }], excludedChartIds: [], stale: false }
  const find = (name: string) => wrapper.find(`[data-test="${name}"]`)
  const click = async (name: string) => {
    await find(name).trigger('click')
    await flushPromises()
  }
  const refusedItems = () => wrapper.findAll('[data-test="refused-item"]').map((n) => n.text())

  function refuseSave(...fieldErrors: FieldError[]): void {
    api.updateDashboard.mockRejectedValueOnce(
      new ApiError(400, { code: 'VALIDATION_FAILED', message: '请求参数不合法', requestId: 'req-refused', fieldErrors }),
    )
    ui.handleApiError.mockImplementationOnce(
      (e: ApiError, options?: { onFieldErrors?: (errors: Record<string, string>, e: ApiError) => void }) =>
        options?.onFieldErrors?.(fieldErrorMap(e.fieldErrors), e),
    )
  }
  const notGranted = (field: string, message = '没有授权'): FieldError => ({ field, code: 'NOT_GRANTED', message })

  const [first, ...others] = salesDashboard.layout
  it.each<[string, Partial<Dashboard>, boolean]>([
    ['with filters', {}, true],
    ['with a cross filter only', { filters: [], layout: [{ ...first, crossFilter }, ...others] }, true],
    ['with a stopped cross filter only', { filters: [], layout: [{ ...first, crossFilter: { ...crossFilter, stale: true } }, ...others] }, true],
    ['with neither', { filters: [] }, false],
  ])('says while editing a dashboard %s who will see what: %#', async (_name, overrides, shown) => {
    setupDefaultMocks({ ...salesDashboard, ...overrides })
    await mountView(currentUsers.EDITOR)
    expect(find('publish-notice').exists()).toBe(false)
    await click('enter-edit')
    expect(find('publish-notice').exists()).toBe(shown)
    if (!shown) return
    expect(find('publish-notice').text()).toBe(DASHBOARD_PUBLISH_NOTICE)
    expect(find('publish-notice').find('.el-alert__close-btn').exists()).toBe(false)
  })

  it('goes by the draft, not by what is saved', async () => {
    setupDefaultMocks({ ...salesDashboard, filters: [] })
    await mountView(currentUsers.EDITOR, { mode: 'edit' })
    await click('config-filters')
    wrapper.getComponent(FilterConfigDialog).vm.$emit('save', [regionFilter])
    await flushPromises()
    expect(find('publish-notice').exists()).toBe(true)
  })

  it('a refused save lists the filters and charts by position and name, and keeps the draft', async () => {
    await mountView(currentUsers.EDITOR, { mode: 'edit' })
    await find('edit-name-input').setValue('改过的名称')
    refuseSave(
      notGranted('filters[1].fieldId', '不能新增筛选器'),
      notGranted('layout[1].crossFilter.fields', '不能开启联动'),
      { field: 'name', code: 'SIZE', message: '名称过长' },
    )
    await click('save-dashboard')
    expect(refusedItems()).toEqual([
      '第 2 个筛选器「下单日期」：不能新增筛选器',
      '第 2 张图表「订单明细表」的联动：不能开启联动',
    ])
    expect(find('error-name').text()).toBe('名称过长')
    expect(find('dashboard-view').attributes('data-mode')).toBe('edit')
    expect((find('edit-name-input').element as HTMLInputElement).value).toBe('改过的名称')
    expect(ui.replace).not.toHaveBeenCalled()

    // Editing does not hide what is still to be fixed; the next save does.
    await find('edit-name-input').setValue('再改')
    expect(refusedItems()).toHaveLength(2)
    await click('save-dashboard')
    expect(find('dashboard-view').attributes('data-mode')).toBe('view')
    await click('enter-edit')
    expect(find('refused-items').exists()).toBe(false)
  })

  it('a later save that fails for another reason does not keep the old list', async () => {
    await mountView(currentUsers.EDITOR, { mode: 'edit' })
    refuseSave(notGranted('filters[0].fieldId'))
    await click('save-dashboard')
    expect(refusedItems()).toHaveLength(1)
    api.updateDashboard.mockRejectedValueOnce(new ApiError(500, { code: 'INTERNAL_ERROR', message: 'x' }))
    await click('save-dashboard')
    expect(find('dashboard-view').attributes('data-mode')).toBe('edit')
    expect(find('refused-items').exists()).toBe(false)
  })

  it('leaving the edit mode forgets the refused items', async () => {
    await mountView(currentUsers.EDITOR, { mode: 'edit' })
    refuseSave(notGranted('filters[0].excludedChartIds'))
    await click('save-dashboard')
    expect(refusedItems()).toHaveLength(1)
    await click('exit-edit')
    expect(find('refused-items').exists()).toBe(false)
    await click('enter-edit')
    expect(find('refused-items').exists()).toBe(false)
  })

  it('gives the cross filter dialog what is saved, whatever the draft says', async () => {
    setupDefaultMocks({ ...salesDashboard, layout: [{ ...first, crossFilter }, ...others] })
    await mountView(currentUsers.EDITOR, { mode: 'edit' })
    await click('card-cross-filter-7')
    const dialog = wrapper.getComponent(CrossFilterDialog)
    dialog.vm.$emit('update', null)
    await flushPromises()
    expect(dialog.props('crossFilter')).toBeNull()
    expect(dialog.props('savedCrossFilter')).toEqual(crossFilter)
  })

  it('a new chart refused on the way back from the editor stays in the draft, where a filter can exclude it', async () => {
    const added = { ...savedBarChart, id: 30, name: '新图表' }
    api.getChart.mockImplementation((id: number) => Promise.resolve(id === 30 ? added : savedBarChart))
    refuseSave(notGranted('filters[0].excludedChartIds', '请排除新加的图表'))
    await mountReturn()
    expect(refusedItems()).toEqual(['第 1 个筛选器「区域」：请排除新加的图表'])
    expect(wrapper.getComponent(DashboardGrid).props('modelValue').map((i) => i.chartId)).toEqual([7, 8, 9, 30])
    expect(wrapper.getComponent(FilterConfigDialog).props('charts')).toContainEqual(
      expect.objectContaining({ id: 30, name: '新图表', datasetId: 1 }),
    )
  })

  it('takes the new chart out again when it cannot be read, and gives both reasons', async () => {
    const gone = new ApiError(404, { code: 'NOT_FOUND', message: '图表不存在' })
    api.getChart.mockImplementation((id: number) => (id === 30 ? Promise.reject(gone) : Promise.resolve(savedBarChart)))
    refuseSave(notGranted('filters[0].excludedChartIds', '请排除新加的图表'), notGranted('layout[1].crossFilter.fields', '不能开启联动'))
    await mountReturn()
    expect(ui.handleApiError).toHaveBeenCalledWith(gone)
    expect(ui.showErrorToast).toHaveBeenCalledExactlyOnceWith({
      message: '新图表没有加到仪表盘。第 1 个筛选器「区域」：请排除新加的图表；第 2 张图表「订单明细表」的联动：不能开启联动',
      requestId: 'req-refused',
    })
    expect(find('refused-items').exists()).toBe(false)
    expect(wrapper.getComponent(DashboardGrid).props('modelValue')).toEqual(salesDashboard.layout)
  })
})
