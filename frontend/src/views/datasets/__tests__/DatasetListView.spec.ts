// Dataset list (PRD US-30, US-70, AC-01): columns, entries by role and owner, delete.
import { beforeEach, describe, expect, it, vi } from 'vitest'
import { flushPromises, mount, type VueWrapper } from '@vue/test-utils'
import { createPinia, setActivePinia } from 'pinia'
import { ApiError } from '../../../api/errors'
import type { Role } from '../../../api/types'
import { useAuthStore } from '../../../stores/auth'
import { useUiStore } from '../../../stores/ui'
import { datasetPage, ordersDataset, productsDataset, sqlOrdersSummary } from '../../../test/fixtures/datasets'
import { currentUsers } from '../../../test/fixtures/users'
import { GRANTED_ONLY_NOTICE } from '../../../utils/datasourceAccess'
import { formatDateTime } from '../../../utils/format'
import DatasetListView from '../DatasetListView.vue'

const api = vi.hoisted(() => ({
  listDatasets: vi.fn(),
  deleteDataset: vi.fn(),
}))
vi.mock('../../../api/endpoints/datasets', () => api)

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
  const wrapper = mount(DatasetListView, { global: { plugins: [pinia] }, attachTo: document.body })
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
  api.listDatasets.mockResolvedValue(datasetPage)
  document.body.innerHTML = ''
})

describe('DatasetListView: list (US-30, US-70)', () => {
  it('shows name, datasource, source table, field count, owner and update time', async () => {
    const wrapper = await mountView()

    expect(api.listDatasets).toHaveBeenCalledWith({ page: 1, size: 20 }, expect.any(AbortSignal))
    const headers = wrapper.findAll('.el-table__header th').map((th) => th.text())
    expect(headers).toEqual(['名称', '数据源', '来源表', '字段数', '所有者', '更新时间', '操作'])

    const products = row(wrapper, productsDataset.name).text()
    expect(products).toContain('示例库（只读）')
    expect(products).toContain('sample.products')
    expect(products).toContain('8')
    expect(products).toContain('编辑者')
    expect(products).toContain(formatDateTime(productsDataset.updatedAt))
    expect(row(wrapper, ordersDataset.name).get('[data-test="source"]').text()).toBe('sample.orders')
  })

  it('sorts by name through the API (US-70)', async () => {
    const wrapper = await mountView()
    await wrapper.findAll('.el-table__header th')[0].trigger('click')
    await flushPromises()
    expect(api.listDatasets).toHaveBeenLastCalledWith({ page: 1, size: 20, sort: 'name,asc' }, expect.any(AbortSignal))
  })

  it('the name opens the detail page', async () => {
    const wrapper = await mountView('EDITOR')
    await row(wrapper, ordersDataset.name).get('[data-test="open-detail"]').trigger('click')
    expect(ui.push).toHaveBeenLastCalledWith(`/datasets/${ordersDataset.id}`)
  })

  it.each<Role>(['ADMIN', 'EDITOR'])('%s can create', async (role) => {
    const wrapper = await mountView(role)
    await wrapper.get('[data-test="dataset-create"]').trigger('click')
    expect(ui.push).toHaveBeenLastCalledWith('/datasets/new')
  })

  it('ADMIN sees "新建 SQL 数据集" button and navigates to /datasets/new-sql (US-33, AC-01)', async () => {
    const wrapper = await mountView('ADMIN')
    const btn = wrapper.find('[data-test="dataset-create-sql"]')
    expect(btn.exists()).toBe(true)
    expect(btn.text()).toContain('新建 SQL 数据集')
    await btn.trigger('click')
    expect(ui.push).toHaveBeenLastCalledWith('/datasets/new-sql')
  })

  it.each<Role>(['EDITOR', 'VIEWER'])('%s does not see "新建 SQL 数据集" button (US-33, AC-01)', async (role) => {
    const wrapper = await mountView(role)
    expect(wrapper.find('[data-test="dataset-create-sql"]').exists()).toBe(false)
  })

  it('displays "SQL" as source for a SQL dataset row', async () => {
    api.listDatasets.mockResolvedValue({
      items: [sqlOrdersSummary, ...datasetPage.items],
      page: 1,
      size: 20,
      total: 3,
    })
    const wrapper = await mountView('EDITOR')
    expect(row(wrapper, sqlOrdersSummary.name).get('[data-test="source"]').text()).toBe('SQL')
  })

  it('empty list: "还没有数据集" with a create button', async () => {
    api.listDatasets.mockResolvedValue({ items: [], page: 1, size: 20, total: 0 })
    const wrapper = await mountView('EDITOR')
    expect(wrapper.get('[data-test="list-empty"]').text()).toContain('还没有数据集')
    await wrapper.get('[data-test="list-empty-create"]').trigger('click')
    expect(ui.push).toHaveBeenLastCalledWith('/datasets/new')
  })

  it('empty list: an EDITOR is told that only granted datasources are listed (#522)', async () => {
    api.listDatasets.mockResolvedValue({ items: [], page: 1, size: 20, total: 0 })
    const wrapper = await mountView('EDITOR')
    expect(wrapper.get('[data-test="list-empty"]').text()).toContain(GRANTED_ONLY_NOTICE)
  })

  it('empty list: not for ADMIN, who sees everything (#522)', async () => {
    api.listDatasets.mockResolvedValue({ items: [], page: 1, size: 20, total: 0 })
    const wrapper = await mountView('ADMIN')
    expect(wrapper.get('[data-test="list-empty"]').text()).toContain('还没有数据集')
    expect(wrapper.text()).not.toContain(GRANTED_ONLY_NOTICE)
  })
})

