// Datasource detail (US-16, US-17): sync button and status, schema tree, table preview.
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { flushPromises, mount, type VueWrapper } from '@vue/test-utils'
import { createPinia, setActivePinia } from 'pinia'
import { ApiError } from '../../../api/errors'
import type { Datasource, DatasourceSync, Role } from '../../../api/types'
import { chartPage } from '../../../test/fixtures/charts'
import { dashboardPage } from '../../../test/fixtures/dashboards'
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
import DatasourceAccessPanel from '../DatasourceAccessPanel.vue'
import DatasourceDetailView from '../DatasourceDetailView.vue'

const api = vi.hoisted(() => ({
  getDatasource: vi.fn(),
  syncDatasourceMetadata: vi.fn(),
  listSourceTables: vi.fn(),
  listSourceColumns: vi.fn(),
  previewSourceTable: vi.fn(),
  getDatasourceAccess: vi.fn(),
  updateDatasourceAccess: vi.fn(),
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

const lists = vi.hoisted(() => ({ listUsers: vi.fn(), listCharts: vi.fn(), listDashboards: vi.fn(), listReports: vi.fn() }))
vi.mock('../../../api/endpoints/users', () => ({ listUsers: lists.listUsers }))
vi.mock('../../../api/endpoints/charts', () => ({ listCharts: lists.listCharts }))
vi.mock('../../../api/endpoints/dashboards', () => ({ listDashboards: lists.listDashboards }))
vi.mock('../../../api/endpoints/reports', () => ({ listReports: lists.listReports }))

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
  it('warns only for legacy MySQL records reporting a MariaDB server', async () => {
    api.getDatasource.mockResolvedValueOnce({ ...syncedDatasource, type: 'MYSQL', serverVersion: '11.4.14-mArIaDb' })
    const w = await mountView()
    const alert = w.get('[data-test="vendor-mismatch"]')
    expect(alert.text()).toContain('按 MariaDB 类型重建')
    expect(alert.text()).toContain('更换为 MySQL')
    w.unmount()
  })

  it.each([
    ['MYSQL', undefined],
    ['MYSQL', '8.4.0'],
    ['MARIADB', '11.4.14-MariaDB'],
  ])('skips the warning for %s with version %s', async (type, serverVersion) => {
    api.getDatasource.mockResolvedValueOnce({ ...syncedDatasource, type, serverVersion })
    const w = await mountView()
    expect(w.find('[data-test="vendor-mismatch"]').exists()).toBe(false)
    w.unmount()
  })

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

  // PR #156 review: a late answer must not pull a user who already left back to the list.
  it('left before the detail failed to load: no error, no navigation', async () => {
    let fail: (e: unknown) => void = () => undefined
    api.getDatasource.mockReturnValue(new Promise((_, reject) => (fail = reject)))
    const w = await mountView()
    w.unmount()
    fail(new ApiError(404, { code: 'NOT_FOUND', message: '数据源不存在', requestId: 'r' }))
    await flushPromises()
    expect(ui.handleApiError).not.toHaveBeenCalled()
    expect(ui.push).not.toHaveBeenCalled()
  })

  it('moved to another datasource: the late answer of the first one is dropped', async () => {
    let resolveFirst: (d: Datasource) => void = () => undefined
    const second: Datasource = { ...syncedDatasource, id: 2, name: '第二个数据源' }
    api.getDatasource.mockReturnValueOnce(new Promise((r) => (resolveFirst = r))).mockResolvedValueOnce(second)
    const w = await mountView()
    await w.setProps({ datasourceId: 2 })
    await flushPromises()
    expect(w.get('[data-test="title"]').text()).toBe('第二个数据源')

    resolveFirst(syncedDatasource)
    await flushPromises()
    expect(w.get('[data-test="title"]').text()).toBe('第二个数据源')
  })

  it('moved to another datasource: a late error of the first one is ignored', async () => {
    let failFirst: (e: unknown) => void = () => undefined
    api.getDatasource
      .mockReturnValueOnce(new Promise((_, reject) => (failFirst = reject)))
      .mockResolvedValueOnce({ ...syncedDatasource, id: 2 })
    const w = await mountView()
    await w.setProps({ datasourceId: 2 })
    await flushPromises()
    failFirst(new ApiError(404, { code: 'NOT_FOUND', message: '数据源不存在', requestId: 'r' }))
    await flushPromises()
    expect(ui.handleApiError).not.toHaveBeenCalled()
    expect(ui.push).not.toHaveBeenCalled()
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
    // PR #156 review: the status panel agrees with the button while our request runs.
    expect(status(w)).toBe('RUNNING')
    expect(w.get('[data-testid="sync-status-detail"]').text()).toContain('正在读取表结构')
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

  it('never synced: while our sync runs, the tree and the panel say so too', async () => {
    api.getDatasource.mockResolvedValue(withSync(neverSync))
    api.listSourceTables.mockResolvedValue({ items: [], total: 0, truncated: false })
    let finish: (s: DatasourceSync) => void = () => undefined
    api.syncDatasourceMetadata.mockReturnValue(new Promise((r) => (finish = r)))
    const w = await mountView()
    expect(w.get('[data-testid="schema-tree-empty"]').text()).toContain('点"同步元数据"')

    await w.get('[data-test="sync"]').trigger('click')
    expect(w.get('[data-testid="schema-tree-empty"]').text()).toBe('正在同步元数据…')
    expect(status(w)).toBe('RUNNING')
    expect(w.get('[data-testid="sync-status-tag"]').text()).toBe('同步中')
    // Never synced before: nothing kept from an earlier sync.
    expect(w.find('[data-testid="sync-status-kept"]').exists()).toBe(false)

    finish(failedSync)
    await flushPromises()
    expect(status(w)).toBe('FAILED')
    expect(w.get('[data-testid="schema-tree-empty"]').text()).toContain('同步失败')
  })

  it('synced before: while our sync runs, the panel keeps the earlier tables', async () => {
    api.syncDatasourceMetadata.mockReturnValue(new Promise(() => undefined))
    const w = await mountView()
    await w.get('[data-test="sync"]').trigger('click')
    expect(status(w)).toBe('RUNNING')
    expect(w.get('[data-testid="sync-status-kept"]').text()).toContain('6 张表，34 个字段')
  })

  // PR #156 review: one failed poll must not leave the button disabled for good.
  it('a failed poll is retried with a longer delay and polling goes on', async () => {
    vi.useFakeTimers({ toFake: ['setTimeout', 'clearTimeout'] })
    const down = new ApiError(0, { code: 'BACKEND_UNAVAILABLE', message: '无法连接服务器' })
    api.getDatasource
      .mockResolvedValueOnce(withSync(runningSync))
      .mockRejectedValueOnce(down)
      .mockResolvedValueOnce(withSync(succeededSync))
    const w = await mountView()

    await vi.advanceTimersByTimeAsync(3000)
    expect(api.getDatasource).toHaveBeenCalledTimes(2)
    expect(ui.handleApiError).not.toHaveBeenCalled()
    expect(w.get('[data-test="sync"]').attributes('disabled')).toBeDefined()

    // Next try after 6 s, not 3 s.
    await vi.advanceTimersByTimeAsync(3000)
    expect(api.getDatasource).toHaveBeenCalledTimes(2)
    await vi.advanceTimersByTimeAsync(3000)
    await flushPromises()
    expect(api.getDatasource).toHaveBeenCalledTimes(3)
    expect(status(w)).toBe('SUCCEEDED')
    expect(w.get('[data-test="sync"]').attributes('disabled')).toBeUndefined()
  })

  it('polls failing in a row: after the failed poll and its 3 retries (4 failures), shows the error and enables the button', async () => {
    vi.useFakeTimers({ toFake: ['setTimeout', 'clearTimeout'] })
    const down = new ApiError(503, { code: 'BACKEND_UNAVAILABLE', message: '无法连接服务器' })
    api.getDatasource.mockResolvedValueOnce(withSync(runningSync)).mockRejectedValue(down)
    const w = await mountView()

    // First poll after 3 s fails; retries after 6, 12 and 24 s fail too. Still waiting before the last.
    await vi.advanceTimersByTimeAsync(3000 + 6000 + 12000)
    expect(api.getDatasource).toHaveBeenCalledTimes(4)
    expect(ui.handleApiError).not.toHaveBeenCalled()
    expect(w.find('[data-test="sync-stale"]').exists()).toBe(false)
    await vi.advanceTimersByTimeAsync(24000)
    await flushPromises()
    expect(api.getDatasource).toHaveBeenCalledTimes(5)
    expect(ui.handleApiError).toHaveBeenCalledTimes(1)
    expect(ui.handleApiError).toHaveBeenCalledWith(down)
    const button = w.get('[data-test="sync"]')
    expect(button.attributes('disabled')).toBeUndefined()
    expect(button.text()).toBe('同步元数据')
    // The panel still shows the last status read (RUNNING), so it says that may be stale.
    expect(status(w)).toBe('RUNNING')
    expect(w.get('[data-test="sync-stale"]').text()).toContain('同步状态暂时获取不到')

    // No more polling; the admin can sync again and gets the current status.
    await vi.advanceTimersByTimeAsync(60000)
    expect(api.getDatasource).toHaveBeenCalledTimes(5)
    api.syncDatasourceMetadata.mockResolvedValue(succeededSync)
    await button.trigger('click')
    await flushPromises()
    expect(api.syncDatasourceMetadata).toHaveBeenCalledWith(1)
    expect(status(w)).toBe('SUCCEEDED')
    expect(w.find('[data-test="sync-stale"]').exists()).toBe(false)
  })

  it('poll answered 404 (datasource deleted): gives up at once', async () => {
    vi.useFakeTimers({ toFake: ['setTimeout', 'clearTimeout'] })
    const gone = new ApiError(404, { code: 'NOT_FOUND', message: '数据源不存在', requestId: 'r', details: { resourceType: 'DATASOURCE' } })
    api.getDatasource.mockResolvedValueOnce(withSync(runningSync)).mockRejectedValue(gone)
    const w = await mountView()
    await vi.advanceTimersByTimeAsync(3000)
    await flushPromises()
    expect(ui.handleApiError).toHaveBeenCalledWith(gone)
    expect(w.get('[data-test="sync"]').attributes('disabled')).toBeUndefined()
    await vi.advanceTimersByTimeAsync(60000)
    expect(api.getDatasource).toHaveBeenCalledTimes(2)
  })

  it('poll answered 401: stops quietly (http.ts goes to the login page)', async () => {
    vi.useFakeTimers({ toFake: ['setTimeout', 'clearTimeout'] })
    api.getDatasource
      .mockResolvedValueOnce(withSync(runningSync))
      .mockRejectedValue(new ApiError(401, { code: 'UNAUTHENTICATED', message: '未登录', requestId: 'r' }))
    await mountView()
    await vi.advanceTimersByTimeAsync(3000)
    await vi.advanceTimersByTimeAsync(60000)
    expect(api.getDatasource).toHaveBeenCalledTimes(2)
    expect(ui.handleApiError).not.toHaveBeenCalled()
  })

  it('left while a poll was in flight: its answer is dropped', async () => {
    vi.useFakeTimers({ toFake: ['setTimeout', 'clearTimeout'] })
    let fail: (e: unknown) => void = () => undefined
    api.getDatasource
      .mockResolvedValueOnce(withSync(runningSync))
      .mockReturnValueOnce(new Promise((_, reject) => (fail = reject)))
    const w = await mountView()
    await vi.advanceTimersByTimeAsync(3000)
    w.unmount()
    fail(new ApiError(503, { code: 'BACKEND_UNAVAILABLE', message: '无法连接服务器' }))
    await vi.advanceTimersByTimeAsync(60000)
    expect(api.getDatasource).toHaveBeenCalledTimes(2)
    expect(ui.handleApiError).not.toHaveBeenCalled()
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

describe('DatasourceDetailView: usage grants (US-95)', () => {
  const settings = (accessMode: 'ALL_EDITORS' | 'GRANTED', version: number) => ({ accessMode, grants: [], version })
  const modeTag = (w: VueWrapper) => w.get('[data-test="access-mode-tag"]')

  async function openAccessTab(w: VueWrapper): Promise<void> {
    await w.get('#tab-access').trigger('click')
    await flushPromises()
  }

  beforeEach(() => {
    for (const fn of Object.values(lists)) {
      fn.mockReset()
      fn.mockResolvedValue({ items: [], page: 1, size: 100, total: 0 })
    }
    api.getDatasourceAccess.mockResolvedValue(settings('ALL_EDITORS', 0))
  })

  it('ADMIN sees the mode at once; the grants and what is public load when the tab is opened', async () => {
    const w = await mountView()
    expect(modeTag(w).text()).toBe('所有编辑者可用')
    expect(modeTag(w).find('.el-tag--warning').exists()).toBe(true)
    expect(api.getDatasourceAccess).not.toHaveBeenCalled()

    await openAccessTab(w)
    expect(api.getDatasourceAccess).toHaveBeenCalledWith(1, expect.any(AbortSignal))
    expect(w.find('[data-test="access-panel"]').exists()).toBe(true)
    expect(w.find('[data-test="published-content"]').exists()).toBe(true)
    w.unmount()
  })

  // The route is ADMIN only; the page must not show or ask for any of it either.
  it.each<Role>(['EDITOR', 'VIEWER'])('%s gets no tab, no mode and no request', async (role) => {
    const w = await mountView(role)
    expect(w.find('#tab-access').exists()).toBe(false)
    expect(w.find('[data-test="access-mode-tag"]').exists()).toBe(false)
    expect(w.find('[data-test="access-panel"]').exists()).toBe(false)
    expect(w.find('[data-test="published-content"]').exists()).toBe(false)
    expect(api.getDatasourceAccess).not.toHaveBeenCalled()
    for (const fn of Object.values(lists)) expect(fn).not.toHaveBeenCalled()
    w.unmount()
  })

  it('takes over a saved mode, but not one older than what it shows', async () => {
    const w = await mountView()
    await openAccessTab(w)
    const panel = w.findComponent(DatasourceAccessPanel)
    panel.vm.$emit('settings', settings('GRANTED', 5))
    await flushPromises()
    expect(modeTag(w).text()).toBe('只限指定的编辑者')
    panel.vm.$emit('settings', settings('ALL_EDITORS', 4))
    await flushPromises()
    expect(modeTag(w).text()).toBe('只限指定的编辑者')
    w.unmount()
  })

  it('a poll answered from before the save does not bring the old mode back', async () => {
    vi.useFakeTimers()
    api.getDatasource.mockResolvedValue(withSync(runningSync))
    const w = await mountView()
    await openAccessTab(w)
    w.findComponent(DatasourceAccessPanel).vm.$emit('settings', settings('GRANTED', 1))
    api.getDatasource.mockResolvedValue(withSync(succeededSync))
    await vi.advanceTimersByTimeAsync(3000)
    expect(status(w)).toBe('SUCCEEDED')
    expect(modeTag(w).text()).toBe('只限指定的编辑者')
    w.unmount()
  })

  describe('what is public is read again (CR-007 §5)', () => {
    const published = (w: VueWrapper) => w.get('[data-test="published-content"]').text()
    const reads = () => [lists.listCharts, lists.listDashboards, lists.listReports].map((fn) => fn.mock.calls.length)
    const conflict = () => new ApiError(409, { code: 'VERSION_CONFLICT', message: 'x' })

    /** Opens the tab, then an editor saves a chart and a dashboard. */
    async function openThenPublish(): Promise<VueWrapper> {
      api.getDatasourceAccess.mockResolvedValue(settings('GRANTED', 0))
      const w = await mountView()
      await openAccessTab(w)
      expect(reads()).toEqual([1, 1, 1])
      lists.listCharts.mockResolvedValue({ ...chartPage, items: [{ ...chartPage.items[0], name: '新图表' }], total: 1 })
      lists.listDashboards.mockResolvedValue({
        ...dashboardPage,
        items: [{ ...dashboardPage.items[0], name: '新看板' }],
        total: 1,
      })
      expect(published(w)).not.toContain('新图表')
      return w
    }

    async function save(w: VueWrapper): Promise<void> {
      await w.get('[data-test="mode-all"] input').setValue()
      await w.get('[data-test="access-save"]').trigger('click')
      await flushPromises()
    }

    it('after a save: all lists once more, with the new content', async () => {
      api.updateDatasourceAccess.mockResolvedValue(settings('ALL_EDITORS', 1))
      const w = await openThenPublish()
      await save(w)
      expect(reads()).toEqual([2, 2, 2])
      expect(published(w)).toContain('新图表')
      expect(published(w)).toContain('新看板')
      w.unmount()
    })

    it.each([
      ['409', conflict],
      ['500', () => new ApiError(500, { code: 'INTERNAL_ERROR', message: 'boom' })],
    ])('not after a save that failed (%s), and no success is reported', async (_, error) => {
      api.updateDatasourceAccess.mockRejectedValue(error())
      const w = await openThenPublish()
      await save(w)
      expect(api.updateDatasourceAccess).toHaveBeenCalledTimes(1)
      expect(reads()).toEqual([1, 1, 1])
      expect(ui.success).not.toHaveBeenCalled()
      w.unmount()
    })

    it('when the tab is opened again', async () => {
      const w = await openThenPublish()
      await w.get('#tab-schema').trigger('click')
      expect(reads()).toEqual([1, 1, 1])
      await openAccessTab(w)
      expect(reads()).toEqual([2, 2, 2])
      expect(published(w)).toContain('新图表')
      expect(published(w)).toContain('新看板')
      w.unmount()
    })
  })
})
