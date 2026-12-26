// User management list (PRD US-05, US-70): columns, buttons by permission, row actions.
import { beforeEach, describe, expect, it, vi } from 'vitest'
import { flushPromises, mount, type VueWrapper } from '@vue/test-utils'
import { createPinia, setActivePinia } from 'pinia'
import { ApiError } from '../../../api/errors'
import type { Role, User } from '../../../api/types'
import { useAuthStore } from '../../../stores/auth'
import { useUiStore } from '../../../stores/ui'
import { currentUsers, userPage } from '../../../test/fixtures/users'
import { formatDateTime } from '../../../utils/format'
import UserFormDialog from '../UserFormDialog.vue'
import ResetPasswordDialog from '../ResetPasswordDialog.vue'
import UserListView from '../UserListView.vue'
import { LAST_ADMIN_MESSAGE } from '../userErrors'

const api = vi.hoisted(() => ({
  listUsers: vi.fn(),
  createUser: vi.fn(),
  getUser: vi.fn(),
  updateUser: vi.fn(),
  deleteUser: vi.fn(),
  resetUserPassword: vi.fn(),
  enableUser: vi.fn(),
  disableUser: vi.fn(),
}))
vi.mock('../../../api/endpoints/users', () => api)

const ui = vi.hoisted(() => ({
  confirm: vi.fn(),
  alert: vi.fn(),
  success: vi.fn(),
  handleApiError: vi.fn(),
  showErrorToast: vi.fn(),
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

const [admin, editor, viewer] = userPage.items

async function mountView(role: Role = 'ADMIN'): Promise<VueWrapper> {
  const pinia = createPinia()
  setActivePinia(pinia)
  const auth = useAuthStore()
  auth.user = { ...currentUsers[role] }
  auth.loaded = true
  const wrapper = mount(UserListView, {
    global: { plugins: [pinia], stubs: { UserFormDialog: true, ResetPasswordDialog: true } },
    attachTo: document.body,
  })
  await flushPromises()
  return wrapper
}

function row(wrapper: VueWrapper, username: string) {
  const tr = wrapper.findAll('.el-table__body tr').find((r) => r.find('[data-test="username"]').text() === username)
  if (!tr) throw new Error(`no row ${username}`)
  return tr
}

function actions(wrapper: VueWrapper, username: string) {
  return wrapper.get(`[data-test="actions-${username}"]`)
}

beforeEach(() => {
  for (const fn of [...Object.values(api), ...Object.values(ui)]) fn.mockReset()
  api.listUsers.mockResolvedValue(userPage)
  document.body.innerHTML = ''
})

describe('UserListView: list (US-05, US-70)', () => {
  it('loads with the list parameters and shows username, display name, role, status, created time', async () => {
    const wrapper = await mountView()

    expect(api.listUsers).toHaveBeenCalledWith({ page: 1, size: 20 }, expect.any(AbortSignal))
    const cells = row(wrapper, 'viewer').findAll('td').map((td) => td.text())
    expect(cells.slice(0, 5)).toEqual(['viewer', '查看者', '查看者', '禁用', formatDateTime(viewer.createdAt)])
    expect(row(wrapper, 'editor').get('[data-test="status"]').text()).toBe('启用')
    expect(row(wrapper, 'editor').findAll('td')[2].text()).toBe('编辑者')
  })

  it('searches by username or display name with the shared search box', async () => {
    const wrapper = await mountView()
    expect(wrapper.get('input[data-test="list-search"]').attributes('placeholder')).toBe('按用户名或显示名搜索')

    await wrapper.get('input[data-test="list-search"]').setValue('ed')
    await vi.waitFor(() =>
      expect(api.listUsers).toHaveBeenLastCalledWith({ page: 1, size: 20, q: 'ed' }, expect.any(AbortSignal)),
    )
  })

  it('marks the own row and replaces disable / delete with a hint (不能对自己操作)', async () => {
    const wrapper = await mountView()

    expect(row(wrapper, 'admin').text()).toContain('我')
    const own = actions(wrapper, 'admin')
    expect(own.get('[data-test="self-hint"]').text()).toBe('不能禁用或删除自己')
    expect(own.find('[data-test="disable"]').exists()).toBe(false)
    expect(own.find('[data-test="delete"]').exists()).toBe(false)
    expect(own.find('[data-test="edit"]').exists()).toBe(true)
    expect(own.find('[data-test="reset-password"]').exists()).toBe(true)

    expect(actions(wrapper, 'editor').find('[data-test="disable"]').exists()).toBe(true)
    expect(actions(wrapper, 'viewer').find('[data-test="enable"]').exists()).toBe(true)
  })

  it('without user.manage (not ADMIN) shows no create or row buttons', async () => {
    const wrapper = await mountView('EDITOR')
    expect(wrapper.find('[data-test="user-create"]').exists()).toBe(false)
    expect(wrapper.find('[data-test="actions-editor"]').exists()).toBe(false)
  })

  it('empty list: guidance with "新建用户"', async () => {
    api.listUsers.mockResolvedValue({ items: [], page: 1, size: 20, total: 0 })
    const wrapper = await mountView()

    expect(wrapper.get('[data-test="list-empty"]').text()).toContain('还没有用户')
    await wrapper.get('[data-test="list-empty-create"]').trigger('click')
    expect(wrapper.findComponent(UserFormDialog).exists()).toBe(true)
  })
})

describe('UserListView: dialogs', () => {
  it('"新建用户" opens the form in create mode; saving closes it and reloads', async () => {
    const wrapper = await mountView()
    await wrapper.get('[data-test="user-create"]').trigger('click')

    const form = wrapper.findComponent(UserFormDialog)
    expect(form.props('userId')).toBeUndefined()
    api.listUsers.mockClear()
    form.vm.$emit('saved', { ...editor, id: 9, displayName: 'Bob' })
    await flushPromises()

    expect(wrapper.findComponent(UserFormDialog).exists()).toBe(false)
    expect(ui.success).toHaveBeenCalledWith('已新建用户「Bob」')
    expect(api.listUsers).toHaveBeenCalledOnce()
  })

  it('"编辑" opens the form for that user', async () => {
    const wrapper = await mountView()
    await actions(wrapper, 'editor').get('[data-test="edit"]').trigger('click')
    expect(wrapper.findComponent(UserFormDialog).props('userId')).toBe(editor.id)
  })

  it('"重置密码" opens the dialog for that user and reloads afterwards', async () => {
    const wrapper = await mountView()
    await actions(wrapper, 'viewer').get('[data-test="reset-password"]').trigger('click')

    const dialog = wrapper.findComponent(ResetPasswordDialog)
    expect(dialog.props('user')).toEqual(viewer)
    api.listUsers.mockClear()
    dialog.vm.$emit('done', viewer)
    await flushPromises()

    expect(wrapper.findComponent(ResetPasswordDialog).exists()).toBe(false)
    expect(api.listUsers).toHaveBeenCalledOnce()
  })
})

describe('UserListView: enable / disable / delete', () => {
  it('disable asks first; cancelling sends nothing', async () => {
    ui.confirm.mockRejectedValue('cancel')
    const wrapper = await mountView()

    await actions(wrapper, 'editor').get('[data-test="disable"]').trigger('click')
    await flushPromises()

    expect(ui.confirm).toHaveBeenCalledOnce()
    expect(api.disableUser).not.toHaveBeenCalled()
  })

  it('disable after confirming, then reload', async () => {
    ui.confirm.mockResolvedValue('confirm')
    api.disableUser.mockResolvedValue({ ...editor, enabled: false })
    const wrapper = await mountView()
    api.listUsers.mockClear()

    await actions(wrapper, 'editor').get('[data-test="disable"]').trigger('click')
    await flushPromises()

    expect(api.disableUser).toHaveBeenCalledWith(editor.id)
    expect(ui.success).toHaveBeenCalledWith('已禁用「编辑者」')
    expect(api.listUsers).toHaveBeenCalledOnce()
  })

  it('enable needs no confirmation', async () => {
    api.enableUser.mockResolvedValue({ ...viewer, enabled: true })
    const wrapper = await mountView()

    await actions(wrapper, 'viewer').get('[data-test="enable"]').trigger('click')
    await flushPromises()

    expect(ui.confirm).not.toHaveBeenCalled()
    expect(api.enableUser).toHaveBeenCalledWith(viewer.id)
  })

  it('LAST_ADMIN gets its own explanation', async () => {
    ui.confirm.mockResolvedValue('confirm')
    api.listUsers.mockResolvedValue({ ...userPage, items: [admin, { ...editor, role: 'ADMIN' }] })
    api.disableUser.mockRejectedValue(new ApiError(409, { code: 'LAST_ADMIN', message: 'x', requestId: 'r-9' }))
    const wrapper = await mountView()

    await actions(wrapper, 'editor').get('[data-test="disable"]').trigger('click')
    await flushPromises()

    expect(ui.showErrorToast).toHaveBeenCalledWith({ message: LAST_ADMIN_MESSAGE, requestId: 'r-9' })
  })

  it('delete asks first, then deletes and reloads', async () => {
    ui.confirm.mockResolvedValue('confirm')
    api.deleteUser.mockResolvedValue(undefined)
    const wrapper = await mountView()
    api.listUsers.mockClear()

    await actions(wrapper, 'viewer').get('[data-test="delete"]').trigger('click')
    await flushPromises()

    expect(ui.confirm.mock.calls[0][1]).toBe('删除用户')
    expect(api.deleteUser).toHaveBeenCalledWith(viewer.id)
    expect(api.listUsers).toHaveBeenCalledOnce()
  })

  it('RESOURCE_IN_USE: opens the shared references dialog with resources and disable action', async () => {
    const inUse = new ApiError(409, {
      code: 'RESOURCE_IN_USE',
      message: 'x',
      details: {
        total: 12,
        references: Array.from({ length: 12 }, (_, i) => ({
          type: 'CHART' as const,
          id: i + 1,
          name: `图表${i + 1}`,
          ownerId: editor.id,
          ownerName: editor.displayName,
          accessible: true,
        })),
      },
    })
    ui.confirm.mockResolvedValue('confirm')
    api.deleteUser.mockRejectedValue(inUse)
    api.disableUser.mockResolvedValue({ ...editor, enabled: false })
    const wrapper = await mountView()

    await actions(wrapper, 'editor').get('[data-test="delete"]').trigger('click')
    await flushPromises()

    expect(ui.confirm).toHaveBeenCalledOnce()
    const refState = useUiStore().references
    expect(refState).not.toBeNull()
    expect(refState?.title).toBe('无法删除')
    expect(refState?.summary).toBe('「编辑者」名下还有 12 个资源，不能删除。')
    expect(refState?.references).toHaveLength(12)
    expect(refState?.total).toBe(12)
    expect(refState?.action?.label).toBe('改为禁用')

    await refState?.action?.run()
    await flushPromises()
    expect(api.disableUser).toHaveBeenCalledWith(editor.id)
    expect(ui.handleApiError).not.toHaveBeenCalled()
  })

  it('RESOURCE_IN_USE without a list (foreign-key fallback) still opens references dialog', async () => {
    ui.confirm.mockResolvedValueOnce('confirm')
    api.deleteUser.mockRejectedValue(
      new ApiError(409, { code: 'RESOURCE_IN_USE', message: 'x', details: { total: 0 } }),
    )
    const wrapper = await mountView()

    await actions(wrapper, 'editor').get('[data-test="delete"]').trigger('click')
    await flushPromises()

    const refState = useUiStore().references
    expect(refState?.summary).toBe('「编辑者」名下还有资源，不能删除。')
    expect(refState?.references).toEqual([])
    expect(refState?.total).toBe(0)
    expect(refState?.action?.label).toBe('改为禁用')
    expect(api.disableUser).not.toHaveBeenCalled()
  })

  it('a disabled user that owns resources opens references dialog without disable action', async () => {
    ui.confirm.mockResolvedValue('confirm')
    api.deleteUser.mockRejectedValue(new ApiError(409, { code: 'RESOURCE_IN_USE', message: 'x', details: { total: 1 } }))
    const wrapper = await mountView()

    await actions(wrapper, 'viewer').get('[data-test="delete"]').trigger('click')
    await flushPromises()

    const refState = useUiStore().references
    expect(refState?.summary).toBe('「查看者」名下还有 1 个资源，不能删除。')
    expect(refState?.action).toBeUndefined()
    expect(api.disableUser).not.toHaveBeenCalled()
  })

  it('other errors (e.g. SELF_OPERATION from the backend) go through the US-71 handling', async () => {
    ui.confirm.mockResolvedValue('confirm')
    const err = new ApiError(400, {
      code: 'VALIDATION_FAILED',
      message: 'x',
      fieldErrors: [{ field: 'id', code: 'SELF_OPERATION', message: '不能对自己执行此操作' }],
    })
    api.deleteUser.mockRejectedValue(err)
    const wrapper = await mountView()

    await actions(wrapper, 'editor').get('[data-test="delete"]').trigger('click')
    await flushPromises()

    expect(ui.handleApiError).toHaveBeenCalledWith(err, expect.objectContaining({ onFieldErrors: expect.any(Function) }))
  })

  it('a row button cannot fire twice while its request is in flight', async () => {
    let resolve: (u: User) => void = () => undefined
    api.enableUser.mockReturnValue(new Promise<User>((r) => (resolve = r)))
    const wrapper = await mountView()

    const button = actions(wrapper, 'viewer').get('[data-test="enable"]')
    await button.trigger('click')
    await flushPromises()
    expect(button.attributes('disabled')).toBeDefined()
    await button.trigger('click')
    expect(api.enableUser).toHaveBeenCalledOnce()

    resolve({ ...viewer, enabled: true })
    await flushPromises()
  })
})
