import { beforeEach, describe, expect, it, vi } from 'vitest'
import { flushPromises, mount } from '@vue/test-utils'
import { createPinia, setActivePinia } from 'pinia'
import { createMemoryHistory, createRouter, type Router } from 'vue-router'
import { ApiError } from '../../api/errors'
import type { CurrentUser } from '../../api/types'
import { useAuthStore } from '../../stores/auth'
import { currentUsers } from '../../test/fixtures/users'
import LoginView from '../LoginView.vue'

const api = vi.hoisted(() => ({ login: vi.fn(), logout: vi.fn(), getCurrentUser: vi.fn() }))
vi.mock('../../api/endpoints/auth', () => api)
vi.mock('../../api/http', () => ({ fetchCsrfToken: vi.fn().mockResolvedValue(undefined) }))
const { handleApiError } = vi.hoisted(() => ({ handleApiError: vi.fn() }))
vi.mock('../../utils/handleError', () => ({ handleApiError }))

const Empty = { render: () => null }

async function mountAt(url: string): Promise<{ router: Router; wrapper: ReturnType<typeof mount> }> {
  const pinia = createPinia()
  setActivePinia(pinia)
  const router = createRouter({
    history: createMemoryHistory(),
    routes: [
      { path: '/login', component: LoginView },
      { path: '/', component: Empty },
      { path: '/charts/:id', component: Empty },
    ],
  })
  await router.push(url)
  const wrapper = mount(LoginView, { global: { plugins: [router, pinia] }, attachTo: document.body })
  return { router, wrapper }
}

async function fillAndSubmit(wrapper: ReturnType<typeof mount>, username: string, password: string) {
  await wrapper.find('input[name="username"]').setValue(username)
  await wrapper.find('input[name="password"]').setValue(password)
  await wrapper.find('form').trigger('submit')
  await flushPromises()
}

beforeEach(() => {
  api.login.mockReset()
  handleApiError.mockReset()
  document.body.innerHTML = ''
})

describe('LoginView (US-02, PRD §2.1)', () => {
  it('logs in and returns to the redirect target', async () => {
    api.login.mockResolvedValue(currentUsers.EDITOR)
    const { router, wrapper } = await mountAt('/login?redirect=%2Fcharts%2F7')

    await fillAndSubmit(wrapper, ' editor ', 'Secret123')

    expect(api.login).toHaveBeenCalledWith({ username: 'editor', password: 'Secret123' })
    expect(useAuthStore().user).toEqual(currentUsers.EDITOR)
    expect(router.currentRoute.value.fullPath).toBe('/charts/7')
  })

  it.each(['//evil.com', '/\\evil.com'])('ignores the unsafe redirect %s and goes home', async (target) => {
    api.login.mockResolvedValue(currentUsers.ADMIN)
    const { router, wrapper } = await mountAt(`/login?redirect=${encodeURIComponent(target)}`)

    await fillAndSubmit(wrapper, 'admin', 'Secret123')

    expect(router.currentRoute.value.fullPath).toBe('/')
  })

  it('goes home when there is no redirect', async () => {
    api.login.mockResolvedValue(currentUsers.VIEWER)
    const { router, wrapper } = await mountAt('/login')

    await fillAndSubmit(wrapper, 'viewer', 'Secret123')

    expect(router.currentRoute.value.fullPath).toBe('/')
  })

  it('does not call the backend when a field is empty', async () => {
    const { wrapper } = await mountAt('/login')

    await fillAndSubmit(wrapper, '', '')

    expect(api.login).not.toHaveBeenCalled()
    // Element Plus shows the message after a 100 ms debounce.
    await vi.waitFor(() => {
      expect(wrapper.text()).toContain('请输入用户名')
      expect(wrapper.text()).toContain('请输入密码')
    })
  })

  it('disables the button while the request is in flight (PRD §2.12)', async () => {
    let resolve: (u: CurrentUser) => void = () => undefined
    api.login.mockReturnValue(new Promise<CurrentUser>((r) => (resolve = r)))
    const { wrapper } = await mountAt('/login')

    await fillAndSubmit(wrapper, 'admin', 'Secret123')
    const button = wrapper.find('button[type="submit"]')
    expect(button.attributes('disabled')).toBeDefined()

    await wrapper.find('form').trigger('submit')
    await flushPromises()
    expect(api.login).toHaveBeenCalledOnce()

    resolve(currentUsers.ADMIN)
    await flushPromises()
    expect(button.attributes('disabled')).toBeUndefined()
  })

  it('shows a failed login via the unified error handling and stays on the page', async () => {
    const err = new ApiError(401, { code: 'BAD_CREDENTIALS', message: '用户名或密码错误' })
    api.login.mockRejectedValue(err)
    const { router, wrapper } = await mountAt('/login?redirect=%2Fcharts%2F7')

    await fillAndSubmit(wrapper, 'admin', 'wrong')

    expect(handleApiError).toHaveBeenCalledWith(err, expect.objectContaining({ onFieldErrors: expect.any(Function) }))
    expect(router.currentRoute.value.path).toBe('/login')
    expect(useAuthStore().user).toBeNull()
  })

  it('shows backend fieldErrors under the field', async () => {
    api.login.mockRejectedValue(new ApiError(400, { code: 'VALIDATION_FAILED', message: 'x' }))
    handleApiError.mockImplementation((_e, options: { onFieldErrors: (m: Record<string, string>) => void }) =>
      options.onFieldErrors({ username: '用户名格式不对' }),
    )
    const { wrapper } = await mountAt('/login')

    await fillAndSubmit(wrapper, 'a', 'b')

    await vi.waitFor(() => expect(wrapper.text()).toContain('用户名格式不对'))
  })
})
