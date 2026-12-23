// US-25: the shared "结果已截断" notice.
import { describe, expect, it } from 'vitest'
import { mount } from '@vue/test-utils'
import TruncatedNotice from '../TruncatedNotice.vue'

describe('TruncatedNotice (US-25)', () => {
  it('says how many rows are shown', () => {
    const w = mount(TruncatedNotice, { props: { rows: 100 } })
    expect(w.get('[data-testid="truncated-notice"]').text()).toBe('结果已截断，只显示前 100 行')
    expect(w.attributes('role')).toBe('status')
  })

  it('follows the row count', async () => {
    const w = mount(TruncatedNotice, { props: { rows: 1000 } })
    await w.setProps({ rows: 50 })
    expect(w.text()).toBe('结果已截断，只显示前 50 行')
  })

  it('shows the text it is given instead', () => {
    const w = mount(TruncatedNotice, { props: { rows: 50, text: '只显示前 50 个组合' } })
    expect(w.text()).toBe('只显示前 50 个组合')
  })
})
