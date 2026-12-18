// Create / edit user (PRD US-05) with the real error handling and conflict dialog (PRD §2.7).
import { beforeEach, describe, expect, it, vi } from 'vitest'
import { flushPromises, mount, type VueWrapper } from '@vue/test-utils'
import { createPinia, setActivePinia } from 'pinia'
import { defineComponent, h } from 'vue'
import { ApiError } from '../../../api/errors'
import type { User } from '../../../api/types'
import ConflictDialog from '../../../components/common/ConflictDialog.vue'
import { useAuthStore } from '../../../stores/auth'
import { currentUsers, userPage } from '../../../test/fixtures/users'
import UserFormDialog from '../UserFormDialog.vue'

// Avoid real toast timers after jsdom teardown (#260). Keep the dialog and error handler real.
const toast = vi.hoisted(() => ({ error: vi.fn() }))
vi.mock('element-plus', async (importOriginal) => ({
  ...(await importOriginal<typeof import('element-plus')>()),
  ElMessage: toast,
}))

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

const editor: User = userPage.items[1]

function mountForm(userId?: number) {
  const pinia = createPinia()
  setActivePinia(pinia)
  const auth = useAuthStore()
  auth.user = { ...currentUsers.ADMIN }
  auth.loaded = true
  const Host = defineComponent({
    emits: ['saved', 'close', 'refresh'],
    setup(_, { emit }) {
      return () => [
        h(UserFormDialog, {
          userId,
          onSaved: (u: User) => emit('saved', u),
          onClose: () => emit('close'),
          onRefresh: () => emit('refresh'),
        }),
        h(ConflictDialog),
      ]
    },
  })
  return mount(Host, { global: { plugins: [pinia], stubs: { teleport: true } }, attachTo: document.body })
}

async function fill(wrapper: VueWrapper, values: Record<string, string>): Promise<void> {
  for (const [name, value] of Object.entries(values)) {
    await wrapper.get(`input[name="${name}"]`).setValue(value)
  }
}

async function save(wrapper: VueWrapper): Promise<void> {
  await wrapper.get('[data-test="user-form-submit"]').trigger('click')
  await flushPromises()
}

function errorUnder(wrapper: VueWrapper, name: string): string {
  const item = wrapper.get(`input[name="${name}"]`).element.closest('.el-form-item')
  return item?.querySelector('.el-form-item__error')?.textContent?.trim() ?? ''
}

beforeEach(() => {
  toast.error.mockClear()
  for (const fn of Object.values(api)) fn.mockReset()
  document.body.innerHTML = ''
})

describe('UserFormDialog: create', () => {
  it('creates a user with the trimmed display name and the default role VIEWER', async () => {
    const created = { ...editor, id: 9, username: 'bob', displayName: 'Bob', role: 'VIEWER' as const }
    api.createUser.mockResolvedValue(created)
    const wrapper = mountForm()
    await flushPromises()

    await fill(wrapper, { username: 'bob', displayName: '  Bob ', password: 'Passw0rd' })
    await save(wrapper)

    expect(api.getUser).not.toHaveBeenCalled()
    expect(api.createUser).toHaveBeenCalledWith({
      username: 'bob',
      displayName: 'Bob',
      role: 'VIEWER',
      password: 'Passw0rd',
    })
    expect(wrapper.emitted('saved')).toEqual([[created]])
  })

  it('checks username and password like the backend before sending', async () => {
    const wrapper = mountForm()
    await flushPromises()

    await fill(wrapper, { username: 'a b', displayName: 'x', password: 'password' })
    await save(wrapper)

    expect(api.createUser).not.toHaveBeenCalled()
    await vi.waitFor(() => {
      expect(errorUnder(wrapper, 'username')).toContain('3～32 位')
      expect(errorUnder(wrapper, 'password')).toBe('密码至少包含一个英文字母和一个数字')
    })
  })

  it('shows DUPLICATE_NAME under the username', async () => {
    api.createUser.mockRejectedValue(
      new ApiError(409, { code: 'DUPLICATE_NAME', message: '用户名已存在', details: { field: 'username' } }),
    )
    const wrapper = mountForm()
    await flushPromises()

    await fill(wrapper, { username: 'admin2', displayName: 'x', password: 'Passw0rd' })
    await save(wrapper)

    await vi.waitFor(() => expect(errorUnder(wrapper, 'username')).toBe('用户名已存在'))
    expect(wrapper.emitted('saved')).toBeUndefined()
  })

  it('shows backend fieldErrors under their fields (PRD §2.12)', async () => {
    api.createUser.mockRejectedValue(
      new ApiError(400, {
        code: 'VALIDATION_FAILED',
        message: '请求参数不合法',
        fieldErrors: [{ field: 'password', code: 'SIZE', message: '密码过长' }],
      }),
    )
    const wrapper = mountForm()
    await flushPromises()

    await fill(wrapper, { username: 'bob', displayName: 'Bob', password: 'Passw0rd' })
    await save(wrapper)

    await vi.waitFor(() => expect(errorUnder(wrapper, 'password')).toBe('密码过长'))
  })

  it('disables the save button while the request is in flight', async () => {
    let resolve: (u: User) => void = () => undefined
    api.createUser.mockReturnValue(new Promise<User>((r) => (resolve = r)))
    const wrapper = mountForm()
    await flushPromises()

    await fill(wrapper, { username: 'bob', displayName: 'Bob', password: 'Passw0rd' })
    await save(wrapper)
    await save(wrapper)

    expect(api.createUser).toHaveBeenCalledOnce()
    expect(wrapper.get('[data-test="user-form-submit"]').classes()).toContain('is-loading')
    resolve(editor)
    await flushPromises()
    expect(wrapper.get('[data-test="user-form-submit"]').classes()).not.toContain('is-loading')
  })
})

