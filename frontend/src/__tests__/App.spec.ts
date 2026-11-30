import { describe, expect, it } from 'vitest'
import { mount } from '@vue/test-utils'
import App from '../App.vue'

describe('App', () => {
  it('renders the title', () => {
    const wrapper = mount(App, { global: { stubs: ['router-view'] } })
    expect(wrapper.text()).toContain('BI')
  })
})
