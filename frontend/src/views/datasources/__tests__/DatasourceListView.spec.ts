// Datasource list (PRD US-10, US-70): columns, buttons by permission, delete.
import { beforeEach, describe, expect, it, vi } from 'vitest'
import { flushPromises, mount, type VueWrapper } from '@vue/test-utils'
import { createPinia, setActivePinia } from 'pinia'
import { ApiError } from '../../../api/errors'
import type { Role } from '../../../api/types'
import { useAuthStore } from '../../../stores/auth'
import { useUiStore } from '../../../stores/ui'
import { datasourcePage, readerDatasource, writerDatasource } from '../../../test/fixtures/datasources'
import { failedSync, runningSync, succeededSync, truncatedSync } from '../../../test/fixtures/metadata'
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

const openPage = (total: number) => ({ items: [], page: 1, size: 1, total })
/** Calls for the table; the others count the datasources open to all editors. */
const listCalls = () => api.listDatasources.mock.calls.filter(([query]) => !query.accessMode)
const countCalls = () => api.listDatasources.mock.calls.filter(([query]) => query.accessMode)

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
  api.listDatasources.mockImplementation((query) => Promise.resolve(query.accessMode ? openPage(0) : datasourcePage))
  document.body.innerHTML = ''
})

describe('DatasourceListView: list (US-10, US-70)', () => {
  it('shows name, type, host, database, privilege check, owner and update time', async () => {
    const wrapper = await mountView()

    expect(api.listDatasources).toHaveBeenCalledWith({ page: 1, size: 20 }, expect.any(AbortSignal))
    const headers = wrapper.findAll('.el-table__header th').map((th) => th.text())
    expect(headers).toEqual(['名称', '类型', '主机', '库名', '权限检查', '使用范围', '元数据同步', '所有者', '更新时间', '操作'])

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

  it('shows the metadata sync status of each datasource (US-10, US-16)', async () => {
    api.listDatasources.mockResolvedValue({
      ...datasourcePage,
      items: [
        { ...readerDatasource, id: 11, name: 'never' },
        { ...readerDatasource, id: 12, name: 'running', sync: runningSync },
        { ...readerDatasource, id: 13, name: 'ok', sync: succeededSync },
        { ...readerDatasource, id: 14, name: 'cut', sync: truncatedSync },
        { ...readerDatasource, id: 15, name: 'failed', sync: failedSync },
      ],
      total: 5,
    })
    const wrapper = await mountView()
    const sync = (name: string) => row(wrapper, name).get('[data-test="sync"]')

    expect(sync('never').text()).toBe('从未同步')
    expect(sync('running').text()).toBe('同步中')
    expect(sync('ok').text()).toBe('同步成功')
    expect(sync('ok').attributes('title')).toBe(`${formatDateTime(succeededSync.finishedAt)}，6 张表，34 个字段`)
    expect(sync('cut').text()).toBe('同步成功，已截断')
    expect(sync('failed').text()).toBe('同步失败')
    expect(sync('failed').attributes('title')).toBe('连接数据源超时')
  })

  it('ADMIN: the name opens the detail page', async () => {
    const wrapper = await mountView()
    await row(wrapper, writerDatasource.name).get('[data-test="open-detail"]').trigger('click')
    expect(ui.push).toHaveBeenLastCalledWith(`/datasources/${writerDatasource.id}`)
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
    expect(wrapper.find('[data-test="open-detail"]').exists()).toBe(false)
  })

  it('empty list: "还没有数据源" with a create button for ADMIN', async () => {
    api.listDatasources.mockResolvedValue({ items: [], page: 1, size: 20, total: 0 })
    const wrapper = await mountView()
    expect(wrapper.get('[data-test="list-empty"]').text()).toContain('还没有数据源')
    await wrapper.get('[data-test="list-empty-create"]').trigger('click')
    expect(ui.push).toHaveBeenLastCalledWith('/datasources/new')
  })
})

describe('DatasourceListView: open to all editors (US-95)', () => {
  it('shows the mode of each datasource, ALL_EDITORS in the warning colour', async () => {
    api.listDatasources.mockImplementation((query) =>
      Promise.resolve(
        query.accessMode
          ? openPage(1)
          : { ...datasourcePage, items: [writerDatasource, { ...readerDatasource, accessMode: 'GRANTED' }] },
      ),
    )
    const wrapper = await mountView()
    const open = row(wrapper, writerDatasource.name).get('[data-test="access-mode"]')
    expect(open.text()).toBe('所有编辑者可用')
    expect(open.find('.el-tag--warning').exists()).toBe(true)
    const granted = row(wrapper, readerDatasource.name).get('[data-test="access-mode"]')
    expect(granted.text()).toBe('只限指定的编辑者')
    expect(granted.find('.el-tag--warning').exists()).toBe(false)
  })

  it('the notice counts all of them, not the shown page, and cannot be closed', async () => {
    api.listDatasources.mockImplementation((query) => Promise.resolve(query.accessMode ? openPage(37) : datasourcePage))
    const wrapper = await mountView()
    expect(countCalls()).toEqual([[{ accessMode: 'ALL_EDITORS', page: 1, size: 1 }]])
    const notice = wrapper.get('[data-test="open-notice"]')
    expect(notice.text()).toContain('有 37 个数据源对所有编辑者开放')
    expect(notice.find('.el-alert--warning').exists()).toBe(true)
    expect(notice.find('.el-alert__close-btn').exists()).toBe(false)
  })

  it('no notice when there is none', async () => {
    const wrapper = await mountView()
    expect(wrapper.find('[data-test="open-notice"]').exists()).toBe(false)
    expect(wrapper.find('[data-test="open-notice-error"]').exists()).toBe(false)
  })

  it('a failed count says so instead of looking like none, and can be retried', async () => {
    let fail = true
    api.listDatasources.mockImplementation((query) => {
      if (!query.accessMode) return Promise.resolve(datasourcePage)
      return fail
        ? Promise.reject(new ApiError(500, { code: 'INTERNAL_ERROR', message: 'boom' }))
        : Promise.resolve(openPage(2))
    })
    const wrapper = await mountView()
    expect(wrapper.get('[data-test="open-notice-error"]').text()).toContain('没有查到')
    fail = false
    await wrapper.get('[data-test="open-notice-retry"]').trigger('click')
    await flushPromises()
    expect(wrapper.find('[data-test="open-notice-error"]').exists()).toBe(false)
    expect(wrapper.get('[data-test="open-notice"]').text()).toContain('有 2 个')
  })

  it.each<Role>(['EDITOR', 'VIEWER'])('%s sees neither the notice nor the column, and nothing is counted', async (role) => {
    api.listDatasources.mockImplementation((query) => Promise.resolve(query.accessMode ? openPage(2) : datasourcePage))
    const wrapper = await mountView(role)
    expect(countCalls()).toHaveLength(0)
    expect(wrapper.find('[data-test="open-notice"]').exists()).toBe(false)
    expect(wrapper.find('[data-test="access-mode"]').exists()).toBe(false)
    expect(wrapper.text()).not.toContain('使用范围')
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
    expect(listCalls()).toHaveLength(2)
    expect(countCalls()).toHaveLength(2)
  })

  it('does nothing when cancelled', async () => {
    ui.confirm.mockRejectedValue('cancel')
    const wrapper = await mountView()
    await row(wrapper, writerDatasource.name).get('[data-test="delete"]').trigger('click')
    await flushPromises()
    expect(api.deleteDatasource).not.toHaveBeenCalled()
  })

  it('RESOURCE_IN_USE: opens the shared references dialog with referencing datasets', async () => {
    ui.confirm.mockResolvedValue('confirm')
    api.deleteDatasource.mockRejectedValue(
      new ApiError(409, {
        code: 'RESOURCE_IN_USE',
        message: 'x',
        details: {
          total: 1,
          references: [{ type: 'DATASET', id: 11, name: '订单明细', ownerId: 2, ownerName: '编辑者', accessible: true }],
        },
      }),
    )
    const wrapper = await mountView()

    await row(wrapper, readerDatasource.name).get('[data-test="delete"]').trigger('click')
    await flushPromises()

    const refState = useUiStore().references
    expect(refState).toMatchObject({
      title: '无法删除',
      total: 1,
      references: [{ type: 'DATASET', id: 11, name: '订单明细', ownerId: 2, ownerName: '编辑者' }],
    })
    expect(refState?.summary).toContain('被 1 个资源引用')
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
