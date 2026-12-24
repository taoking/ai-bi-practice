// New single-table dataset (US-30): datasource → table in the SchemaTree → name → save.
import { beforeEach, describe, expect, it, vi } from 'vitest'
import { flushPromises, mount, type VueWrapper } from '@vue/test-utils'
import { createPinia, setActivePinia } from 'pinia'
import { ElSelect } from 'element-plus'
import { ApiError } from '../../../api/errors'
import type { Datasource, DatasourcePage, Role, SourceTable } from '../../../api/types'
import { useAuthStore } from '../../../stores/auth'
import { productsDataset } from '../../../test/fixtures/datasets'
import { writerDatasource } from '../../../test/fixtures/datasources'
import { productsPreview, runningSync, sampleTables, syncedDatasource } from '../../../test/fixtures/metadata'
import { currentUsers } from '../../../test/fixtures/users'
import { PICKER_LOAD_FAILED } from '../../../composables/usePickerState'
import { GRANTED_ONLY_NOTICE } from '../../../utils/datasourceAccess'
import DatasetCreateView from '../DatasetCreateView.vue'

const api = vi.hoisted(() => ({
  listDatasources: vi.fn(),
  listSourceTables: vi.fn(),
  listSourceColumns: vi.fn(),
  previewSourceTable: vi.fn(),
  createTableDataset: vi.fn(),
}))
vi.mock('../../../api/endpoints/datasources', () => ({
  listDatasources: api.listDatasources,
  listSourceTables: api.listSourceTables,
  listSourceColumns: api.listSourceColumns,
  previewSourceTable: api.previewSourceTable,
}))
vi.mock('../../../api/endpoints/datasets', () => ({ createTableDataset: api.createTableDataset }))

