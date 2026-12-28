// Chart view page (#148; US-51, US-42 client table sort, US-47, US-72, AC-01):
// accessible to all roles, renders the chart only (no editor) using GET /api/charts/{id}/data,
// keeps client-side sorting on table charts, enforces edit/delete permissions, and handles errors.
import { createPinia, setActivePinia } from 'pinia'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { flushPromises, mount, type VueWrapper } from '@vue/test-utils'
import { ApiError } from '../../../api/errors'
import type { CurrentUser } from '../../../api/types'
import VisibilityDialog from '../../../components/common/VisibilityDialog.vue'
import { useAuthStore } from '../../../stores/auth'
import { useUiStore } from '../../../stores/ui'
import { savedBarChart, savedTableChart } from '../../../test/fixtures/charts'
import { generatedSql } from '../../../test/fixtures/generatedSql'
import { barRegionAmount, tableDetailTruncated } from '../../../test/fixtures/queryResults'
import { currentUsers } from '../../../test/fixtures/users'
import ChartView from '../ChartView.vue'

interface FakeChart {
  setOption: ReturnType<typeof vi.fn>
  resize: ReturnType<typeof vi.fn>
  dispose: ReturnType<typeof vi.fn>
  finish(): void
}
const fakeCharts: FakeChart[] = []
vi.mock('../../../components/chart/echarts', () => ({
  init: () => {
    const handlers: Record<string, (() => void)[]> = {}
    const chart: FakeChart & { on(event: string, fn: () => void): void } = {
      setOption: vi.fn(),
      resize: vi.fn(),
      dispose: vi.fn(),
      on: (event, fn) => {
        ;(handlers[event] ??= []).push(fn)
      },
      finish: () => handlers.finished?.forEach((fn) => fn()),
    }
    fakeCharts.push(chart)
    return chart
  },
}))

const api = vi.hoisted(() => ({
  exportChart: vi.fn(),
  saveBlob: vi.fn(),
  getChart: vi.fn(),
  getChartData: vi.fn(),
  deleteChart: vi.fn(),
  previewChart: vi.fn(),
  getChartSql: vi.fn(),
}))
vi.mock('../../../api/endpoints/charts', () => ({
  exportChart: api.exportChart,
  getChart: api.getChart,
  getChartData: api.getChartData,
  deleteChart: api.deleteChart,
  previewChart: api.previewChart,
  getChartSql: api.getChartSql,
}))

vi.mock('../../../utils/download', async (original) => ({
  ...(await original<typeof import('../../../utils/download')>()),
  saveBlob: api.saveBlob,
}))

const ui = vi.hoisted(() => ({
  success: vi.fn(),
  confirm: vi.fn(),
  alert: vi.fn(),
  handleApiError: vi.fn(),
  push: vi.fn(),
  replace: vi.fn(),
}))
vi.mock('element-plus', async (importOriginal) => ({
  ...(await importOriginal<typeof import('element-plus')>()),
  ElMessage: { success: ui.success },
  ElMessageBox: { confirm: ui.confirm, alert: ui.alert },
}))
vi.mock('../../../utils/handleError', () => ({ handleApiError: ui.handleApiError }))
vi.mock('vue-router', async (importOriginal) => ({
  ...(await importOriginal<typeof import('vue-router')>()),
  useRouter: () => ({ push: ui.push, replace: ui.replace }),
}))

let wrapper: VueWrapper

async function mountView(chartId = 7, user: CurrentUser = currentUsers.VIEWER): Promise<VueWrapper> {
  const auth = useAuthStore()
  auth.user = user
  auth.loaded = true
  wrapper = mount(ChartView, {
    props: { chartId },
    global: { stubs: { VisibilityDialog: true } },
    attachTo: document.body,
  })
  await flushPromises()
  return wrapper
}

beforeEach(() => {
  setActivePinia(createPinia())
  vi.clearAllMocks()
  fakeCharts.length = 0
  api.getChart.mockResolvedValue(savedBarChart)
  api.getChartData.mockResolvedValue(barRegionAmount)
  api.deleteChart.mockResolvedValue(undefined)
  api.getChartSql.mockResolvedValue(generatedSql)
  ui.confirm.mockResolvedValue('confirm')
  ui.alert.mockResolvedValue('confirm')
})

afterEach(() => {
  wrapper?.unmount()
  document.body.innerHTML = ''
})

