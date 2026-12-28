// Chart list page (#148; US-51, US-70, US-72, AC-01):
// displays chart type and dataset name, supports search / sort / pagination, enforces role and
// owner entry visibility (VIEWER sees no create/edit/delete; non-owner EDITOR sees no edit/delete),
// and handles delete with 409 RESOURCE_IN_USE alert.
import { createPinia, setActivePinia } from 'pinia'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { flushPromises, mount, type VueWrapper } from '@vue/test-utils'
import { ElSelect, ElTable } from 'element-plus'
import { ApiError } from '../../../api/errors'
import type { CurrentUser } from '../../../api/types'
import VisibilityDialog from '../../../components/common/VisibilityDialog.vue'
import { SEARCH_DEBOUNCE_MS } from '../../../composables/useList'
import { useAuthStore } from '../../../stores/auth'
import { useUiStore } from '../../../stores/ui'
import { chartPage } from '../../../test/fixtures/charts'
import { currentUsers } from '../../../test/fixtures/users'
import ChartListView from '../ChartListView.vue'

const api = vi.hoisted(() => ({
  listCharts: vi.fn(),
  deleteChart: vi.fn(),
}))
vi.mock('../../../api/endpoints/charts', () => ({
  listCharts: api.listCharts,
  deleteChart: api.deleteChart,
}))

const ui = vi.hoisted(() => ({
  success: vi.fn(),
  confirm: vi.fn(),
  alert: vi.fn(),
  handleApiError: vi.fn(),
  push: vi.fn(),
}))
vi.mock('element-plus', async (importOriginal) => ({
  ...(await importOriginal<typeof import('element-plus')>()),
  ElMessage: { success: ui.success },
  ElMessageBox: { confirm: ui.confirm, alert: ui.alert },
}))
vi.mock('../../../utils/handleError', () => ({ handleApiError: ui.handleApiError }))
vi.mock('vue-router', async (importOriginal) => ({
  ...(await importOriginal<typeof import('vue-router')>()),
  useRouter: () => ({ push: ui.push }),
}))

let wrapper: VueWrapper

async function mountList(user: CurrentUser = currentUsers.EDITOR): Promise<VueWrapper> {
  const auth = useAuthStore()
  auth.user = user
  auth.loaded = true
  wrapper = mount(ChartListView, { global: { stubs: { VisibilityDialog: true } }, attachTo: document.body })
  await flushPromises()
  return wrapper
}

beforeEach(() => {
  setActivePinia(createPinia())
  vi.clearAllMocks()
  api.listCharts.mockResolvedValue(chartPage)
  api.deleteChart.mockResolvedValue(undefined)
  ui.confirm.mockResolvedValue('confirm')
  ui.alert.mockResolvedValue('confirm')
})

afterEach(() => {
  wrapper?.unmount()
  document.body.innerHTML = ''
  vi.useRealTimers()
})

