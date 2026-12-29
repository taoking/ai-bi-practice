// Unit tests for DashboardListView.vue (PRD US-60, US-70, AC-01):
// search / sort / pagination, role & ownership button visibility, create dialog → edit mode, delete flow.
import { createPinia, setActivePinia } from 'pinia'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { flushPromises, mount, type VueWrapper } from '@vue/test-utils'
import { ApiError } from '../../../api/errors'
import type { CurrentUser } from '../../../api/types'
import { DashboardVisibilityNotice } from '../../../components/dashboard'
import { useAuthStore } from '../../../stores/auth'
import { dashboardPage, salesDashboard } from '../../../test/fixtures/dashboards'
import { currentUsers } from '../../../test/fixtures/users'
import DashboardListView from '../DashboardListView.vue'

const api = vi.hoisted(() => ({
  listDashboards: vi.fn(),
  createDashboard: vi.fn(),
  deleteDashboard: vi.fn(),
  getDashboard: vi.fn(),
}))
vi.mock('../../../api/endpoints/dashboards', () => ({
  listDashboards: api.listDashboards,
  createDashboard: api.createDashboard,
  deleteDashboard: api.deleteDashboard,
  getDashboard: api.getDashboard,
}))

const ui = vi.hoisted(() => ({
  success: vi.fn(),
  confirm: vi.fn(),
  handleApiError: vi.fn(),
  push: vi.fn(),
}))
vi.mock('element-plus', async (importOriginal) => ({
  ...(await importOriginal<typeof import('element-plus')>()),
  ElMessage: { success: ui.success },
  ElMessageBox: { confirm: ui.confirm },
}))
vi.mock('../../../utils/handleError', () => ({ handleApiError: ui.handleApiError }))
vi.mock('vue-router', async (importOriginal) => ({
  ...(await importOriginal<typeof import('vue-router')>()),
  useRouter: () => ({ push: ui.push }),
}))

let wrapper: VueWrapper

function setUser(user: CurrentUser): void {
  const auth = useAuthStore()
  auth.user = user
  auth.loaded = true
}

async function mountList(user: CurrentUser): Promise<VueWrapper> {
  setUser(user)
  wrapper = mount(DashboardListView, {
    global: { stubs: { VisibilityDialog: {
      name: 'VisibilityDialog', props: ['kind', 'resource'], data: () => ({ hint: null }),
      template: '<div><slot name="notice" :set-refusal-hint="(t) => (hint = t)" /><p data-test="refusal-hint">{{ hint }}</p></div>',
    } } },
    attachTo: document.body,
  })
  await flushPromises()
  return wrapper
}

beforeEach(() => {
  setActivePinia(createPinia())
  vi.clearAllMocks()
  api.listDashboards.mockResolvedValue(dashboardPage)
  api.createDashboard.mockResolvedValue(salesDashboard)
  api.deleteDashboard.mockResolvedValue(undefined)
  ui.confirm.mockResolvedValue('confirm')
})

afterEach(() => {
  wrapper?.unmount()
  document.body.innerHTML = ''
  vi.useRealTimers()
})

describe('DashboardListView', () => {
  it('enforces role & owner permissions on create / edit / delete buttons (AC-01)', async () => {
    // VIEWER: cannot create, edit, or delete
    await mountList(currentUsers.VIEWER)
    expect(wrapper.find('[data-test="dashboard-create"]').exists()).toBe(false)
    expect(wrapper.find('[data-test="actions-10"] [data-test="view"]').exists()).toBe(true)
    expect(wrapper.find('[data-test="actions-10"] [data-test="edit"]').exists()).toBe(false)
    expect(wrapper.find('[data-test="actions-10"] [data-test="delete"]').exists()).toBe(false)
    wrapper.unmount()

    // EDITOR (id 2): can create; can edit/delete own dashboard (10), NOT admin's dashboard (11)
    await mountList(currentUsers.EDITOR)
    expect(wrapper.find('[data-test="dashboard-create"]').exists()).toBe(true)
    expect(wrapper.find('[data-test="actions-10"] [data-test="edit"]').exists()).toBe(true)
    expect(wrapper.find('[data-test="actions-10"] [data-test="delete"]').exists()).toBe(true)
    expect(wrapper.find('[data-test="actions-11"] [data-test="edit"]').exists()).toBe(false)
    expect(wrapper.find('[data-test="actions-11"] [data-test="delete"]').exists()).toBe(false)
    wrapper.unmount()

    // ADMIN: can create and edit/delete all dashboards
    await mountList(currentUsers.ADMIN)
    expect(wrapper.find('[data-test="dashboard-create"]').exists()).toBe(true)
    expect(wrapper.find('[data-test="actions-10"] [data-test="edit"]').exists()).toBe(true)
    expect(wrapper.find('[data-test="actions-10"] [data-test="delete"]').exists()).toBe(true)
    expect(wrapper.find('[data-test="actions-11"] [data-test="edit"]').exists()).toBe(true)
    expect(wrapper.find('[data-test="actions-11"] [data-test="delete"]').exists()).toBe(true)
  })

  it('creates a dashboard via dialog and navigates to /dashboards/:id?mode=edit (US-60)', async () => {
    await mountList(currentUsers.EDITOR)
    await wrapper.get('[data-test="dashboard-create"]').trigger('click')
    await flushPromises()

    await wrapper.get('[data-test="dashboard-name-input"]').setValue('销售总览')
    await wrapper.get('[data-test="dashboard-description-input"]').setValue('各区域指标')
    await wrapper.get('[data-test="dashboard-create-submit"]').trigger('click')
    await flushPromises()

    expect(api.createDashboard).toHaveBeenCalledWith({
      name: '销售总览',
      description: '各区域指标',
      layout: [],
      filters: [],
    })
    expect(ui.push).toHaveBeenCalledWith({ path: '/dashboards/10', query: { mode: 'edit' } })
  })

  it('confirms and deletes a dashboard then reloads the list', async () => {
    await mountList(currentUsers.EDITOR)
    await wrapper.get('[data-test="actions-10"] [data-test="delete"]').trigger('click')
    await flushPromises()

    expect(ui.confirm).toHaveBeenCalledTimes(1)
    expect(api.deleteDashboard).toHaveBeenCalledWith(10)
    expect(api.listDashboards).toHaveBeenCalledTimes(2)
  })

  it('supports search with 300ms debounce (US-70)', async () => {
    vi.useFakeTimers()
    await mountList(currentUsers.VIEWER)
    expect(api.listDashboards).toHaveBeenCalledTimes(1)

    await wrapper.get('[data-test="list-search"]').setValue('销售')
    await vi.advanceTimersByTimeAsync(300)
    await flushPromises()

    expect(api.listDashboards).toHaveBeenCalledTimes(2)
    expect(api.listDashboards.mock.calls[1][0]).toMatchObject({ q: '销售', page: 1 })
  })
})

