// Usage grants of a datasource (US-95): mode, list, tightening, conflict and field errors.
import { beforeEach, describe, expect, it, vi } from 'vitest'
import { flushPromises, mount, type VueWrapper } from '@vue/test-utils'
import { ElOption, ElSelect } from 'element-plus'
import { createPinia, setActivePinia } from 'pinia'
import { ApiError } from '../../../api/errors'
import type { DatasetSummary, DatasourceAccessSettings, Id, Role, User } from '../../../api/types'
import { useUiStore } from '../../../stores/ui'
import { datasetPage } from '../../../test/fixtures/datasets'
import { allEditorsAccess } from '../../../test/fixtures/datasources'
import { userPage } from '../../../test/fixtures/users'
import { ACCESS_SCOPE_NOTICE } from '../../../utils/datasourceAccess'
import { setVersionConflictHandler } from '../../../utils/handleError'
import DatasourceAccessPanel from '../DatasourceAccessPanel.vue'

const api = vi.hoisted(() => ({
  getDatasourceAccess: vi.fn(),
  updateDatasourceAccess: vi.fn(),
  listUsers: vi.fn(),
  listDatasets: vi.fn(),
}))
vi.mock('../../../api/endpoints/datasources', () => ({
  getDatasourceAccess: api.getDatasourceAccess,
  updateDatasourceAccess: api.updateDatasourceAccess,
}))
vi.mock('../../../api/endpoints/users', () => ({ listUsers: api.listUsers }))
vi.mock('../../../api/endpoints/datasets', () => ({ listDatasets: api.listDatasets }))

const ui = vi.hoisted(() => ({ confirm: vi.fn(), success: vi.fn(), error: vi.fn() }))
vi.mock('element-plus', async (importOriginal) => ({
  ...(await importOriginal<typeof import('element-plus')>()),
  ElMessageBox: { confirm: ui.confirm },
  ElMessage: { success: ui.success, error: ui.error },
}))

function user(id: Id, username: string, role: Role = 'EDITOR', enabled = true): User {
  return { ...userPage.items[1], id, username, displayName: `名-${username}`, role, enabled }
}

const EDITOR = user(2, 'editor')
const VIEWER = user(3, 'viewer', 'VIEWER')
const LI = user(4, 'li')
const WANG = user(5, 'wang', 'EDITOR', false)
const ALL_USERS = [user(1, 'admin', 'ADMIN'), EDITOR, VIEWER, LI, WANG]

const dataset = (id: Id, ownerId: Id, ownerName = 'x'): DatasetSummary => ({
  ...datasetPage.items[0],
  id,
  ownerId,
  ownerName,
})
const pageOf = <T>(items: T[]) => ({ items, page: 1, size: 100, total: items.length })
const serverError = () => new ApiError(500, { code: 'INTERNAL_ERROR', message: '服务器内部错误', requestId: 'r-1' })

const granted = (over: Partial<DatasourceAccessSettings> = {}): DatasourceAccessSettings => ({
  ...allEditorsAccess,
  accessMode: 'GRANTED',
  ...over,
})

async function mountPanel(): Promise<VueWrapper> {
  const pinia = createPinia()
  setActivePinia(pinia)
  const w = mount(DatasourceAccessPanel, {
    props: { datasourceId: 7 },
    global: { plugins: [pinia] },
    attachTo: document.body,
  })
  await flushPromises()
  return w
}

async function choose(w: VueWrapper, mode: 'all' | 'granted'): Promise<void> {
  await w.get(`[data-test="mode-${mode}"] input`).setValue()
  await flushPromises()
}

async function pick(w: VueWrapper, ids: Id[]): Promise<void> {
  w.findComponent(ElSelect).vm.$emit('update:modelValue', ids)
  await flushPromises()
}

async function save(w: VueWrapper): Promise<void> {
  await w.get('[data-test="access-save"]').trigger('click')
  await flushPromises()
}

const has = (w: VueWrapper, test: string) => w.find(`[data-test="${test}"]`).exists()
const text = (w: VueWrapper, test: string) => w.get(`[data-test="${test}"]`).text()
const saveDisabled = (w: VueWrapper) => w.get('[data-test="access-save"]').attributes('disabled') !== undefined
const lastBody = () => api.updateDatasourceAccess.mock.lastCall?.[1]

beforeEach(() => {
  for (const fn of [...Object.values(api), ...Object.values(ui)]) fn.mockReset()
  api.getDatasourceAccess.mockResolvedValue(allEditorsAccess)
  api.updateDatasourceAccess.mockImplementation((_id, body) =>
    Promise.resolve({ accessMode: body.accessMode, grants: [], version: body.version + 1 }),
  )
  api.listUsers.mockResolvedValue(pageOf(ALL_USERS))
  api.listDatasets.mockResolvedValue(pageOf([]))
  document.body.innerHTML = ''
})

