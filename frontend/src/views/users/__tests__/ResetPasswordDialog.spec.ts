import { beforeEach, describe, expect, it, vi } from 'vitest'
import { flushPromises, mount, type VueWrapper } from '@vue/test-utils'
import { createPinia, setActivePinia } from 'pinia'
import { useAuthStore } from '../../../stores/auth'
import { currentUsers, userPage } from '../../../test/fixtures/users'
import ResetPasswordDialog from '../ResetPasswordDialog.vue'

const api = vi.hoisted(() => ({ resetUserPassword: vi.fn() }))
vi.mock('../../../api/endpoints/users', () => api)

const editor = userPage.items[1]

async function mountDialog(user = editor): Promise<VueWrapper> {
  const pinia = createPinia()
  setActivePinia(pinia)
  const auth = useAuthStore()
  auth.user = { ...currentUsers.ADMIN }
  auth.loaded = true
  const wrapper = mount(ResetPasswordDialog, {
    props: { user },
    global: { plugins: [pinia], stubs: { teleport: true } },
    attachTo: document.body,
  })
  // el-dialog renders its body on the tick after mounting.
  await flushPromises()
  return wrapper
}

async function submit(wrapper: VueWrapper, newPassword: string, confirm: string): Promise<void> {
  await wrapper.get('input[name="newPassword"]').setValue(newPassword)
  await wrapper.get('input[name="confirm"]').setValue(confirm)
  await wrapper.get('[data-test="reset-password-submit"]').trigger('click')
  await flushPromises()
}

beforeEach(() => {
  api.resetUserPassword.mockReset()
  document.body.innerHTML = ''
})

describe('ResetPasswordDialog (US-05)', () => {
  it('sends the new password and reports the updated user', async () => {
    const updated = { ...editor, version: editor.version + 1 }
    api.resetUserPassword.mockResolvedValue(updated)
    const wrapper = await mountDialog()

    await submit(wrapper, 'NewPassw0rd', 'NewPassw0rd')

    expect(api.resetUserPassword).toHaveBeenCalledWith(editor.id, { newPassword: 'NewPassw0rd' })
    expect(wrapper.emitted('done')).toEqual([[updated]])
  })

  it('checks the password rules and the confirmation before sending', async () => {
    const wrapper = await mountDialog()

    await submit(wrapper, 'short1', 'short2')

    expect(api.resetUserPassword).not.toHaveBeenCalled()
    await vi.waitFor(() => {
      expect(wrapper.text()).toContain('密码为 8～64 个字符')
      expect(wrapper.text()).toContain('两次输入的密码不一致')
    })
  })

  it('warns that the sessions end; for oneself, that one has to log in again', async () => {
    expect((await mountDialog()).text()).toContain('该用户的所有会话立即失效')
    document.body.innerHTML = ''
    expect((await mountDialog(userPage.items[0])).text()).toContain('重置后你需要用新密码重新登录')
  })
})
