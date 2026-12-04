// Datasource detail (US-16, US-17): sync button and status, schema tree, table preview.
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { flushPromises, mount, type VueWrapper } from '@vue/test-utils'
import { createPinia, setActivePinia } from 'pinia'
import { ApiError } from '../../../api/errors'
import type { Datasource, DatasourceSync, Role } from '../../../api/types'
import { readerDatasource } from '../../../test/fixtures/datasources'
import {
  failedSync,
  neverSync,
  productsPreview,
  runningSync,
  sampleTables,
  succeededSync,
  syncedDatasource,
} from '../../../test/fixtures/metadata'
import { currentUsers } from '../../../test/fixtures/users'
import { useAuthStore } from '../../../stores/auth'
import DatasourceDetailView from '../DatasourceDetailView.vue'

const api = vi.hoisted(() => ({
  getDatasource: vi.fn(),
  syncDatasourceMetadata: vi.fn(),
  listSourceTables: vi.fn(),
  listSourceColumns: vi.fn(),
  previewSourceTable: vi.fn(),
}))
vi.mock('../../../api/endpoints/datasources', () => api)

const ui = vi.hoisted(() => ({
  success: vi.fn(),
  error: vi.fn(),
  info: vi.fn(),
  handleApiError: vi.fn(),
  push: vi.fn(),
}))
vi.mock('element-plus', async (importOriginal) => ({
  ...(await importOriginal<typeof import('element-plus')>()),
  ElMessage: { success: ui.success, error: ui.error, info: ui.info },
}))
vi.mock('../../../utils/handleError', () => ({ handleApiError: ui.handleApiError }))
vi.mock('vue-router', async (importOriginal) => ({
  ...(await importOriginal<typeof import('vue-router')>()),
  useRouter: () => ({ push: ui.push }),
}))

const withSync = (sync: DatasourceSync): Datasource => ({ ...readerDatasource, sync })

async function mountView(role: Role = 'ADMIN'): Promise<VueWrapper> {
  const pinia = createPinia()
  setActivePinia(pinia)
  const auth = useAuthStore()
  auth.user = { ...currentUsers[role] }
  auth.loaded = true
  const wrapper = mount(DatasourceDetailView, {
    props: { datasourceId: 1 },
    global: { plugins: [pinia] },
    attachTo: document.body,
  })
  await flushPromises()
  return wrapper
}

const status = (w: VueWrapper) => w.get('[data-testid="sync-status"]').attributes('data-status')

beforeEach(() => {
  for (const fn of [...Object.values(api), ...Object.values(ui)]) fn.mockReset()
  api.getDatasource.mockResolvedValue(syncedDatasource)
  api.listSourceTables.mockResolvedValue(sampleTables)
  api.previewSourceTable.mockResolvedValue(productsPreview)
  document.body.innerHTML = ''
})

afterEach(() => {
  vi.useRealTimers()
})

describe('DatasourceDetailView: page', () => {
  it('shows the datasource, its sync status, the schema tree and a hint to pick a table', async () => {
    const w = await mountView()

    expect(api.getDatasource).toHaveBeenCalledWith(1)
    expect(w.get('[data-test="title"]').text()).toBe(readerDatasource.name)
    expect(w.get('[data-test="info"]').text()).toContain('sample-pg:5432 / sample')
    expect(status(w)).toBe('SUCCEEDED')
    expect(api.listSourceTables).toHaveBeenCalledWith(1, {}, expect.any(AbortSignal))
    expect(w.find('[data-testid="schema-tree"]').exists()).toBe(true)
    expect(w.get('[data-test="preview-hint"]').text()).toContain('选择一张表')
  })

  it('ADMIN gets the sync and edit buttons', async () => {
    const w = await mountView()
    expect(w.get('[data-test="sync"]').text()).toBe('同步元数据')
    await w.get('[data-test="edit"]').trigger('click')
    expect(ui.push).toHaveBeenLastCalledWith('/datasources/1/edit')
  })

  // The route is ADMIN only (架构 §3.2); the page still asks can() for its buttons.
  it('EDITOR sees no sync or edit button', async () => {
    const w = await mountView('EDITOR')
    expect(w.find('[data-test="sync"]').exists()).toBe(false)
    expect(w.find('[data-test="edit"]').exists()).toBe(false)
  })

  it('picking a table shows its preview', async () => {
    const w = await mountView()
    w.findComponent({ name: 'SchemaTree' }).vm.$emit('select', { schema: 'sample', name: 'products', type: 'TABLE' })
    await flushPromises()

    expect(api.previewSourceTable).toHaveBeenCalledWith(1, { schema: 'sample', table: 'products' }, expect.any(AbortSignal))
    expect(w.get('[data-testid="table-preview-title"]').text()).toBe('sample.products')
    expect(w.find('[data-test="preview-hint"]').exists()).toBe(false)
  })

  it('never synced: the tree says how to get the tables', async () => {
    api.getDatasource.mockResolvedValue(withSync(neverSync))
    api.listSourceTables.mockResolvedValue({ items: [], total: 0, truncated: false })
    const w = await mountView()
    expect(status(w)).toBe('NEVER')
    expect(w.get('[data-testid="schema-tree-empty"]').text()).toBe('还没有同步元数据，点"同步元数据"读取表结构')
  })

  it('a datasource that cannot be loaded: error shown, back to the list', async () => {
    const err = new ApiError(404, { code: 'NOT_FOUND', message: '数据源不存在', requestId: 'r' })
    api.getDatasource.mockRejectedValue(err)
    await mountView()
    expect(ui.handleApiError).toHaveBeenCalledWith(err)
    expect(ui.push).toHaveBeenCalledWith('/datasources')
  })
})