describe('DashboardListView: visibility (#644, US-98)', () => {
  const labels = () => wrapper.findAll('[data-test="visibility"]').map((n) => n.text())
  const button = (id: number) => wrapper.find(`[data-test="actions-${id}"] [data-test="set-visibility"]`)
  const dialog = () => wrapper.findComponent({ name: 'VisibilityDialog' })
  beforeEach(() => api.getDashboard.mockResolvedValue(salesDashboard))

  it('ADMIN can set it on all, EDITOR on own, VIEWER on none', async () => {
    for (const [role, expected] of [['ADMIN', [true, true]], ['EDITOR', [true, false]], ['VIEWER', [false, false]]] as const) {
      await mountList(currentUsers[role])
      expect([10, 11].map((id) => button(id).exists()), role).toEqual(expected)
      wrapper.unmount()
    }
  })

  it('shows a number of people only when the backend sent one', async () => {
    const [mine, other] = dashboardPage.items
    api.listDashboards.mockResolvedValue({ ...dashboardPage, items: [
      mine,
      { ...other, id: 12, visibility: 'SPECIFIC_USERS', visibleUserCount: 2 },
      { ...other, id: 13, visibility: 'SPECIFIC_USERS', visibleUserCount: 0 },
      { ...other, id: 14, visibility: 'SPECIFIC_USERS' },
    ] })
    await mountList(currentUsers.EDITOR)
    expect(labels()).toEqual(['所有人', '指定 2 人', '仅自己', '指定可见'])
  })

  it('opens with the notice about this dashboard; a saved change is in the row before the list answers', async () => {
    await mountList(currentUsers.EDITOR)
    await button(10).trigger('click')
    expect(dialog().props()).toMatchObject({ kind: 'DASHBOARD', resource: { id: 10, ownerId: 2 } })
    expect(wrapper.getComponent(DashboardVisibilityNotice).props('dashboardId')).toBe(10)
    api.listDashboards.mockReturnValue(new Promise(() => {}))
    dialog().vm.$emit('saved', { settings: { visibility: 'SPECIFIC_USERS', users: [{}], version: 5 }, previousVersion: 4 })
    await flushPromises()
    expect(dialog().exists()).toBe(false)
    expect(labels()).toEqual(['指定 1 人', '所有人'])
    expect(api.listDashboards).toHaveBeenCalledTimes(2)
  })

  it('hands on to the dialog that a refusal may come from a chart the user may not see', async () => {
    const [first, ...others] = salesDashboard.charts
    api.getDashboard.mockResolvedValue({ ...salesDashboard, charts: [
      { ...first, accessible: false, name: null, chartType: null, datasetId: null }, ...others,
    ] })
    await mountList(currentUsers.EDITOR)
    await button(10).trigger('click')
    await flushPromises()
    expect(wrapper.get('[data-test="refusal-hint"]').text()).toContain('原因可能来自仪表盘里你无权查看的图表')
  })

  it('refused, or a delete refused as not visible: says so and reads the list again', async () => {
    const refused = new ApiError(403, { code: 'RESOURCE_NOT_VISIBLE', message: 'x' })
    await mountList(currentUsers.EDITOR)
    await button(10).trigger('click')
    dialog().vm.$emit('refused', refused)
    await flushPromises()
    expect(dialog().exists()).toBe(false)
    expect(ui.handleApiError).toHaveBeenLastCalledWith(refused)
    expect(api.listDashboards).toHaveBeenCalledTimes(2)
    api.deleteDashboard.mockRejectedValueOnce(refused)
    await wrapper.get('[data-test="actions-10"] [data-test="delete"]').trigger('click')
    await flushPromises()
    expect(ui.handleApiError).toHaveBeenCalledTimes(2)
    expect(api.listDashboards).toHaveBeenCalledTimes(3)
  })

  it('cannot be set while the dashboard is being deleted', async () => {
    api.deleteDashboard.mockReturnValue(new Promise(() => {}))
    await mountList(currentUsers.EDITOR)
    await wrapper.get('[data-test="actions-10"] [data-test="delete"]').trigger('click')
    await flushPromises()
    expect(button(10).attributes('disabled')).toBeDefined()
  })
})