describe('ChartView (US-51, US-42, US-47, AC-01)', () => {
  it('exports once as VIEWER, keeps the result on timeout and retries with the server filename', async () => {
    await mountView()
    const button = wrapper.get('[data-test="export"]')
    let fail!: (e: Error) => void
    api.exportChart.mockReturnValueOnce(new Promise((_, reject) => { fail = reject }))
    await button.trigger('click')
    expect(button.attributes('disabled')).toBeDefined()
    await button.trigger('click')
    expect(api.exportChart).toHaveBeenCalledTimes(1)
    expect(api.exportChart).toHaveBeenCalledWith(7, expect.any(AbortSignal))
    fail(new ApiError(504, { code: 'QUERY_TIMEOUT', message: '查询超时', requestId: 'r617' }))
    await flushPromises()
    expect(wrapper.get('[data-test="export-error"]').text()).toContain('查询超时')
    expect(wrapper.text()).toContain('r617')
    expect(api.saveBlob).not.toHaveBeenCalled()
    expect(ui.replace).not.toHaveBeenCalled()
    const blob = new Blob(['data'])
    api.exportChart.mockResolvedValueOnce({ blob, filename: '下载文件.xlsx' })
    await button.trigger('click')
    await flushPromises()
    expect(api.saveBlob).toHaveBeenCalledWith(blob, '下载文件.xlsx')
    expect(wrapper.find('[data-test="export-error"]').exists()).toBe(false)
    expect(api.getChartData).toHaveBeenCalledTimes(1)
  })

  it('aborts the previous chart export and ignores a late download after navigation', async () => {
    await mountView()
    let finish!: () => void
    api.exportChart.mockReturnValueOnce(new Promise((resolve) => {
      finish = () => resolve({ blob: new Blob(), filename: 'old.xlsx' })
    }))
    await wrapper.get('[data-test="export"]').trigger('click')
    await wrapper.setProps({ chartId: 8 })
    expect(api.exportChart.mock.lastCall![1].aborted).toBe(true)
    finish()
    await flushPromises()
    expect(api.saveBlob).not.toHaveBeenCalled()
  })

  it('VIEWER views a saved chart via GET /api/charts/{id}/data only, with no editor and no edit/delete buttons', async () => {
    await mountView(7, currentUsers.VIEWER)

    expect(api.getChart).toHaveBeenCalledWith(7, expect.any(AbortSignal))
    expect(api.getChartData).toHaveBeenCalledWith(7, expect.any(AbortSignal))
    expect(api.previewChart).not.toHaveBeenCalled()

    expect(wrapper.get('[data-test="title"]').text()).toBe('各区域销售额')
    expect(wrapper.get('[data-test="chart-type"]').text()).toBe('柱状图')
    expect(wrapper.get('[data-test="meta-dataset"]').text()).toBe('订单')
    expect(wrapper.find('[data-test="field-zone"]').exists()).toBe(false)
    expect(wrapper.find('[data-test="config-panel"]').exists()).toBe(false)
    expect(wrapper.find('[data-test="edit"]').exists()).toBe(false)
    expect(wrapper.find('[data-test="delete"]').exists()).toBe(false)

    expect(fakeCharts).toHaveLength(1)
    fakeCharts[0].finish()
    await flushPromises()
    expect(wrapper.get('[data-testid="chart-container"]').attributes('data-render-state')).toBe('ready')
  })

  it('keeps client-side header sorting on table charts without re-fetching data (US-42)', async () => {
    api.getChart.mockResolvedValue(savedTableChart)
    api.getChartData.mockResolvedValue(tableDetailTruncated)
    await mountView(8, currentUsers.VIEWER)

    expect(api.getChartData).toHaveBeenCalledTimes(1)
    expect(wrapper.get('[data-testid="chart-container"]').attributes('data-render-state')).toBe('ready')

    // Clicking a sortable column sorts the fetched rows client-side and shows the fetched-rows hint.
    await wrapper.findAll('.el-table__header th')[1].trigger('click')
    await flushPromises()
    expect(api.getChartData).toHaveBeenCalledTimes(1)
    expect(wrapper.get('[data-testid="sort-hint"]').text()).toBe('排序只针对已取回的 3 行')
    const dates = wrapper.findAll('.el-table__body tbody tr').map((tr) => tr.findAll('td')[1].text())
    expect(dates).toEqual(['2026-01-01', '2026-01-02', '2026-01-03'])
  })

  it('renders US-47 error state with requestId when data fails, and refreshes on click', async () => {
    api.getChartData
      .mockRejectedValueOnce(
        new ApiError(502, {
          code: 'QUERY_FAILED',
          message: '图表取数失败，请联系图表所有者',
          requestId: 'req-view-502',
        }),
      )
      .mockResolvedValueOnce(barRegionAmount)

    await mountView(7, currentUsers.VIEWER)
    expect(wrapper.get('[data-testid="chart-container"]').attributes('data-render-state')).toBe('error')
    expect(wrapper.get('[data-testid="chart-error"]').text()).toContain('图表取数失败，请联系图表所有者')
    expect(wrapper.get('[data-testid="request-id"]').text()).toBe('req-view-502')
    expect(ui.replace).not.toHaveBeenCalled()

    await wrapper.get('[data-test="refresh"]').trigger('click')
    await flushPromises()
    fakeCharts[fakeCharts.length - 1].finish()
    await flushPromises()
    expect(wrapper.get('[data-testid="chart-container"]').attributes('data-render-state')).toBe('ready')
  })

  it('redirects back to /charts when the chart metadata returns 404', async () => {
    const err = new ApiError(404, { code: 'NOT_FOUND', message: '图表不存在' })
    api.getChart.mockRejectedValueOnce(err)
    await mountView(999, currentUsers.VIEWER)
    expect(ui.handleApiError).toHaveBeenCalledWith(err)
    expect(ui.replace).toHaveBeenCalledWith('/charts')
  })

  it('AC-01 shows edit and delete for owner EDITOR and ADMIN, hides them for non-owner EDITOR', async () => {
    // Non-owner EDITOR (id 2) viewing ADMIN's chart (id 8, ownerId 1)
    api.getChart.mockResolvedValue(savedTableChart)
    api.getChartData.mockResolvedValue(tableDetailTruncated)
    await mountView(8, currentUsers.EDITOR)
    expect(wrapper.find('[data-test="edit"]').exists()).toBe(false)
    expect(wrapper.find('[data-test="delete"]').exists()).toBe(false)
    wrapper.unmount()

    // Owner EDITOR (id 2) viewing own chart (id 7, ownerId 2)
    api.getChart.mockResolvedValue(savedBarChart)
    api.getChartData.mockResolvedValue(barRegionAmount)
    await mountView(7, currentUsers.EDITOR)
    expect(wrapper.find('[data-test="edit"]').exists()).toBe(true)
    expect(wrapper.find('[data-test="delete"]').exists()).toBe(true)
    await wrapper.get('[data-test="edit"]').trigger('click')
    expect(ui.push).toHaveBeenCalledWith('/charts/7/edit')

    // Delete succeeds and returns to /charts.
    await wrapper.get('[data-test="delete"]').trigger('click')
    await flushPromises()
    expect(api.deleteChart).toHaveBeenCalledWith(7)
    expect(ui.push).toHaveBeenCalledWith('/charts')
  })

  it('opens references dialog on 409 RESOURCE_IN_USE when deleting from chart view (US-72)', async () => {
    api.deleteChart.mockRejectedValueOnce(
      new ApiError(409, {
        code: 'RESOURCE_IN_USE',
        message: '资源正在使用中',
        details: {
          total: 2,
          references: [{ type: 'DASHBOARD', id: 3, name: '销售总览', ownerId: 1, ownerName: '管理员', accessible: true }],
        },
      }),
    )
    await mountView(7, currentUsers.EDITOR)
    await wrapper.get('[data-test="delete"]').trigger('click')
    await flushPromises()

    expect(useUiStore().references).toMatchObject({
      title: '无法删除',
      total: 2,
      references: [{ type: 'DASHBOARD', id: 3, name: '销售总览', ownerId: 1, ownerName: '管理员' }],
    })
    expect(ui.push).not.toHaveBeenCalled()
  })

  it('aborts in-flight requests on unmount', async () => {
    const signals: AbortSignal[] = []
    api.getChart.mockImplementation((_id: number, signal?: AbortSignal) => {
      if (signal) signals.push(signal)
      return new Promise(() => undefined)
    })
    api.getChartData.mockImplementation((_id: number, signal?: AbortSignal) => {
      if (signal) signals.push(signal)
      return new Promise(() => undefined)
    })
    await mountView(7, currentUsers.VIEWER)
    expect(signals).toHaveLength(2)
    wrapper.unmount()
    expect(signals.every((s) => s.aborted)).toBe(true)
  })
})