describe('DatasourceAccessPanel: showing the grants', () => {
  it('shows the fixed notice word for word (CR-007 §3.1), the mode and the list', async () => {
    const w = await mountPanel()
    expect(ACCESS_SCOPE_NOTICE).toBe(
      '这里只管谁能用这个数据源做图。已经做好的图表、报表、仪表盘筛选器和联动，各自可见范围内的用户仍能看、能用。',
    )
    expect(text(w, 'access-notice')).toBe(ACCESS_SCOPE_NOTICE)
    expect(text(w, 'mode-granted-text')).toContain('已保存的图表、报表、仪表盘筛选器和联动仍对各自可见范围内的用户开放')
    expect(w.get('[data-test="all-editors-warning"]').find('.el-alert--warning').exists()).toBe(true)
    expect(text(w, 'grant-2')).toBe('名-editor（editor）')
    expect(saveDisabled(w)).toBe(true)
    expect(w.emitted('settings')).toEqual([[allEditorsAccess]])
    w.unmount()
  })

  it('marks people whose grant has no effect: other role, disabled', async () => {
    api.getDatasourceAccess.mockResolvedValue(
      granted({ grants: [...allEditorsAccess.grants, { ...allEditorsAccess.grants[0], userId: 5, username: 'wang' }] }),
    )
    const w = await mountPanel()
    expect(text(w, 'grant-3')).toContain('当前是查看者，不生效')
    expect(text(w, 'grant-5')).toContain('已禁用')
    expect(w.get('[data-test="grant-2"]').find('[data-test="grant-inactive"]').exists()).toBe(false)
    expect(has(w, 'all-editors-warning')).toBe(false)
    w.unmount()
  })

  it('an empty list means ADMINs only', async () => {
    api.getDatasourceAccess.mockResolvedValue(granted({ grants: [] }))
    const w = await mountPanel()
    expect(text(w, 'grant-empty')).toContain('只有管理员能用')
    w.unmount()
  })

  it('offers EDITORs of all pages (disabled ones too) and people already on the list, nobody else', async () => {
    const many = Array.from({ length: 100 }, (_, i) => user(100 + i, `v${i}`, 'VIEWER'))
    api.listUsers.mockImplementation(({ page }) =>
      Promise.resolve({ items: page === 1 ? many : ALL_USERS, page, size: 100, total: 105 }),
    )
    const w = await mountPanel()
    w.findComponent(ElSelect).vm.$emit('visibleChange', true)
    const ids = w.findAllComponents(ElOption).map((o) => o.props('value'))
    expect(ids).toEqual([2, 4, 3, 5])
    w.unmount()
  })

  it('a failed load shows the error with a retry, not an empty list', async () => {
    api.getDatasourceAccess.mockRejectedValueOnce(serverError())
    const w = await mountPanel()
    expect(text(w, 'access-error')).toContain('服务器内部错误')
    expect(text(w, 'access-error')).toContain('r-1')
    expect(has(w, 'access-save')).toBe(false)
    await w.get('[data-test="access-retry"]').trigger('click')
    await flushPromises()
    expect(has(w, 'access-error')).toBe(false)
    expect(has(w, 'grant-2')).toBe(true)
    w.unmount()
  })

  it('without the user list the grants still show and can be removed', async () => {
    api.listUsers.mockRejectedValueOnce(serverError())
    const w = await mountPanel()
    expect(text(w, 'users-problem')).toContain('加载失败')
    await w.get('[data-test="grant-remove-3"]').trigger('click')
    await save(w)
    expect(lastBody().userIds).toEqual([2])
    await w.get('[data-test="users-retry"]').trigger('click')
    await flushPromises()
    expect(has(w, 'users-problem')).toBe(false)
    w.unmount()
  })
})

