// Datasource list (PRD US-10, US-70): columns, buttons by permission, delete.
import { beforeEach, describe, expect, it, vi } from 'vitest'
import { flushPromises, mount, type VueWrapper } from '@vue/test-utils'
import { createPinia, setActivePinia } from 'pinia'
import { ApiError } from '../../../api/errors'
import type { Role } from '../../../api/types'
import { useAuthStore } from '../../../stores/auth'
import { datasourcePage, readerDatasource, writerDatasource } from '../../../test/fixtures/datasources'
import { currentUsers } from '../../../test/fixtures/users'
import { formatDateTime } from '../../../utils/format'
import DatasourceListView from '../DatasourceListView.vue'

const api = vi.hoisted(() => ({
  listDatasources: vi.fn(),
  createDatasource: vi.fn(),
  getDatasource: vi.fn(),
  updateDatasource: vi.fn(),
  deleteDatasource: vi.fn(),
  testDatasourceConnection: vi.fn(),
}))
vi.mock('../../../api/endpoints/datasources', () => api)

const ui = vi.hoisted(() => ({
  confirm: vi.fn(),
  alert: vi.fn(),
  success: vi.fn(),
  handleApiError: vi.fn(),
  showErrorToast: vi.fn(),
  push: vi.fn(),
}))
vi.mock('element-plus', async (importOriginal) => ({
  ...(await importOriginal<typeof import('element-plus')>()),
  ElMessageBox: { confirm: ui.confirm, alert: ui.alert },
  ElMessage: { success: ui.success },
}))
vi.mock('../../../utils/handleError', () => ({
  handleApiError: ui.handleApiError,
  showErrorToast: ui.showErrorToast,
}))
vi.mock('vue-router', async (importOriginal) => ({
  ...(await importOriginal<typeof import('vue-router')>()),
  useRouter: () => ({ push: ui.push }),
}))

async function mountView(role: Role = 'ADMIN'): Promise<VueWrapper> {
  const pinia = createPinia()
  setActivePinia(pinia)
  const auth = useAuthStore()
  auth.user = { ...currentUsers[role] }
  auth.loaded = true
  const wrapper = mount(DatasourceListView, { global: { plugins: [pinia] }, attachTo: document.body })
  await flushPromises()
  return wrapper
}

function row(wrapper: VueWrapper, name: string) {
  const tr = wrapper.findAll('.el-table__body tr').find((r) => r.find('[data-test="name"]').text() === name)
  if (!tr) throw new Error(`no row ${name}`)
  return tr
}

beforeEach(() => {
  for (const fn of [...Object.values(api), ...Object.values(ui)]) fn.mockReset()
  api.listDatasources.mockResolvedValue(datasourcePage)
  document.body.innerHTML = ''
})