describe('UserFormDialog: edit', () => {
  it('reads the detail first and sends back its version; the username cannot change', async () => {
    api.getUser.mockResolvedValue(editor)
    api.updateUser.mockResolvedValue({ ...editor, displayName: '新名字', version: editor.version + 1 })
    const wrapper = mountForm(editor.id)
    await flushPromises()

    expect(api.getUser).toHaveBeenCalledWith(editor.id)
    const username = wrapper.get('input[name="username"]').element as HTMLInputElement
    expect(username.value).toBe('editor')
    expect(username.disabled).toBe(true)
    expect(wrapper.find('input[name="password"]').exists()).toBe(false)

    await fill(wrapper, { displayName: '新名字' })
    await save(wrapper)

    expect(api.updateUser).toHaveBeenCalledWith(editor.id, {
      displayName: '新名字',
      role: 'EDITOR',
      version: editor.version,
    })
    expect(wrapper.emitted('saved')).toHaveLength(1)
  })

  it('an admin cannot change its own role: the select is disabled with a hint', async () => {
    api.getUser.mockResolvedValue(userPage.items[0])
    const wrapper = mountForm(currentUsers.ADMIN.id)
    await flushPromises()

    expect(wrapper.get('[data-test="self-role-hint"]').text()).toBe('不能修改自己的角色')
    for (const input of wrapper.findAll('[data-test="role-select"] input')) {
      expect((input.element as HTMLInputElement).disabled).toBe(true)
    }
  })

  it('SELF_OPERATION from the backend shows under the role field', async () => {
    api.getUser.mockResolvedValue(editor)
    api.updateUser.mockRejectedValue(
      new ApiError(400, {
        code: 'VALIDATION_FAILED',
        message: '请求参数不合法',
        fieldErrors: [{ field: 'role', code: 'SELF_OPERATION', message: '不能对自己执行此操作' }],
      }),
    )
    const wrapper = mountForm(editor.id)
    await flushPromises()
    await save(wrapper)

    await vi.waitFor(() =>
      expect(wrapper.get('[data-test="role-select"]').element.closest('.el-form-item')?.textContent).toContain(
        '不能对自己执行此操作',
      ),
    )
  })

  it('closes when the user cannot be read', async () => {
    api.getUser.mockRejectedValue(new ApiError(404, { code: 'NOT_FOUND', message: '用户不存在' }))
    const wrapper = mountForm(99)
    await flushPromises()
    expect(wrapper.emitted('close')).toHaveLength(1)
    expect(toast.error.mock.lastCall?.[0]).toMatchObject({ message: { props: { message: '用户不存在' } } })
  })
})

describe('UserFormDialog: version conflict (PRD §2.7, US-73)', () => {
  const conflict = () =>
    new ApiError(409, { code: 'VERSION_CONFLICT', message: '版本冲突', details: { currentVersion: 4 } })

  it('opens the conflict dialog; "重新加载" re-reads the detail into the form and refreshes the list', async () => {
    api.getUser.mockResolvedValueOnce(editor).mockResolvedValueOnce({ ...editor, displayName: '别人改的', version: 4 })
    api.updateUser.mockRejectedValueOnce(conflict())
    const wrapper = mountForm(editor.id)
    await flushPromises()

    await fill(wrapper, { displayName: '我改的' })
    await save(wrapper)

    expect(wrapper.text()).toContain('该内容已被其他人修改')
    await wrapper.get('[data-test="conflict-reload"]').trigger('click')
    await flushPromises()

    expect(api.getUser).toHaveBeenCalledTimes(2)
    expect((wrapper.get('input[name="displayName"]').element as HTMLInputElement).value).toBe('别人改的')
    expect(wrapper.emitted('refresh')).toHaveLength(1)
    expect(wrapper.emitted('saved')).toBeUndefined()

    // The next save carries the new version.
    api.updateUser.mockResolvedValueOnce({ ...editor, version: 5 })
    await save(wrapper)
    expect(api.updateUser).toHaveBeenLastCalledWith(editor.id, expect.objectContaining({ version: 4 }))
  })

  it('"取消" keeps what was typed and does not save', async () => {
    api.getUser.mockResolvedValue(editor)
    api.updateUser.mockRejectedValueOnce(conflict())
    const wrapper = mountForm(editor.id)
    await flushPromises()

    await fill(wrapper, { displayName: '我改的' })
    await save(wrapper)
    await wrapper.get('[data-test="conflict-cancel"]').trigger('click')
    await flushPromises()

    expect(api.getUser).toHaveBeenCalledOnce()
    expect(api.updateUser).toHaveBeenCalledOnce()
    expect((wrapper.get('input[name="displayName"]').element as HTMLInputElement).value).toBe('我改的')
  })
})