describe('DatasourceAccessPanel: saving', () => {
  it('sends mode, the whole list and the version read, then goes on with the new version', async () => {
    api.getDatasourceAccess.mockResolvedValue(granted())
    const saved = granted({ version: 4 })
    api.updateDatasourceAccess.mockResolvedValueOnce(saved)
    const w = await mountPanel()
    await pick(w, [2, 3, 4])
    expect(has(w, 'access-dirty')).toBe(true)
    await save(w)
    expect(api.updateDatasourceAccess).toHaveBeenCalledWith(7, { accessMode: 'GRANTED', userIds: [2, 3, 4], version: 3 })
    expect(ui.confirm).not.toHaveBeenCalled()
    expect(ui.success).toHaveBeenCalled()
    expect(w.emitted('settings')?.at(-1)).toEqual([saved])
    expect(has(w, 'access-dirty')).toBe(false)

    await pick(w, [2])
    await save(w)
    expect(lastBody()).toEqual({ accessMode: 'GRANTED', userIds: [2], version: 4 })
    w.unmount()
  })

  it('opening to all editors keeps the list and asks nothing', async () => {
    api.getDatasourceAccess.mockResolvedValue(granted())
    const w = await mountPanel()
    await choose(w, 'all')
    expect(has(w, 'all-editors-warning')).toBe(true)
    expect(has(w, 'affected')).toBe(false)
    await save(w)
    expect(lastBody()).toEqual({ accessMode: 'ALL_EDITORS', userIds: [2, 3], version: 3 })
    expect(api.listDatasets).not.toHaveBeenCalled()
    w.unmount()
  })

  it('409: opens the conflict dialog and keeps the edits; reloading takes the latest', async () => {
    const latest = granted({ grants: [allEditorsAccess.grants[0]], version: 9 })
    api.getDatasourceAccess.mockResolvedValueOnce(granted()).mockResolvedValueOnce(latest)
    api.updateDatasourceAccess.mockRejectedValueOnce(
      new ApiError(409, { code: 'VERSION_CONFLICT', message: 'x', details: { currentVersion: 9 } }),
    )
    const w = await mountPanel()
    const store = useUiStore()
    const unregister = setVersionConflictHandler((err) => store.openConflict(err))
    await pick(w, [4])
    await save(w)
    expect(store.conflict).not.toBeNull()
    expect(api.updateDatasourceAccess).toHaveBeenCalledTimes(1)
    expect(has(w, 'grant-4')).toBe(true)

    await store.conflict?.reload()
    await flushPromises()
    expect(has(w, 'grant-4')).toBe(false)
    expect(has(w, 'grant-2')).toBe(true)
    await pick(w, [2, 4])
    await save(w)
    expect(lastBody().version).toBe(9)
    unregister()
    w.unmount()
  })

  it('400: puts each error at the person it is about, whatever the order shown', async () => {
    api.getDatasourceAccess.mockResolvedValue(granted({ grants: [] }))
    api.updateDatasourceAccess.mockRejectedValueOnce(
      new ApiError(400, {
        code: 'VALIDATION_FAILED',
        message: 'x',
        fieldErrors: [
          { field: 'userIds[0]', code: 'NOT_FOUND', message: '用户不存在' },
          { field: 'userIds[2]', code: 'INVALID_VALUE', message: '只能授权给编辑者' },
        ],
      }),
    )
    const w = await mountPanel()
    // Shown by username: editor (2), li (4), wang (5).
    await pick(w, [5, 2, 4])
    await save(w)
    expect(w.get('[data-test="grant-5"]').get('[data-test="grant-error"]').text()).toBe('用户不存在')
    expect(w.get('[data-test="grant-4"]').get('[data-test="grant-error"]').text()).toBe('只能授权给编辑者')
    expect(w.get('[data-test="grant-2"]').find('[data-test="grant-error"]').exists()).toBe(false)
    expect(text(w, 'grant-errors')).toContain('名-wang（wang）：用户不存在')
    expect(ui.error).not.toHaveBeenCalled()

    // Removing one person leaves the other error where it was.
    await w.get('[data-test="grant-remove-5"]').trigger('click')
    expect(text(w, 'grant-errors')).not.toContain('wang')
    expect(text(w, 'grant-errors')).toContain('名-li（li）：只能授权给编辑者')
    await w.get('[data-test="grant-remove-4"]').trigger('click')
    expect(has(w, 'grant-errors')).toBe(false)
    w.unmount()
  })

  it('400: names a duplicated person, and shows errors about nobody as a toast', async () => {
    api.getDatasourceAccess.mockResolvedValue(granted({ grants: [] }))
    api.updateDatasourceAccess.mockRejectedValueOnce(
      new ApiError(400, {
        code: 'VALIDATION_FAILED',
        message: 'x',
        fieldErrors: [
          { field: 'userIds[1]', code: 'DUPLICATE', message: '同一个用户只能出现一次' },
          { field: 'userIds', code: 'NOT_FOUND', message: '用户不存在' },
        ],
      }),
    )
    const w = await mountPanel()
    await pick(w, [2, 4])
    await save(w)
    expect(text(w, 'grant-errors')).toContain('名-li（li）：同一个用户只能出现一次')
    expect(ui.error).toHaveBeenCalledTimes(1)
    w.unmount()
  })

  it('more than 500 people cannot be saved', async () => {
    const w = await mountPanel()
    await pick(w, Array.from({ length: 501 }, (_, i) => i + 1))
    expect(text(w, 'too-many')).toContain('最多 500 人')
    expect(saveDisabled(w)).toBe(true)
    w.unmount()
  })
})

