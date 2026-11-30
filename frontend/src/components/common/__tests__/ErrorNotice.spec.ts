import { afterEach, describe, expect, it, vi } from 'vitest'
import { flushPromises, mount } from '@vue/test-utils'
import ErrorNotice from '../ErrorNotice.vue'

function stubClipboard(writeText: (text: string) => Promise<void>) {
  const spy = vi.fn(writeText)
  vi.stubGlobal('navigator', { ...navigator, clipboard: { writeText: spy } })
  return spy
}

afterEach(() => {
  vi.unstubAllGlobals()
})

describe('ErrorNotice', () => {
  it('shows the message and the request ID', () => {
    const wrapper = mount(ErrorNotice, { props: { message: '名称已存在', requestId: 'abc-123' } })
    expect(wrapper.text()).toContain('名称已存在')
    expect(wrapper.get('[data-testid="request-id"]').text()).toBe('abc-123')
  })

  it('hides the request ID row when there is none', () => {
    const wrapper = mount(ErrorNotice, { props: { message: '无法连接服务器' } })
    expect(wrapper.find('[data-testid="request-id"]').exists()).toBe(false)
    expect(wrapper.find('[data-testid="copy-request-id"]').exists()).toBe(false)
  })

  it('copies the request ID and confirms', async () => {
    const writeText = stubClipboard(() => Promise.resolve())
    const wrapper = mount(ErrorNotice, { props: { message: 'm', requestId: 'abc-123' } })

    await wrapper.get('[data-testid="copy-request-id"]').trigger('click')
    await flushPromises()

    expect(writeText).toHaveBeenCalledWith('abc-123')
    expect(wrapper.get('[data-testid="copy-request-id"]').text()).toBe('已复制')
  })

  it('tells the user when copying fails', async () => {
    stubClipboard(() => Promise.reject(new Error('denied')))
    const wrapper = mount(ErrorNotice, { props: { message: 'm', requestId: 'abc-123' } })

    await wrapper.get('[data-testid="copy-request-id"]').trigger('click')
    await flushPromises()

    expect(wrapper.get('[data-testid="copy-request-id"]').text()).toContain('复制失败')
  })
})
