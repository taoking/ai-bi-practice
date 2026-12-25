import { beforeEach, describe, expect, it, vi } from 'vitest'
import { flushPromises, mount } from '@vue/test-utils'
import { createPinia, setActivePinia } from 'pinia'
import { createMemoryHistory, createRouter } from 'vue-router'
import { backendUnavailable } from '../../api/errors'
import type { Role } from '../../api/types'
import { useAuthStore } from '../../stores/auth'
import { currentUsers } from '../../test/fixtures/users'
import AppLayout from '../AppLayout.vue'

const api = vi.hoisted(() => ({ login: vi.fn(), logout: vi.fn(), getCurrentUser: vi.fn() }))
vi.mock('../../api/endpoints/auth', () => api)
vi.mock('../../api/http', () => ({ fetchCsrfToken: vi.fn().mockResolvedValue(undefined) }))
const { handleApiError } = vi.hoisted(() => ({ handleApiError: vi.fn() }))
vi.mock('../../utils/handleError', () => ({ handleApiError }))

const Page = { template: '<p data-test="page">page</p>' }

async function mountLayout(role: Role | null, path = '/charts/7') {
  const pinia = createPinia()
  setActivePinia(pinia)
  const auth = useAuthStore()
  auth.user = role ? { ...currentUsers[role] } : null
  auth.loaded = true
  const router = createRouter({
    history: createMemoryHistory(),
    routes: [
      { path: '/login', component: Page },
      { path: '/', component: AppLayout, children: [{ path: ':pathMatch(.*)*', component: Page }] },
    ],
  })
  await router.push(path)
  const wrapper = mount({ template: '<router-view />' }, { global: { plugins: [router, pinia] } })
  await flushPromises()
  return { wrapper, router, auth }
}

beforeEach(() => {
  api.logout.mockReset()
  handleApiError.mockReset()
})

describe('AppLayout (US-87, US-02, US-06)', () => {
  it('shows display name and role in the top bar, and the page in the content area', async () => {
    const { wrapper } = await mountLayout('EDITOR')
    expect(wrapper.get('[data-test="display-name"]').text()).toBe('编辑者')
    expect(wrapper.get('[data-test="role"]').text()).toBe('编辑者')
    expect(wrapper.find('[data-test="page"]').exists()).toBe(true)
  })

  it.each([
    ['ADMIN', '管理员', ['数据源', '数据集', '图表', '仪表盘', '报表', '用户管理', '审计日志']],
    ['EDITOR', '编辑者', ['数据集', '图表', '仪表盘', '报表']],
    ['VIEWER', '查看者', ['图表', '仪表盘', '报表']],
  ] as const)('%s: role label %s, menu %j', async (role, label, items) => {
    const { wrapper } = await mountLayout(role)
    expect(wrapper.get('[data-test="role"]').text()).toBe(label)
    const menu = wrapper.get('[data-test="menu"]')
    expect(menu.findAll('li').map((li) => li.text())).toEqual(items)
  })

  it('highlights the section of the current page', async () => {
    const { wrapper } = await mountLayout('ADMIN', '/charts/7/edit')
    expect(wrapper.get('[data-test="menu"] li.is-active').text()).toBe('图表')
  })

  it('without a user (public 403 / 404): no menu, a login link instead of the user', async () => {
    const { wrapper } = await mountLayout(null, '/nowhere')
    expect(wrapper.find('[data-test="menu"]').exists()).toBe(false)
    expect(wrapper.find('[data-test="display-name"]').exists()).toBe(false)
    expect(wrapper.find('[data-test="login-link"]').exists()).toBe(true)
  })

  it('logout ends the session and goes to /login (US-03)', async () => {
    api.logout.mockResolvedValue(undefined)
    const { wrapper, router, auth } = await mountLayout('ADMIN')

    await wrapper.get('[data-test="logout"]').trigger('click')
    await flushPromises()

    expect(api.logout).toHaveBeenCalledOnce()
    expect(auth.user).toBeNull()
    expect(router.currentRoute.value.fullPath).toBe('/login')
  })

  it('a failed logout is shown and the user stays', async () => {
    api.logout.mockRejectedValue(backendUnavailable())
    const { wrapper, router, auth } = await mountLayout('ADMIN')

    await wrapper.get('[data-test="logout"]').trigger('click')
    await flushPromises()

    expect(handleApiError).toHaveBeenCalledOnce()
    expect(auth.user).not.toBeNull()
    expect(router.currentRoute.value.fullPath).toBe('/charts/7')
  })
})