describe('ChartView: view SQL (#374, US-94)', () => {
  const inDialog = (name: string) => document.body.querySelector<HTMLElement>(`[data-test="${name}"]`)
  /** Closing only hides the dialog (v-show on the overlay); its DOM stays. */
  const dialogOpen = () => {
    const overlay = inDialog('view-sql-dialog')?.closest<HTMLElement>('.el-overlay')
    return overlay != null && overlay.style.display !== 'none'
  }

  it('is hidden from VIEWER', async () => {
    await mountView(7, currentUsers.VIEWER)
    expect(wrapper.find('[data-test="view-sql"]').exists()).toBe(false)
  })

  it.each([
    ['ADMIN', currentUsers.ADMIN],
    ['EDITOR who does not own the chart', { ...currentUsers.EDITOR, id: 99 }],
  ])('shows the saved chart SQL to %s without fetching the data again', async (_who, user) => {
    await mountView(7, user)
    expect(api.getChartSql).not.toHaveBeenCalled()

    await wrapper.get('[data-test="view-sql"]').trigger('click')
    await flushPromises()
    expect(api.getChartSql).toHaveBeenCalledWith(7, expect.any(AbortSignal))
    expect(inDialog('view-sql-text')?.textContent).toBe(generatedSql.sql)
    expect(api.getChartData).toHaveBeenCalledTimes(1)
  })

  it('explains the 403 of a SQL dataset inside the dialog, not as a toast', async () => {
    api.getChartSql.mockRejectedValue(
      new ApiError(403, { code: 'FORBIDDEN', message: 'SQL 数据集的查询语句只有管理员能查看' }),
    )
    await mountView(7, currentUsers.EDITOR)
    await wrapper.get('[data-test="view-sql"]').trigger('click')
    await flushPromises()
    expect(inDialog('view-sql-error')?.textContent).toContain('SQL 数据集的查询语句只有管理员能查看')
    expect(ui.handleApiError).not.toHaveBeenCalled()
  })

  it('closes the dialog and requests the SQL again when reopened', async () => {
    await mountView(7, currentUsers.EDITOR)
    await wrapper.get('[data-test="view-sql"]').trigger('click')
    await flushPromises()
    expect(dialogOpen()).toBe(true)

    inDialog('view-sql-close')?.click()
    await flushPromises()
    expect(dialogOpen()).toBe(false)

    await wrapper.get('[data-test="view-sql"]').trigger('click')
    await flushPromises()
    expect(dialogOpen()).toBe(true)
    expect(api.getChartSql).toHaveBeenCalledTimes(2)
  })

  it('closes the dialog when switching to another chart', async () => {
    await mountView(7, currentUsers.EDITOR)
    await wrapper.get('[data-test="view-sql"]').trigger('click')
    await flushPromises()
    expect(dialogOpen()).toBe(true)

    api.getChart.mockResolvedValue(savedTableChart)
    await wrapper.setProps({ chartId: savedTableChart.id })
    await flushPromises()
    expect(wrapper.text()).toContain(savedTableChart.name)
    expect(dialogOpen()).toBe(false)
  })
})

