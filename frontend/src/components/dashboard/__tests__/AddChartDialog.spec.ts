// Unit tests for AddChartDialog.vue (PRD US-62): lists all charts (including others'),
// marks already-added charts, debounced search, emits `add`.
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { flushPromises, mount, type VueWrapper } from '@vue/test-utils'
import { chartPage } from '../../../test/fixtures/charts'
import AddChartDialog from '../AddChartDialog.vue'

const api = vi.hoisted(() => ({
  listCharts: vi.fn(),
}))
vi.mock('../../../api/endpoints/charts', () => ({
  listCharts: api.listCharts,
}))

let wrapper: VueWrapper

beforeEach(() => {
  vi.clearAllMocks()
  api.listCharts.mockResolvedValue(chartPage)
})

afterEach(() => {
  wrapper?.unmount()
  document.body.innerHTML = ''
  vi.useRealTimers()
})

describe('AddChartDialog', () => {
  it('loads charts on open, marks already-added charts, searches with debounce and emits add', async () => {
    vi.useFakeTimers()
    wrapper = mount(AddChartDialog, {
      props: {
        visible: true,
        existingChartIds: new Set([7]),
      },
      attachTo: document.body,
    })
    await flushPromises()

    expect(api.listCharts).toHaveBeenCalledTimes(1)
    expect(wrapper.findAll('[data-test="already-added-tag"]')).toHaveLength(1)
    expect(wrapper.get('[data-test="add-chart-btn-7"]').text()).toBe('已添加')
    expect(wrapper.get('[data-test="add-chart-btn-8"]').text()).toBe('添加')

    await wrapper.get('[data-test="add-chart-btn-8"]').trigger('click')
    expect(wrapper.emitted('add')?.[0]?.[0]).toEqual(chartPage.items[0])

    // Search is debounced by 300ms
    await wrapper.get('[data-test="add-chart-search"]').setValue('销售')
    expect(api.listCharts).toHaveBeenCalledTimes(1)
    await vi.advanceTimersByTimeAsync(300)
    await flushPromises()
    expect(api.listCharts).toHaveBeenCalledTimes(2)
    expect(api.listCharts).toHaveBeenLastCalledWith(
      { page: 1, size: 10, sort: 'updatedAt,desc', q: '销售' },
      expect.any(AbortSignal),
    )
  })
})