const ui = vi.hoisted(() => ({
  success: vi.fn(),
  handleApiError: vi.fn(),
  showErrorToast: vi.fn(),
  push: vi.fn(),
}))
vi.mock('element-plus', async (importOriginal) => ({
  ...(await importOriginal<typeof import('element-plus')>()),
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

/** syncedDatasource (id 1, synced) and writerDatasource (id 2, never synced). */
const page: DatasourcePage = { items: [syncedDatasource, writerDatasource], page: 1, size: 100, total: 2 }
const PRODUCTS: SourceTable = { schema: 'sample', name: 'products', type: 'TABLE' }
const REGIONS: SourceTable = { schema: 'sample', name: 'regions', type: 'TABLE' }

async function mountView(role: Role = 'EDITOR'): Promise<VueWrapper> {
  const pinia = createPinia()
  setActivePinia(pinia)
  const auth = useAuthStore()
  auth.user = { ...currentUsers[role] }
  auth.loaded = true
  const wrapper = mount(DatasetCreateView, { global: { plugins: [pinia] }, attachTo: document.body })
  await flushPromises()
  return wrapper
}

async function pickDatasource(w: VueWrapper, ds: Datasource): Promise<void> {
  w.getComponent(ElSelect).vm.$emit('update:modelValue', ds.id)
  await flushPromises()
}

async function pickTable(w: VueWrapper, t: SourceTable): Promise<void> {
  w.findComponent({ name: 'SchemaTree' }).vm.$emit('select', t)
  await flushPromises()
}

const nameInput = (w: VueWrapper) => w.get('input[data-test="name-input"]')
const nameError = (w: VueWrapper) =>
  nameInput(w).element.closest('.el-form-item')?.querySelector('.el-form-item__error')?.textContent?.trim() ?? ''

beforeEach(() => {
  for (const fn of [...Object.values(api), ...Object.values(ui)]) fn.mockReset()
  api.listDatasources.mockResolvedValue(page)
  api.listSourceTables.mockResolvedValue(sampleTables)
  api.previewSourceTable.mockResolvedValue(productsPreview)
  document.body.innerHTML = ''
})

describe('DatasetCreateView: datasource', () => {
  it('offers the datasources by name and asks to pick one first', async () => {
    const w = await mountView()
    expect(api.listDatasources).toHaveBeenCalledWith({ page: 1, size: 100, sort: 'name,asc' }, expect.any(AbortSignal))
    expect(w.get('[data-test="pick-datasource"]').text()).toContain('先选择一个数据源')
    expect(w.find('[data-testid="schema-tree"]').exists()).toBe(false)
  })

  it('typing searches the datasources by name', async () => {
    const w = await mountView()
    const remote = w.getComponent(ElSelect).props('remoteMethod') as (q: string) => Promise<void>
    await remote(' 示例 ')
    expect(api.listDatasources).toHaveBeenLastCalledWith({ page: 1, size: 100, sort: 'name,asc', q: '示例' }, expect.any(AbortSignal))
  })

  it('more than one page of datasources: says to search', async () => {
    api.listDatasources.mockResolvedValue({ ...page, total: 150 })
    const w = await mountView()
    expect(w.get('[data-test="datasource-more"]').text()).toBe('只列出前 2 个，输入名称搜索')
  })

  describe('nothing to pick (#522)', () => {
    let w: VueWrapper
    const none = { items: [], page: 1, size: 100, total: 0 }
    const search = (q: string) =>
      (w.getComponent(ElSelect).props('remoteMethod') as (q: string) => Promise<void>)(q).then(flushPromises)

    it('tells an EDITOR that only granted datasources are listed, also while searching', async () => {
      api.listDatasources.mockResolvedValue(none)
      w = await mountView('EDITOR')
      expect(w.get('[data-test="granted-only"]').text()).toBe(GRANTED_ONLY_NOTICE)
      await search('abc')
      expect(w.get('[data-test="granted-only"]').text()).toBe(GRANTED_ONLY_NOTICE)

      // Granted in the meantime.
      api.listDatasources.mockResolvedValue(page)
      await search('')
      expect(w.find('[data-test="granted-only"]').exists()).toBe(false)
    })

    it('says nothing to ADMIN', async () => {
      api.listDatasources.mockResolvedValue(none)
      w = await mountView('ADMIN')
      expect(w.find('[data-test="granted-only"]').exists()).toBe(false)
    })

    it('a search without a match is only that', async () => {
      w = await mountView('EDITOR')
      expect(w.find('[data-test="granted-only"]').exists()).toBe(false)
      api.listDatasources.mockResolvedValue(none)
      await search('abc')
      expect(w.find('[data-test="granted-only"]').exists()).toBe(false)
      expect(w.getComponent(ElSelect).props('noDataText')).toBe('没有匹配的数据源')
    })

    it('says nothing when the list could not be loaded', async () => {
      api.listDatasources.mockRejectedValue(new ApiError(500, { code: 'INTERNAL_ERROR', message: '服务器错误' }))
      w = await mountView('EDITOR')
      expect(ui.handleApiError).toHaveBeenCalledOnce()
      expect(w.find('[data-test="granted-only"]').exists()).toBe(false)
      expect(w.getComponent(ElSelect).props('noDataText')).toBe(PICKER_LOAD_FAILED)
      await search('abc')
      expect(w.getComponent(ElSelect).props('noDataText')).toBe(PICKER_LOAD_FAILED)
      expect(ui.handleApiError).toHaveBeenCalledTimes(2)
    })
  })

  it('a synced datasource shows its schema tree and no warning', async () => {
    const w = await mountView()
    await pickDatasource(w, syncedDatasource)
    expect(api.listSourceTables).toHaveBeenCalledWith(syncedDatasource.id, {}, expect.any(AbortSignal))
    expect(w.find('[data-test="not-synced"]').exists()).toBe(false)
    expect(w.get('[data-test="pick-table"]').text()).toContain('选择一张表')
  })

  it('never synced: "请先让管理员同步元数据" (EDITOR has no link to sync)', async () => {
    api.listSourceTables.mockResolvedValue({ items: [], total: 0, truncated: false })
    const w = await mountView('EDITOR')
    await pickDatasource(w, writerDatasource)
    expect(w.get('[data-test="not-synced"]').text()).toContain('请先让管理员同步元数据')
    expect(w.find('[data-test="go-sync"]').exists()).toBe(false)
    expect(w.get('[data-testid="schema-tree-empty"]').text()).toBe('没有表结构，请先让管理员同步元数据')
  })

  it('never synced, ADMIN: a link to the datasource page to sync it', async () => {
    api.listSourceTables.mockResolvedValue({ items: [], total: 0, truncated: false })
    const w = await mountView('ADMIN')
    await pickDatasource(w, writerDatasource)
    await w.get('[data-test="go-sync"]').trigger('click')
    expect(ui.push).toHaveBeenCalledWith(`/datasources/${writerDatasource.id}`)
  })

  it('first sync still running: says to wait', async () => {
    api.listDatasources.mockResolvedValue({
      ...page,
      items: [{ ...writerDatasource, sync: { ...runningSync, lastSucceededAt: undefined, tableCount: undefined, columnCount: undefined } }],
    })
    api.listSourceTables.mockResolvedValue({ items: [], total: 0, truncated: false })
    const w = await mountView()
    await pickDatasource(w, writerDatasource)
    expect(w.get('[data-test="not-synced"]').text()).toContain('正在第一次同步元数据')
  })
})

describe('DatasetCreateView: table and save (US-30)', () => {
  it('picking a table fills the name with the table name and previews the table', async () => {
    const w = await mountView()
    await pickDatasource(w, syncedDatasource)
    await pickTable(w, PRODUCTS)
    expect(w.get('[data-test="picked-table"]').text()).toBe('sample.products')
    expect((nameInput(w).element as HTMLInputElement).value).toBe('products')
    expect(api.previewSourceTable).toHaveBeenCalledWith(syncedDatasource.id, { schema: 'sample', table: 'products' }, expect.any(AbortSignal))
  })

  it('another table replaces the default name, but not a name the user typed', async () => {
    const w = await mountView()
    await pickDatasource(w, syncedDatasource)
    await pickTable(w, PRODUCTS)
    await pickTable(w, REGIONS)
    expect((nameInput(w).element as HTMLInputElement).value).toBe('regions')

    await nameInput(w).setValue('地区表')
    await pickTable(w, PRODUCTS)
    expect((nameInput(w).element as HTMLInputElement).value).toBe('地区表')
  })

  it('save creates the dataset and opens it', async () => {
    api.createTableDataset.mockResolvedValue(productsDataset)
    const w = await mountView()
    await pickDatasource(w, syncedDatasource)
    await pickTable(w, PRODUCTS)
    await nameInput(w).setValue('  商品 ')
    await w.get('input[data-test="description-input"]').setValue(' 全部商品 ')
    await w.get('[data-test="form"]').trigger('submit')
    await flushPromises()

    expect(api.createTableDataset).toHaveBeenCalledWith({
      name: '商品',
      description: '全部商品',
      datasourceId: syncedDatasource.id,
      schema: 'sample',
      table: 'products',
    })
    expect(ui.success).toHaveBeenCalledWith('已新建数据集「products」')
    expect(ui.push).toHaveBeenCalledWith(`/datasets/${productsDataset.id}`)
  })

  it('no description: the field is left out', async () => {
    api.createTableDataset.mockResolvedValue(productsDataset)
    const w = await mountView()
    await pickDatasource(w, syncedDatasource)
    await pickTable(w, PRODUCTS)
    await w.get('[data-test="form"]').trigger('submit')
    await flushPromises()
    expect(api.createTableDataset.mock.calls[0][0]).not.toHaveProperty('description')
  })

  it('an empty name is not sent', async () => {
    const w = await mountView()
    await pickDatasource(w, syncedDatasource)
    await pickTable(w, PRODUCTS)
    await nameInput(w).setValue('   ')
    await w.get('[data-test="form"]').trigger('submit')
    await flushPromises()
    expect(api.createTableDataset).not.toHaveBeenCalled()
    await vi.waitFor(() => expect(nameError(w)).toBe('请输入名称'))
  })

  it('another datasource drops the picked table', async () => {
    const w = await mountView()
    await pickDatasource(w, syncedDatasource)
    await pickTable(w, PRODUCTS)
    await pickDatasource(w, writerDatasource)
    expect(w.find('[data-test="picked-table"]').exists()).toBe(false)
  })

  it('404 TABLE: the table left the metadata; says so, reloads the tree, drops the pick', async () => {
    api.createTableDataset.mockRejectedValue(
      new ApiError(404, { code: 'NOT_FOUND', message: '表不存在', requestId: 'r1', details: { resourceType: 'TABLE' } }),
    )
    const w = await mountView()
    await pickDatasource(w, syncedDatasource)
    await pickTable(w, PRODUCTS)
    await w.get('[data-test="form"]').trigger('submit')
    await flushPromises()

    expect(ui.showErrorToast).toHaveBeenCalledWith({ message: '这张表已不在表结构里，请重新选择。', requestId: 'r1' })
    expect(api.listSourceTables).toHaveBeenCalledTimes(2)
    expect(w.find('[data-test="picked-table"]').exists()).toBe(false)
    expect(ui.push).not.toHaveBeenCalled()
  })

  it('404 DATASOURCE: says so and reloads the datasources', async () => {
    api.createTableDataset.mockRejectedValue(
      new ApiError(404, { code: 'NOT_FOUND', message: '数据源不存在', requestId: 'r2', details: { resourceType: 'DATASOURCE' } }),
    )
    const w = await mountView()
    await pickDatasource(w, syncedDatasource)
    await pickTable(w, PRODUCTS)
    await w.get('[data-test="form"]').trigger('submit')
    await flushPromises()

    expect(ui.showErrorToast).toHaveBeenCalledWith({ message: '这个数据源已被删除，请重新选择。', requestId: 'r2' })
    expect(api.listDatasources).toHaveBeenCalledTimes(2)
    expect(w.find('[data-test="pick-datasource"]').exists()).toBe(true)
  })

  it('VALIDATION_FAILED: the backend error shows under the name', async () => {
    const err = new ApiError(400, {
      code: 'VALIDATION_FAILED',
      message: '参数不合法',
      fieldErrors: [{ field: 'name', code: 'SIZE', message: '名称太长' }],
    })
    api.createTableDataset.mockRejectedValue(err)
    const w = await mountView()
    await pickDatasource(w, syncedDatasource)
    await pickTable(w, PRODUCTS)
    await w.get('[data-test="form"]').trigger('submit')
    await flushPromises()

    const [passed, options] = ui.handleApiError.mock.calls[0]
    expect(passed).toBe(err)
    options.onFieldErrors({ name: '名称太长' }, err)
    await flushPromises()
    await vi.waitFor(() => expect(nameError(w)).toBe('名称太长'))
  })

  it('save is disabled while the request runs', async () => {
    api.createTableDataset.mockReturnValue(new Promise(() => undefined))
    const w = await mountView()
    await pickDatasource(w, syncedDatasource)
    await pickTable(w, PRODUCTS)
    await w.get('[data-test="form"]').trigger('submit')
    await flushPromises()
    await w.get('[data-test="form"]').trigger('submit')
    await flushPromises()
    expect(api.createTableDataset).toHaveBeenCalledOnce()
    expect(w.get('[data-test="save"]').attributes('disabled')).toBeDefined()
  })

  it('cancel goes back to the list', async () => {
    const w = await mountView()
    await w.get('[data-test="back"]').trigger('click')
    expect(ui.push).toHaveBeenCalledWith('/datasets')
  })
})