describe('ChartListView (US-51, US-70, AC-01)', () => {
  it('lists charts with chart type label and dataset name, and opens view page on name click', async () => {
    await mountList(currentUsers.ADMIN)
    expect(api.listCharts).toHaveBeenCalledWith(
      { page: 1, size: 20 },
      expect.any(AbortSignal),
    )

    expect(wrapper.findAll('[data-test="name"]').map((n) => n.text())).toEqual(['订单明细表', '各区域销售额'])
    expect(wrapper.findAll('[data-test="chart-type"]').map((n) => n.text())).toEqual(['明细表', '柱状图'])
    expect(wrapper.findAll('[data-test="dataset-name"]').map((n) => n.text())).toEqual(['订单', '订单'])

    await wrapper.findAll('[data-test="open-view"]')[1].trigger('click')
    expect(ui.push).toHaveBeenCalledWith('/charts/7')
  })

  it('supports search (300 ms debounce) and sorting by name / chartType / updatedAt', async () => {
    vi.useFakeTimers()
    await mountList(currentUsers.ADMIN)
    api.listCharts.mockClear()

    await wrapper.get('[data-test="list-search"]').setValue('销售')
    await vi.advanceTimersByTimeAsync(SEARCH_DEBOUNCE_MS)
    await flushPromises()
    expect(api.listCharts).toHaveBeenLastCalledWith(
      { page: 1, size: 20, q: '销售' },
      expect.any(AbortSignal),
    )

    wrapper.getComponent(ElTable).vm.$emit('sort-change', { prop: 'chartType', order: 'ascending' })
    await flushPromises()
    expect(api.listCharts).toHaveBeenLastCalledWith(
      { page: 1, size: 20, sort: 'chartType,asc', q: '销售' },
      expect.any(AbortSignal),
    )
  })

  it('filters by chart type, the pivot table included (US-53), from page 1 and with the search kept', async () => {
    vi.useFakeTimers()
    await mountList(currentUsers.VIEWER)
    const select = wrapper.getComponent(ElSelect)
    expect(select.findAllComponents({ name: 'ElOption' }).map((o) => o.props('label'))).toEqual([
      '柱状图', '折线图', '明细表', '指标卡', '饼图', '透视表',
    ])
    await wrapper.get('[data-test="list-search"]').setValue('销售')
    await vi.advanceTimersByTimeAsync(SEARCH_DEBOUNCE_MS)
    await flushPromises()

    api.listCharts.mockResolvedValueOnce({ items: [], page: 1, size: 20, total: 0 })
    select.vm.$emit('update:modelValue', 'PIVOT')
    await flushPromises()
    expect(api.listCharts).toHaveBeenLastCalledWith(
      { page: 1, size: 20, q: '销售', chartType: 'PIVOT' },
      expect.any(AbortSignal),
    )

    select.vm.$emit('update:modelValue', undefined)
    await flushPromises()
    expect(api.listCharts).toHaveBeenLastCalledWith({ page: 1, size: 20, q: '销售' }, expect.any(AbortSignal))
  })

  it('an empty filtered list says so; a failed request puts the filter back', async () => {
    await mountList(currentUsers.EDITOR)
    const select = wrapper.getComponent(ElSelect)
    api.listCharts.mockRejectedValueOnce(new ApiError(500, { code: 'INTERNAL_ERROR', message: '出错了' }))
    select.vm.$emit('update:modelValue', 'PIVOT')
    await flushPromises()
    expect(select.props('modelValue')).toBeUndefined()
    expect(wrapper.findAll('[data-test="name"]')).toHaveLength(2)

    api.listCharts.mockResolvedValueOnce({ items: [], page: 1, size: 20, total: 0 })
    select.vm.$emit('update:modelValue', 'PIVOT')
    await flushPromises()
    expect(wrapper.get('[data-test="list-empty"]').text()).toContain('没有符合筛选条件的图表')
  })

  it('AC-01 VIEWER sees neither create nor edit/delete buttons, even on empty list', async () => {
    await mountList(currentUsers.VIEWER)
    expect(wrapper.find('[data-test="chart-create"]').exists()).toBe(false)
    expect(wrapper.find('[data-test="edit"]').exists()).toBe(false)
    expect(wrapper.find('[data-test="delete"]').exists()).toBe(false)
    expect(wrapper.findAll('[data-test="view"]')).toHaveLength(2)

    wrapper.unmount()
    api.listCharts.mockResolvedValueOnce({ items: [], page: 1, size: 20, total: 0 })
    await mountList(currentUsers.VIEWER)
    expect(wrapper.find('[data-test="list-empty-create"]').exists()).toBe(false)
  })

  it('AC-01 EDITOR sees create, and edit/delete only on own charts (not ADMIN’s chart)', async () => {
    await mountList(currentUsers.EDITOR) // user id 2: owns chart 7, does not own chart 8 (ownerId 1)
    expect(wrapper.find('[data-test="chart-create"]').exists()).toBe(true)

    const ownActions = wrapper.get('[data-test="actions-7"]')
    expect(ownActions.find('[data-test="edit"]').exists()).toBe(true)
    expect(ownActions.find('[data-test="delete"]').exists()).toBe(true)

    const otherActions = wrapper.get('[data-test="actions-8"]')
    expect(otherActions.find('[data-test="view"]').exists()).toBe(true)
    expect(otherActions.find('[data-test="edit"]').exists()).toBe(false)
    expect(otherActions.find('[data-test="delete"]').exists()).toBe(false)

    await ownActions.get('[data-test="edit"]').trigger('click')
    expect(ui.push).toHaveBeenCalledWith('/charts/7/edit')
  })

  it('AC-01 ADMIN sees edit and delete on every chart', async () => {
    await mountList(currentUsers.ADMIN)
    expect(wrapper.get('[data-test="actions-7"]').find('[data-test="edit"]').exists()).toBe(true)
    expect(wrapper.get('[data-test="actions-7"]').find('[data-test="delete"]').exists()).toBe(true)
    expect(wrapper.get('[data-test="actions-8"]').find('[data-test="edit"]').exists()).toBe(true)
    expect(wrapper.get('[data-test="actions-8"]').find('[data-test="delete"]').exists()).toBe(true)
  })

  it('deletes a chart after confirmation and reloads the list', async () => {
    await mountList(currentUsers.EDITOR)
    await wrapper.get('[data-test="actions-7"] [data-test="delete"]').trigger('click')
    await flushPromises()

    expect(ui.confirm).toHaveBeenCalledTimes(1)
    expect(api.deleteChart).toHaveBeenCalledWith(7)
    expect(ui.success).toHaveBeenCalledWith('已删除「各区域销售额」')
    expect(api.listCharts).toHaveBeenCalledTimes(2)
  })

  it('opens references dialog with referencing dashboards on 409 RESOURCE_IN_USE (US-72)', async () => {
    api.deleteChart.mockRejectedValueOnce(
      new ApiError(409, {
        code: 'RESOURCE_IN_USE',
        message: '资源正在使用中',
        details: {
          total: 1,
          references: [{ type: 'DASHBOARD', id: 3, name: '销售总览', ownerId: 1, ownerName: '管理员', accessible: true }],
        },
      }),
    )
    await mountList(currentUsers.EDITOR)
    await wrapper.get('[data-test="actions-7"] [data-test="delete"]').trigger('click')
    await flushPromises()

    expect(useUiStore().references).toMatchObject({
      title: '无法删除',
      total: 1,
      references: [{ type: 'DASHBOARD', id: 3, name: '销售总览', ownerId: 1, ownerName: '管理员' }],
    })
    expect(useUiStore().references?.summary).toContain('被 1 个仪表盘引用')
    expect(ui.handleApiError).not.toHaveBeenCalled()
  })

  it('opens references dialog with fallback on 409 RESOURCE_IN_USE without a reference list (FK fallback)', async () => {
    api.deleteChart.mockRejectedValueOnce(
      new ApiError(409, { code: 'RESOURCE_IN_USE', message: '资源正在使用中' }),
    )
    await mountList(currentUsers.ADMIN)
    await wrapper.get('[data-test="actions-8"] [data-test="delete"]').trigger('click')
    await flushPromises()

    expect(useUiStore().references).toMatchObject({
      title: '无法删除',
      total: 0,
      references: [],
    })
    expect(useUiStore().references?.summary).toContain('仍被仪表盘引用')
  })
})