describe('DatasourceListView: list (US-10, US-70)', () => {
  it('shows name, type, host, database, privilege check, owner and update time', async () => {
    const wrapper = await mountView()

    expect(api.listDatasources).toHaveBeenCalledWith({ page: 1, size: 20 }, expect.any(AbortSignal))
    const headers = wrapper.findAll('.el-table__header th').map((th) => th.text())
    expect(headers).toEqual(['名称', '类型', '主机', '库名', '权限检查', '所有者', '更新时间', '操作'])

    const writer = row(wrapper, writerDatasource.name).text()
    expect(writer).toContain('PostgreSQL')
    expect(writer).toContain('sample-pg:5432')
    expect(writer).toContain('sample')
    expect(writer).toContain('有写权限，已确认风险')
    expect(writer).toContain('管理员')
    expect(writer).toContain(formatDateTime(writerDatasource.updatedAt))
    expect(row(wrapper, readerDatasource.name).get('[data-test="privilege"]').text()).toBe('只读')
  })

  it('the privilege tag lists findings and who acknowledged the risk', async () => {
    const wrapper = await mountView()
    const title = row(wrapper, writerDatasource.name).get('[data-test="privilege"]').attributes('title')
    expect(title).toContain('对 sample.feedback 有 INSERT 权限')
    expect(title).toContain('管理员 于')
  })

  it('ADMIN: create, edit go to the form pages', async () => {
    const wrapper = await mountView()

    await wrapper.get('[data-test="datasource-create"]').trigger('click')
    expect(ui.push).toHaveBeenLastCalledWith('/datasources/new')
    await row(wrapper, writerDatasource.name).get('[data-test="edit"]').trigger('click')
    expect(ui.push).toHaveBeenLastCalledWith(`/datasources/${writerDatasource.id}/edit`)
  })

  // US-06: the route is ADMIN only; the page still asks can() for its buttons.
  it.each<Role>(['EDITOR', 'VIEWER'])('%s sees no create button and no actions column', async (role) => {
    const wrapper = await mountView(role)
    expect(wrapper.find('[data-test="datasource-create"]').exists()).toBe(false)
    expect(wrapper.find('[data-test="edit"]').exists()).toBe(false)
    expect(wrapper.find('[data-test="delete"]').exists()).toBe(false)
  })

  it('empty list: "还没有数据源" with a create button for ADMIN', async () => {
    api.listDatasources.mockResolvedValue({ items: [], page: 1, size: 20, total: 0 })
    const wrapper = await mountView()
    expect(wrapper.get('[data-test="list-empty"]').text()).toContain('还没有数据源')
    await wrapper.get('[data-test="list-empty-create"]').trigger('click')
    expect(ui.push).toHaveBeenLastCalledWith('/datasources/new')
  })
})

describe('DatasourceListView: delete', () => {
  it('asks first, deletes, then reloads the list', async () => {
    ui.confirm.mockResolvedValue('confirm')
    api.deleteDatasource.mockResolvedValue(undefined)
    const wrapper = await mountView()

    await row(wrapper, writerDatasource.name).get('[data-test="delete"]').trigger('click')
    await flushPromises()

    expect(ui.confirm.mock.calls[0][0]).toContain(writerDatasource.name)
    expect(api.deleteDatasource).toHaveBeenCalledWith(writerDatasource.id)
    expect(ui.success).toHaveBeenCalledWith(`已删除「${writerDatasource.name}」`)
    expect(api.listDatasources).toHaveBeenCalledTimes(2)
  })

  it('does nothing when cancelled', async () => {
    ui.confirm.mockRejectedValue('cancel')
    const wrapper = await mountView()
    await row(wrapper, writerDatasource.name).get('[data-test="delete"]').trigger('click')
    await flushPromises()
    expect(api.deleteDatasource).not.toHaveBeenCalled()
  })

  it('RESOURCE_IN_USE: lists the datasets that use it', async () => {
    ui.confirm.mockResolvedValue('confirm')
    ui.alert.mockResolvedValue('confirm')
    api.deleteDatasource.mockRejectedValue(
      new ApiError(409, {
        code: 'RESOURCE_IN_USE',
        message: 'x',
        details: {
          total: 1,
          references: [{ type: 'DATASET', id: 11, name: '订单明细', ownerId: 2, ownerName: '编辑者' }],
        },
      }),
    )
    const wrapper = await mountView()

    await row(wrapper, readerDatasource.name).get('[data-test="delete"]').trigger('click')
    await flushPromises()

    expect(ui.alert).toHaveBeenCalledOnce()
    const [message, title] = ui.alert.mock.calls[0]
    expect(title).toBe('无法删除')
    const box = mount({ render: () => message })
    expect(box.text()).toContain('被 1 个资源引用')
    expect(box.text()).toContain('数据集：订单明细')
    expect(ui.handleApiError).not.toHaveBeenCalled()
  })

  it('other errors go the US-71 way', async () => {
    ui.confirm.mockResolvedValue('confirm')
    const err = new ApiError(500, { code: 'INTERNAL_ERROR', message: 'boom' })
    api.deleteDatasource.mockRejectedValue(err)
    const wrapper = await mountView()

    await row(wrapper, writerDatasource.name).get('[data-test="delete"]').trigger('click')
    await flushPromises()

    expect(ui.handleApiError).toHaveBeenCalledWith(err)
  })
})
