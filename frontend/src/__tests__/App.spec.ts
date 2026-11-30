import { describe, expect, it } from 'vitest'
import { flushPromises, mount } from '@vue/test-utils'
import { createPinia } from 'pinia'
import { createMemoryHistory, createRouter } from 'vue-router'
import { ApiError } from '../api/errors'
import { handleApiError } from '../utils/handleError'
import App from '../App.vue'

async function mountApp() {
  const router = createRouter({
    history: createMemoryHistory(),
    routes: [{ path: '/', component: { template: '<p>home</p>' } }],
  })
  await router.push('/')
  return mount(App, { global: { plugins: [router, createPinia()] }, attachTo: document.body })
}

describe('App', () => {
  it('renders the current route', async () => {
    const wrapper = await mountApp()
    expect(wrapper.text()).toBe('home')
    wrapper.unmount()
  })

  it('opens the conflict dialog for a VERSION_CONFLICT handled anywhere (PRD §2.7)', async () => {
    const wrapper = await mountApp()

    handleApiError(new ApiError(409, { code: 'VERSION_CONFLICT', message: 'x', details: { currentVersion: 4 } }))
    await flushPromises()

    expect(document.body.textContent).toContain('该内容已被其他人修改')
    expect(document.body.textContent).toContain('重新加载（放弃我的修改）')
    wrapper.unmount()
  })
})