describe('DatasourceDetailView: sync (US-16)', () => {
  it('succeeded: shows the new status, says so, reloads the tree and clears the selection', async () => {
    api.getDatasource.mockResolvedValue(withSync(neverSync))
    let finish: (s: DatasourceSync) => void = () => undefined
    api.syncDatasourceMetadata.mockReturnValue(new Promise((r) => (finish = r)))
    const w = await mountView()
    w.findComponent({ name: 'SchemaTree' }).vm.$emit('select', { schema: 'sample', name: 'products', type: 'TABLE' })
    await flushPromises()

    await w.get('[data-test="sync"]').trigger('click')
    expect(api.syncDatasourceMetadata).toHaveBeenCalledWith(1)
    expect(w.get('[data-test="sync"]').attributes('disabled')).toBeDefined()
    expect(w.get('[data-test="sync"]').text()).toBe('同步中…')
    // A second click while it runs does nothing.
    await w.get('[data-test="sync"]').trigger('click')
    expect(api.syncDatasourceMetadata).toHaveBeenCalledTimes(1)

    finish(succeededSync)
    await flushPromises()
    expect(status(w)).toBe('SUCCEEDED')
    expect(ui.success).toHaveBeenCalledWith('同步完成：6 张表，34 个字段')
    expect(api.listSourceTables).toHaveBeenCalledTimes(2)
    expect(w.find('[data-test="preview-hint"]').exists()).toBe(true)
    expect(w.get('[data-test="sync"]').attributes('disabled')).toBeUndefined()
  })

  it('failed: shows the reason; the tree is not reloaded', async () => {
    api.syncDatasourceMetadata.mockResolvedValue(failedSync)
    const w = await mountView()
    await w.get('[data-test="sync"]').trigger('click')
    await flushPromises()

    expect(status(w)).toBe('FAILED')
    expect(w.get('[data-testid="sync-status-detail"]').text()).toContain('连接数据源超时')
    expect(ui.error).toHaveBeenCalledWith('同步失败：连接数据源超时')
    expect(api.listSourceTables).toHaveBeenCalledTimes(1)
  })

  it('another sync is running: waits for it by polling, then reloads the tree', async () => {
    vi.useFakeTimers({ toFake: ['setTimeout', 'clearTimeout'] })
    api.syncDatasourceMetadata.mockResolvedValue(runningSync)
    const w = await mountView()
    api.getDatasource.mockResolvedValueOnce(withSync(runningSync)).mockResolvedValueOnce(withSync(succeededSync))

    await w.get('[data-test="sync"]').trigger('click')
    await flushPromises()
    expect(ui.info).toHaveBeenCalledWith('已有同步正在进行，完成后自动刷新')
    expect(status(w)).toBe('RUNNING')
    expect(w.get('[data-test="sync"]').attributes('disabled')).toBeDefined()

    await vi.advanceTimersByTimeAsync(3000)
    await flushPromises()
    expect(api.getDatasource).toHaveBeenCalledTimes(2)
    expect(status(w)).toBe('RUNNING')

    await vi.advanceTimersByTimeAsync(3000)
    await flushPromises()
    expect(api.getDatasource).toHaveBeenCalledTimes(3)
    expect(status(w)).toBe('SUCCEEDED')
    expect(api.listSourceTables).toHaveBeenCalledTimes(2)
  })

  it('opened while the automatic sync after creation runs: polls too', async () => {
    vi.useFakeTimers({ toFake: ['setTimeout', 'clearTimeout'] })
    api.getDatasource.mockResolvedValueOnce(withSync(runningSync)).mockResolvedValueOnce(withSync(failedSync))
    const w = await mountView()
    expect(status(w)).toBe('RUNNING')

    await vi.advanceTimersByTimeAsync(3000)
    await flushPromises()
    expect(status(w)).toBe('FAILED')
    expect(ui.error).toHaveBeenCalledWith('同步失败：连接数据源超时')

    // Not RUNNING any more: no further requests.
    await vi.advanceTimersByTimeAsync(9000)
    expect(api.getDatasource).toHaveBeenCalledTimes(2)
  })

  it('stops polling when the page is left', async () => {
    vi.useFakeTimers({ toFake: ['setTimeout', 'clearTimeout'] })
    api.getDatasource.mockResolvedValue(withSync(runningSync))
    const w = await mountView()
    w.unmount()
    await vi.advanceTimersByTimeAsync(9000)
    expect(api.getDatasource).toHaveBeenCalledTimes(1)
  })

  it('a request error (e.g. 500 CREDENTIAL_DECRYPT_FAILED) goes to the error handler', async () => {
    const err = new ApiError(500, { code: 'CREDENTIAL_DECRYPT_FAILED', message: '密码无法解密', requestId: 'r' })
    api.syncDatasourceMetadata.mockRejectedValue(err)
    const w = await mountView()
    await w.get('[data-test="sync"]').trigger('click')
    await flushPromises()

    expect(ui.handleApiError).toHaveBeenCalledWith(err)
    expect(status(w)).toBe('SUCCEEDED')
    expect(w.get('[data-test="sync"]').attributes('disabled')).toBeUndefined()
  })
})