describe('DatasourceAccessPanel: not losing or doubling anything', () => {
  /** Whether the browser would ask before closing the page. */
  function asksBeforeUnload(): boolean {
    const event = new Event('beforeunload', { cancelable: true })
    window.dispatchEvent(event)
    return event.defaultPrevented
  }

  it('asks before leaving with unsaved changes, and only then', async () => {
    api.getDatasourceAccess.mockResolvedValue(granted())
    const w = await mountPanel()
    expect(asksBeforeUnload()).toBe(false)
    await pick(w, [2, 3, 4])
    expect(asksBeforeUnload()).toBe(true)
    await save(w)
    expect(asksBeforeUnload()).toBe(false)
    await choose(w, 'all')
    expect(asksBeforeUnload()).toBe(true)
    w.unmount()
    expect(asksBeforeUnload()).toBe(false)
  })

  it('two clicks at once send one save; nothing can be changed until it is answered', async () => {
    api.getDatasourceAccess.mockResolvedValue(granted())
    let answer: (s: DatasourceAccessSettings) => void = () => undefined
    api.updateDatasourceAccess.mockReturnValue(new Promise((resolve) => (answer = resolve)))
    const w = await mountPanel()
    await pick(w, [2, 3, 4])
    const button = w.get<HTMLButtonElement>('[data-test="access-save"]').element
    // Both before the page is drawn again, so the disabled button is not what stops the second one.
    button.click()
    button.click()
    await flushPromises()
    await save(w)
    expect(api.updateDatasourceAccess).toHaveBeenCalledTimes(1)
    expect(w.emitted('saved')).toBeUndefined()
    expect(w.findComponent(ElSelect).props('disabled')).toBe(true)
    expect(w.get('[data-test="mode-all"] input').attributes('disabled')).toBeDefined()
    expect(w.get('[data-test="grant-remove-2"]').attributes('disabled')).toBeDefined()

    answer(granted({ version: 4 }))
    await flushPromises()
    expect(w.emitted('saved')).toHaveLength(1)
    expect(w.findComponent(ElSelect).props('disabled')).toBe(false)
    w.unmount()
  })

  it('the confirmation survives a double click: opened once, a click beside it does not close it', async () => {
    const real = await vi.importActual<typeof import('element-plus')>('element-plus')
    ui.confirm.mockImplementation(real.ElMessageBox.confirm)
    api.listDatasets.mockResolvedValue(pageOf([dataset(1, 4)]))
    const w = await mountPanel()
    await choose(w, 'granted')
    const button = w.get<HTMLButtonElement>('[data-test="access-save"]').element
    button.click()
    button.click()
    await flushPromises()
    expect(ui.confirm).toHaveBeenCalledTimes(1)

    const overlay = document.querySelector('.el-overlay-message-box')
    expect(overlay).not.toBeNull()
    for (const type of ['mousedown', 'mouseup', 'click']) overlay?.dispatchEvent(new MouseEvent(type, { bubbles: true }))
    await flushPromises()
    // Still waiting for an answer: closing it would have made the form usable again.
    expect(w.findComponent(ElSelect).props('disabled')).toBe(true)

    const cancel = [...document.querySelectorAll<HTMLButtonElement>('.el-message-box button')].find((b) =>
      b.textContent?.includes('返回检查'),
    )
    cancel?.click()
    await vi.waitFor(() => expect(w.findComponent(ElSelect).props('disabled')).toBe(false))
    expect(api.updateDatasourceAccess).not.toHaveBeenCalled()
    w.unmount()
  })
})