describe('ChartView: visibility (#643, US-98)', () => {
  const refused = new ApiError(403, { code: 'RESOURCE_NOT_VISIBLE', message: '你没有权限查看这张图表', requestId: 'r-643' })
  const dialog = () => wrapper.findComponent(VisibilityDialog)
  const button = () => wrapper.find('[data-test="set-visibility"]')
  async function click(test: string): Promise<void> {
    await wrapper.get(`[data-test="${test}"]`).trigger('click')
    await flushPromises()
  }
  function expectOnlyRefusal(): void {
    const text = wrapper.get('[data-test="not-visible"]').text()
    expect(text).toContain('无权查看此图表')
    expect(text).toContain('你没有权限查看这张图表')
    expect(text).toContain('r-643')
    for (const gone of ['title', 'visibility', 'export', 'view-sql', 'meta']) {
      expect(wrapper.find(`[data-test="${gone}"]`).exists(), gone).toBe(false)
    }
    expect(wrapper.find('[data-testid="chart-container"]').exists()).toBe(false)
    expect(wrapper.text()).not.toContain(savedBarChart.name)
    expect(ui.handleApiError).not.toHaveBeenCalled()
    expect(ui.replace).not.toHaveBeenCalled()
  }

  it('a direct link to a chart that is not visible says so in place, with a way back to the list', async () => {
    api.getChart.mockRejectedValue(refused)
    api.getChartData.mockRejectedValue(refused)
    await mountView()
    expectOnlyRefusal()
    await click('not-visible-back')
    expect(ui.push).toHaveBeenCalledWith('/charts')
  })

  it.each([
    ['data', () => api.getChartData.mockRejectedValue(refused), 'refresh'],
    ['export', () => api.exportChart.mockRejectedValue(refused), 'export'],
    ['SQL', () => api.getChartSql.mockRejectedValue(refused), 'view-sql'],
    ['delete', () => api.deleteChart.mockRejectedValue(refused), 'delete'],
  ] as const)('withdrawn while the page is open, found out by %s: the whole page changes', async (_, refuse, test) => {
    await mountView(7, currentUsers.EDITOR)
    expect(wrapper.find('[data-test="title"]').exists()).toBe(true)
    refuse()
    await click(test)
    expectOnlyRefusal()
  })

  it.each([[403, 'RESOURCE_NOT_VISIBLE'], [404, 'NOT_FOUND']] as const)(
    'a late %i %s to a delete leaves the chart opened meanwhile alone',
    async (status, code) => {
      let fail!: (e: Error) => void
      api.deleteChart.mockReturnValueOnce(new Promise((_, reject) => { fail = reject }))
      await mountView(7, currentUsers.EDITOR)
      await click('delete')
      expect(api.deleteChart).toHaveBeenCalledWith(7)
      api.getChart.mockResolvedValue({ ...savedTableChart, id: 8 })
      api.getChartData.mockResolvedValue(tableDetailTruncated)
      await wrapper.setProps({ chartId: 8 })
      await flushPromises()
      fail(new ApiError(status, { code, message: 'x' }))
      await flushPromises()
      expect(ui.handleApiError).toHaveBeenCalledOnce()
      expect(wrapper.find('[data-test="not-visible"]').exists()).toBe(false)
      expect(wrapper.get('[data-test="title"]').text()).toBe(savedTableChart.name)
      expect(wrapper.find('[data-testid="chart-container"]').exists()).toBe(true)
      expect(ui.push).not.toHaveBeenCalled()
    },
  )

  it('the next chart starts afresh', async () => {
    api.getChartData.mockRejectedValueOnce(refused)
    await mountView()
    expect(wrapper.find('[data-test="not-visible"]').exists()).toBe(true)
    api.getChart.mockResolvedValue(savedTableChart)
    api.getChartData.mockResolvedValue(tableDetailTruncated)
    await wrapper.setProps({ chartId: 8 })
    await flushPromises()
    expect(wrapper.find('[data-test="not-visible"]').exists()).toBe(false)
    expect(wrapper.get('[data-test="title"]').text()).toBe(savedTableChart.name)
  })

  it('only ADMIN and the EDITOR who owns the chart can set it; others see no number', async () => {
    api.getChart.mockResolvedValue({ ...savedBarChart, visibility: 'SPECIFIC_USERS' })
    await mountView(7, currentUsers.VIEWER)
    expect(button().exists()).toBe(false)
    expect(wrapper.get('[data-test="visibility"]').text()).toBe('指定可见')
    wrapper.unmount()
    await mountView(7, { ...currentUsers.EDITOR, id: 99 })
    expect(button().exists()).toBe(false)
    wrapper.unmount()
    await mountView(7, { ...currentUsers.VIEWER, id: 2 })
    expect(button().exists()).toBe(false)
    wrapper.unmount()
    await mountView(7, currentUsers.ADMIN)
    expect(button().exists()).toBe(true)
  })

  it('a saved change shows at once, without fetching the data again', async () => {
    await mountView(7, currentUsers.EDITOR)
    await click('set-visibility')
    expect(dialog().props()).toMatchObject({ kind: 'CHART', resource: { id: 7, name: savedBarChart.name, ownerId: 2 } })
    dialog().vm.$emit('saved', { settings: { visibility: 'SPECIFIC_USERS', users: [], version: 4 }, previousVersion: 3 })
    await flushPromises()
    expect(dialog().exists()).toBe(false)
    expect(wrapper.get('[data-test="visibility"]').text()).toBe('仅自己')
    expect(api.getChartData).toHaveBeenCalledTimes(1)
  })

  it('refused: not visible changes the page, a deleted chart goes back to the list', async () => {
    await mountView(7, currentUsers.EDITOR)
    await click('set-visibility')
    dialog().vm.$emit('refused', refused)
    await flushPromises()
    expect(dialog().exists()).toBe(false)
    expectOnlyRefusal()
    wrapper.unmount()

    await mountView(7, currentUsers.EDITOR)
    await click('set-visibility')
    const gone = new ApiError(404, { code: 'NOT_FOUND', message: 'x' })
    dialog().vm.$emit('refused', gone)
    await flushPromises()
    expect(ui.handleApiError).toHaveBeenCalledWith(gone)
    expect(ui.push).toHaveBeenCalledWith('/charts')
  })
})