describe('ChartListView: visibility (#643, US-98)', () => {
  const labels = () => wrapper.findAll('[data-test="visibility"]').map((n) => n.text())
  const has = (id: number) => wrapper.find(`[data-test="actions-${id}"] [data-test="set-visibility"]`).exists()
  const dialog = () => wrapper.findComponent(VisibilityDialog)

  it('ADMIN can set it on all, EDITOR on own, VIEWER on none', async () => {
    await mountList(currentUsers.ADMIN)
    expect([has(7), has(8)]).toEqual([true, true])
    wrapper.unmount()
    await mountList(currentUsers.EDITOR)
    expect([has(7), has(8)]).toEqual([true, false])
    wrapper.unmount()
    await mountList(currentUsers.VIEWER)
    expect([has(7), has(8)]).toEqual([false, false])
  })

  it('shows a number of people only when the backend sent one', async () => {
    api.listCharts.mockResolvedValue({ ...chartPage, total: 4, items: [
      chartPage.items[0],
      { ...chartPage.items[1], id: 9, visibility: 'SPECIFIC_USERS', visibleUserCount: 2 },
      { ...chartPage.items[1], id: 10, visibility: 'SPECIFIC_USERS', visibleUserCount: 0 },
      { ...chartPage.items[1], id: 11, visibility: 'SPECIFIC_USERS' },
    ] })
    await mountList()
    expect(labels()).toEqual(['所有人', '指定 2 人', '仅自己', '指定可见'])
  })

  it('a saved change is in the row before the list answers', async () => {
    await mountList()
    await wrapper.get('[data-test="actions-7"] [data-test="set-visibility"]').trigger('click')
    expect(dialog().props()).toMatchObject({ kind: 'CHART', resource: { id: 7, ownerId: 2 } })
    api.listCharts.mockReturnValue(new Promise(() => {}))
    dialog().vm.$emit('saved', { settings: { visibility: 'SPECIFIC_USERS', users: [{}], version: 4 }, previousVersion: 3 })
    await flushPromises()
    expect(dialog().exists()).toBe(false)
    expect(labels()).toEqual(['所有人', '指定 1 人'])
    expect(api.listCharts).toHaveBeenCalledTimes(2)
  })

  it('refused, or a delete refused as not visible: says so and reads the list again', async () => {
    const refused = new ApiError(403, { code: 'RESOURCE_NOT_VISIBLE', message: 'x' })
    await mountList()
    await wrapper.get('[data-test="actions-7"] [data-test="set-visibility"]').trigger('click')
    dialog().vm.$emit('refused', refused)
    await flushPromises()
    expect(dialog().exists()).toBe(false)
    expect(ui.handleApiError).toHaveBeenLastCalledWith(refused)
    expect(api.listCharts).toHaveBeenCalledTimes(2)

    api.deleteChart.mockRejectedValueOnce(refused)
    await wrapper.get('[data-test="actions-7"] [data-test="delete"]').trigger('click')
    await flushPromises()
    expect(ui.handleApiError).toHaveBeenCalledTimes(2)
    expect(api.listCharts).toHaveBeenCalledTimes(3)
  })
})
