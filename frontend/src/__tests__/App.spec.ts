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

  it('opens the references dialog for RESOURCE_IN_USE handled anywhere (US-72, 架构 §3.3)', async () => {
    const wrapper = await mountApp()

    handleApiError(
      new ApiError(409, {
        code: 'RESOURCE_IN_USE',
        message: '资源正在使用中',
        details: {
          total: 1,
          references: [{ type: 'CHART', id: 7, name: '各区域销售额', ownerId: 2, ownerName: '编辑者', accessible: true }],
        },
      }),
    )
    await flushPromises()

    expect(document.body.textContent).toContain('无法删除')
    expect(document.body.textContent).toContain('各区域销售额')
    wrapper.unmount()
  })
})