describe('DatasetListView: entries by owner (AC-01)', () => {
  it('ADMIN may delete anyone\'s dataset', async () => {
    const wrapper = await mountView('ADMIN')
    expect(row(wrapper, productsDataset.name).find('[data-test="delete"]').exists()).toBe(true)
    expect(row(wrapper, ordersDataset.name).find('[data-test="delete"]').exists()).toBe(true)
  })

  it('EDITOR may delete only its own', async () => {
    const wrapper = await mountView('EDITOR')
    // products belongs to the EDITOR (user 2), orders to the ADMIN.
    expect(row(wrapper, productsDataset.name).find('[data-test="delete"]').exists()).toBe(true)
    expect(row(wrapper, ordersDataset.name).find('[data-test="delete"]').exists()).toBe(false)
  })

  // The route keeps VIEWER out (architecture §3.2); the page still asks can().
  it('VIEWER sees no create or delete', async () => {
    const wrapper = await mountView('VIEWER')
    expect(wrapper.find('[data-test="dataset-create"]').exists()).toBe(false)
    expect(wrapper.find('[data-test="delete"]').exists()).toBe(false)
  })
})

describe('DatasetListView: delete', () => {
  it('asks first, deletes, then reloads the list', async () => {
    ui.confirm.mockResolvedValue('confirm')
    api.deleteDataset.mockResolvedValue(undefined)
    const wrapper = await mountView()

    await row(wrapper, productsDataset.name).get('[data-test="delete"]').trigger('click')
    await flushPromises()

    expect(ui.confirm.mock.calls[0][0]).toContain(productsDataset.name)
    expect(api.deleteDataset).toHaveBeenCalledWith(productsDataset.id)
    expect(ui.success).toHaveBeenCalledWith(`已删除「${productsDataset.name}」`)
    expect(api.listDatasets).toHaveBeenCalledTimes(2)
  })

  it('does nothing when cancelled', async () => {
    ui.confirm.mockRejectedValue('cancel')
    const wrapper = await mountView()
    await row(wrapper, productsDataset.name).get('[data-test="delete"]').trigger('click')
    await flushPromises()
    expect(api.deleteDataset).not.toHaveBeenCalled()
  })

  it('409 RESOURCE_IN_USE without list (FK fallback): opens references dialog with fallback info', async () => {
    ui.confirm.mockResolvedValue('confirm')
    api.deleteDataset.mockRejectedValue(
      new ApiError(409, { code: 'RESOURCE_IN_USE', message: '资源被引用', requestId: 'r', details: { total: 0 } }),
    )
    const wrapper = await mountView()

    await row(wrapper, ordersDataset.name).get('[data-test="delete"]').trigger('click')
    await flushPromises()

    const refState = useUiStore().references
    expect(refState).toMatchObject({
      title: '无法删除',
      summary: '「订单」仍被图表、仪表盘筛选器或报表引用，不能删除。',
      hint: '先删除引用它的图表、仪表盘筛选器或报表，再删除它。',
      references: [],
      total: 0,
    })
    expect(ui.handleApiError).not.toHaveBeenCalled()
    expect(api.listDatasets).toHaveBeenCalledTimes(1)
  })

  it('409 RESOURCE_IN_USE with references passes them and total to the shared references dialog', async () => {
    ui.confirm.mockResolvedValue('confirm')
    api.deleteDataset.mockRejectedValue(
      new ApiError(409, {
        code: 'RESOURCE_IN_USE',
        message: 'x',
        details: {
          total: 3,
          references: [{ type: 'CHART', id: 7, name: '各区域销售额', ownerId: 2, ownerName: '编辑者', accessible: true }],
        },
      }),
    )
    const wrapper = await mountView()
    await row(wrapper, ordersDataset.name).get('[data-test="delete"]').trigger('click')
    await flushPromises()

    const refState = useUiStore().references
    expect(refState?.summary).toContain('被 3 个图表、仪表盘筛选器或报表引用')
    expect(refState?.total).toBe(3)
    expect(refState?.references).toEqual([
      { type: 'CHART', id: 7, name: '各区域销售额', ownerId: 2, ownerName: '编辑者', accessible: true },
    ])
  })

  it('404: already deleted by someone else, the list is reloaded', async () => {
    ui.confirm.mockResolvedValue('confirm')
    const err = new ApiError(404, { code: 'NOT_FOUND', message: '数据集不存在', details: { resourceType: 'DATASET' } })
    api.deleteDataset.mockRejectedValue(err)
    const wrapper = await mountView()
    await row(wrapper, ordersDataset.name).get('[data-test="delete"]').trigger('click')
    await flushPromises()
    expect(ui.handleApiError).toHaveBeenCalledWith(err)
    expect(api.listDatasets).toHaveBeenCalledTimes(2)
  })

  it('other errors go the US-71 way', async () => {
    ui.confirm.mockResolvedValue('confirm')
    const err = new ApiError(500, { code: 'INTERNAL_ERROR', message: 'boom' })
    api.deleteDataset.mockRejectedValue(err)
    const wrapper = await mountView()
    await row(wrapper, ordersDataset.name).get('[data-test="delete"]').trigger('click')
    await flushPromises()
    expect(ui.handleApiError).toHaveBeenCalledWith(err)
    expect(api.listDatasets).toHaveBeenCalledTimes(1)
  })
})