describe('DatasourceAccessPanel: tightening', () => {
  it('lists the EDITORs owning datasets, over all pages, and says who is not listed', async () => {
    const first = Array.from({ length: 100 }, (_, i) => dataset(i + 1, 4))
    api.listDatasets.mockImplementation(({ page }) =>
      Promise.resolve({
        items: page === 1 ? first : [dataset(101, 1), dataset(102, 3), dataset(103, 5)],
        page,
        size: 100,
        total: 103,
      }),
    )
    const w = await mountPanel()
    expect(has(w, 'affected')).toBe(false)
    await choose(w, 'granted')

    expect(api.listDatasets).toHaveBeenCalledTimes(2)
    expect(api.listDatasets.mock.calls[0][0]).toMatchObject({ datasourceId: 7 })
    expect(text(w, 'affected-4')).toBe('名-li（li）：100 个数据集')
    expect(text(w, 'affected-5')).toBe('名-wang（wang）：1 个数据集，已禁用')
    // ADMINs are never affected, VIEWERs cannot use a datasource anyway.
    expect(has(w, 'affected-1')).toBe(false)
    expect(has(w, 'affected-3')).toBe(false)
    expect(text(w, 'affected-caveat')).toContain('只用别人的数据集做图的编辑者不在这里列出')
    expect(has(w, 'affected-incomplete')).toBe(false)
    w.unmount()
  })

  it('ticking adds to the list; with everyone on it the save asks nothing', async () => {
    api.listDatasets.mockResolvedValue(pageOf([dataset(1, 4), dataset(2, 5)]))
    const w = await mountPanel()
    await choose(w, 'granted')
    await w.get('[data-test="affected-4"] input').setValue(true)
    expect(has(w, 'grant-4')).toBe(true)
    await w.get('[data-test="affected-add-all"]').trigger('click')
    await save(w)
    expect(ui.confirm).not.toHaveBeenCalled()
    expect(lastBody()).toEqual({ accessMode: 'GRANTED', userIds: [2, 3, 4, 5], version: 3 })
    w.unmount()
  })

  it('leaving somebody out has to be confirmed, by name', async () => {
    api.listDatasets.mockResolvedValue(pageOf([dataset(1, 4)]))
    ui.confirm.mockRejectedValueOnce('cancel').mockResolvedValueOnce('confirm')
    const w = await mountPanel()
    await choose(w, 'granted')
    await save(w)
    expect(ui.confirm.mock.calls[0][0]).toContain('名-li（li）')
    expect(api.updateDatasourceAccess).not.toHaveBeenCalled()
    await save(w)
    expect(api.updateDatasourceAccess).toHaveBeenCalledTimes(1)
    w.unmount()
  })

  it('nobody owns a dataset: says so and keeps the caveat', async () => {
    api.listDatasets.mockResolvedValue(pageOf([dataset(1, 1)]))
    const w = await mountPanel()
    await choose(w, 'granted')
    expect(has(w, 'affected-none')).toBe(true)
    expect(has(w, 'affected-caveat')).toBe(true)
    w.unmount()
  })

  it.each(['listDatasets', 'listUsers'] as const)('%s failing never looks like "nobody"', async (name) => {
    const w = await mountPanel()
    api[name].mockRejectedValueOnce(serverError())
    ui.confirm.mockRejectedValueOnce('cancel')
    await choose(w, 'granted')
    expect(text(w, 'affected-error')).toContain('不能据此认为没有人受影响')
    expect(has(w, 'affected-none')).toBe(false)
    await save(w)
    expect(ui.confirm.mock.calls[0][0]).toContain('没有取全')
    expect(api.updateDatasourceAccess).not.toHaveBeenCalled()

    await w.get('[data-test="affected-retry"]').trigger('click')
    await flushPromises()
    expect(has(w, 'affected-error')).toBe(false)
    expect(has(w, 'affected-none')).toBe(true)
    w.unmount()
  })

  it('says the list may be short when datasets changed meanwhile or an owner is unknown', async () => {
    api.listDatasets.mockResolvedValue({ ...pageOf([dataset(1, 99, '张三')]), total: 2 })
    ui.confirm.mockRejectedValueOnce('cancel')
    const w = await mountPanel()
    await choose(w, 'granted')
    expect(text(w, 'affected-incomplete')).toContain('可能漏了人')
    expect(text(w, 'affected-incomplete')).toContain('张三')
    expect(has(w, 'affected-none')).toBe(false)
    await save(w)
    expect(ui.confirm.mock.calls[0][0]).toContain('没有取全')
    w.unmount()
  })

  it('cannot be saved while the affected editors are being read; going back stops it', async () => {
    api.listDatasets.mockReturnValue(new Promise(() => undefined))
    const w = await mountPanel()
    await choose(w, 'granted')
    expect(has(w, 'affected-loading')).toBe(true)
    expect(saveDisabled(w)).toBe(true)
    expect(api.listDatasets.mock.calls[0][1].aborted).toBe(false)
    await choose(w, 'all')
    expect(has(w, 'affected')).toBe(false)
    expect(api.listDatasets.mock.calls[0][1].aborted).toBe(true)
    w.unmount()
  })
})
