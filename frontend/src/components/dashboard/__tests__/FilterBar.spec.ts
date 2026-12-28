// Unit tests for FilterBar.vue (PRD US-63, US-35): remote candidate search, truncated hint,
// single/multi SELECT, DATE_RANGE validation, reset to defaultValues, stale filter 404.
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { flushPromises, mount, type VueWrapper } from '@vue/test-utils'
import { ElDatePicker, ElSelect } from 'element-plus'
import { ApiError } from '../../../api/errors'
import {
  orderDateFilter,
  regionFilter,
  regionFilterValues,
  truncatedFilterValues,
} from '../../../test/fixtures/dashboards'
import FilterBar from '../FilterBar.vue'
import { initialFilterValueMap } from '../filters'

const api = vi.hoisted(() => ({
  listDashboardFilterValues: vi.fn(),
}))
vi.mock('../../../api/endpoints/dashboards', () => ({
  listDashboardFilterValues: api.listDashboardFilterValues,
}))

let wrapper: VueWrapper

beforeEach(() => {
  vi.clearAllMocks()
  api.listDashboardFilterValues.mockResolvedValue(regionFilterValues)
})

afterEach(() => {
  wrapper?.unmount()
  document.body.innerHTML = ''
  vi.useRealTimers()
})

describe('FilterBar', () => {
  it('loads remote candidates when dropdown opens, supports debounced search and shows truncated notice', async () => {
    vi.useFakeTimers()
    api.listDashboardFilterValues.mockResolvedValueOnce(truncatedFilterValues)

    wrapper = mount(FilterBar, {
      props: {
        dashboardId: 10,
        filters: [regionFilter],
        modelValue: new Map([['f_region', []]]),
      },
      attachTo: document.body,
    })

    const select = wrapper.findComponent(ElSelect)
    select.vm.$emit('visible-change', true)
    await flushPromises()

    expect(api.listDashboardFilterValues).toHaveBeenCalledTimes(1)
    expect(api.listDashboardFilterValues).toHaveBeenCalledWith(10, 'f_region', {}, expect.any(AbortSignal))
    expect(wrapper.find('[data-test="filter-truncated-f_region"]').exists()).toBe(true)

    // Remote search is debounced by 250ms.
    const remoteMethod = select.props('remoteMethod') as (q: string) => void
    remoteMethod('华东')
    expect(api.listDashboardFilterValues).toHaveBeenCalledTimes(1)
    await vi.advanceTimersByTimeAsync(250)
    await flushPromises()

    expect(api.listDashboardFilterValues).toHaveBeenCalledTimes(2)
    expect(api.listDashboardFilterValues).toHaveBeenLastCalledWith(
      10,
      'f_region',
      { q: '华东' },
      expect.any(AbortSignal),
    )
  })

  it('emits updated values and changed filterId on select and date range changes, and rejects start > end', async () => {
    wrapper = mount(FilterBar, {
      props: {
        dashboardId: 10,
        filters: [regionFilter, orderDateFilter],
        modelValue: initialFilterValueMap([regionFilter, orderDateFilter]),
      },
      attachTo: document.body,
    })

    // Select multi values
    wrapper.findComponent(ElSelect).vm.$emit('update:modelValue', ['华东', '华北'])
    await flushPromises()
    expect(wrapper.emitted('update:modelValue')?.[0]?.[0]).toEqual(new Map([
      ['f_region', ['华东', '华北']],
      ['f_order_date', ['2026-01-01', '2026-12-31']],
    ]))
    expect(wrapper.emitted('change')?.[0]?.[0]).toEqual(['f_region'])

    // Setting start=2026-12-31 with end=2026-12-31 is valid (emits 2nd change),
    // then setting end=2026-01-01 makes start > end, showing inline error without emitting a 3rd change.
    const datePickers = wrapper.findAllComponents(ElDatePicker)
    datePickers[0].vm.$emit('update:modelValue', '2026-12-31')
    datePickers[1].vm.$emit('update:modelValue', '2026-01-01')
    await flushPromises()
    expect(wrapper.find('[data-test="filter-date-error-f_order_date"]').text()).toContain('开始日期不能晚于结束日期')
    expect(wrapper.emitted('change')).toHaveLength(2)

    // Valid date range clears error and emits updated range
    datePickers[1].vm.$emit('update:modelValue', '2026-12-31')
    await flushPromises()
    expect(wrapper.find('[data-test="filter-date-error-f_order_date"]').exists()).toBe(false)
    expect(wrapper.emitted('change')?.[2]?.[0]).toEqual(['f_order_date'])
  })

  it('emits an empty string as a SELECT value and undefined as clear', async () => {
    const filter = { ...regionFilter, multiple: false }
    wrapper = mount(FilterBar, {
      props: { dashboardId: 10, filters: [filter], modelValue: new Map([['f_region', []]]) },
      attachTo: document.body,
    })
    const select = wrapper.getComponent(ElSelect)
    expect(select.props('emptyValues')).toEqual([null, undefined])
    select.vm.$emit('update:modelValue', '')
    await flushPromises()
    expect(wrapper.emitted('update:modelValue')?.[0]?.[0]).toEqual(new Map([['f_region', ['']]]))

    await wrapper.setProps({ modelValue: new Map([['f_region', ['']]]) })
    expect(select.text()).toContain('（空字符串）')
    await select.trigger('mouseenter')
    await wrapper.get('.el-select__clear').trigger('click')
    await flushPromises()
    expect(wrapper.emitted('update:modelValue')?.[1]?.[0]).toEqual(new Map([['f_region', []]]))
  })

  it('reset button restores each filter defaultValues and emits only changed filterIds', async () => {
    wrapper = mount(FilterBar, {
      props: {
        dashboardId: 10,
        filters: [regionFilter, orderDateFilter],
        modelValue: new Map([
          ['f_region', ['华东']],
          ['f_order_date', ['2026-01-01', '2026-12-31']],
        ]),
      },
      attachTo: document.body,
    })

    const resetBtn = wrapper.get('[data-test="filter-bar-reset"]')
    expect(resetBtn.attributes('disabled')).toBeUndefined()
    await resetBtn.trigger('click')
    await flushPromises()

    expect(wrapper.emitted('update:modelValue')?.[0]?.[0]).toEqual(initialFilterValueMap([regionFilter, orderDateFilter]))
    expect(wrapper.emitted('change')?.[0]?.[0]).toEqual(['f_region'])
  })

  it('lets the user reset an invalid date draft even if query values still match defaults', async () => {
    wrapper = mount(FilterBar, {
      props: {
        dashboardId: 10,
        filters: [orderDateFilter],
        modelValue: initialFilterValueMap([orderDateFilter]),
      },
      attachTo: document.body,
    })

    const [start, end] = wrapper.findAllComponents(ElDatePicker)
    end.vm.$emit('update:modelValue', '2025-01-01')
    await flushPromises()
    const reset = wrapper.get('[data-test="filter-bar-reset"]')
    expect(wrapper.get('[data-test="filter-date-error-f_order_date"]').text()).toContain('开始日期不能晚于结束日期')
    expect(reset.attributes('disabled')).toBeUndefined()
    await reset.trigger('click')
    await flushPromises()

    expect(wrapper.find('[data-test="filter-date-error-f_order_date"]').exists()).toBe(false)
    expect(start.props('modelValue')).toBe('2026-01-01')
    expect(end.props('modelValue')).toBe('2026-12-31')
    expect(wrapper.emitted('change')).toBeUndefined()
  })

  it('emits stale-filter when listDashboardFilterValues returns 404 DASHBOARD_FILTER', async () => {
    api.listDashboardFilterValues.mockRejectedValueOnce(
      new ApiError(404, {
        code: 'NOT_FOUND',
        message: '筛选器不存在',
        details: { resourceType: 'DASHBOARD_FILTER' },
      }),
    )

    wrapper = mount(FilterBar, {
      props: {
        dashboardId: 10,
        filters: [regionFilter],
        modelValue: new Map([['f_region', []]]),
      },
      attachTo: document.body,
    })

    wrapper.findComponent(ElSelect).vm.$emit('visible-change', true)
    await flushPromises()
    expect(wrapper.emitted('stale-filter')?.[0]).toEqual(['f_region'])
  })

  it('keeps candidates and date errors separate for saved IDs that match object property names', async () => {
    const region = { ...regionFilter, id: 'constructor', defaultValues: ['华北'] }
    const date = { ...orderDateFilter, id: 'toString' }
    const filters = [region, date]
    wrapper = mount(FilterBar, {
      props: { dashboardId: 10, filters, modelValue: initialFilterValueMap(filters) },
      attachTo: document.body,
    })

    const select = wrapper.getComponent(ElSelect)
    expect(select.props('modelValue')).toEqual(['华北'])
    select.vm.$emit('visible-change', true)
    await flushPromises()
    expect(api.listDashboardFilterValues).toHaveBeenCalledWith(10, region.id, {}, expect.any(AbortSignal))
    expect(select.findAllComponents({ name: 'ElOption' }).map((option) => option.props('value'))).toContain('华东')

    const [start, end] = wrapper.findAllComponents(ElDatePicker)
    expect(start.props('modelValue')).toBe('2026-01-01')
    end.vm.$emit('update:modelValue', '2025-12-31')
    await flushPromises()
    expect(wrapper.get('[data-test="filter-date-error-toString"]').text()).toBe('开始日期不能晚于结束日期')
    expect(wrapper.find('[data-test="filter-error-constructor"]').exists()).toBe(false)
    await wrapper.get('[data-test="filter-bar-reset"]').trigger('click')
    await flushPromises()
    expect(wrapper.find('[data-test="filter-date-error-toString"]').exists()).toBe(false)
    expect(wrapper.emitted('update:modelValue')?.[0]?.[0]).toEqual(initialFilterValueMap(filters))
  })

  it('refreshes remote candidates when a saved filter ID is rebound to a different field', async () => {
    wrapper = mount(FilterBar, {
      props: {
        dashboardId: 10,
        filters: [regionFilter],
        modelValue: new Map([['f_region', []]]),
      },
      attachTo: document.body,
    })

    const select = wrapper.findComponent(ElSelect)
    select.vm.$emit('visible-change', true)
    await flushPromises()
    expect(api.listDashboardFilterValues).toHaveBeenCalledTimes(1)

    api.listDashboardFilterValues.mockResolvedValueOnce({ values: ['线上'], truncated: false })
    await wrapper.setProps({ filters: [{ ...regionFilter, fieldId: 103 }] })
    select.vm.$emit('visible-change', true)
    await flushPromises()

    expect(api.listDashboardFilterValues).toHaveBeenCalledTimes(2)
    expect(api.listDashboardFilterValues).toHaveBeenLastCalledWith(10, 'f_region', {}, expect.any(AbortSignal))
  })

  describe('candidate loading errors (#416)', () => {
    const mountRegion = () => {
      wrapper = mount(FilterBar, {
        props: { dashboardId: 10, filters: [regionFilter], modelValue: new Map([['f_region', []]]) },
        attachTo: document.body,
      })
      return wrapper.findComponent(ElSelect)
    }
    const queryFailed = () =>
      new ApiError(502, {
        code: 'QUERY_FAILED',
        message: 'SQL 数据集查询失败（数据库错误码 22P02），请联系管理员处理',
        requestId: 'req-416-bar',
        details: { dbCode: '22P02' },
      })

    it('shows the backend message with its error code and a copyable request ID, and clears them on retry', async () => {
      api.listDashboardFilterValues.mockRejectedValueOnce(queryFailed())
      const select = mountRegion()
      select.vm.$emit('visible-change', true)
      await flushPromises()

      const error = wrapper.get('[data-test="filter-error-f_region"]')
      expect(error.text()).toContain('候选值加载失败：SQL 数据集查询失败（数据库错误码 22P02），请联系管理员处理')
      expect(error.get('[data-testid="request-id"]').text()).toBe('req-416-bar')
      expect(error.find('[data-testid="copy-request-id"]').exists()).toBe(true)

      select.vm.$emit('visible-change', true)
      await flushPromises()
      expect(wrapper.find('[data-test="filter-error-f_region"]').exists()).toBe(false)
    })

    it('shows a failed search even when the previous candidates were truncated', async () => {
      vi.useFakeTimers()
      api.listDashboardFilterValues.mockResolvedValueOnce(truncatedFilterValues)
      const select = mountRegion()
      select.vm.$emit('visible-change', true)
      await flushPromises()
      expect(wrapper.find('[data-test="filter-truncated-f_region"]').exists()).toBe(true)

      api.listDashboardFilterValues.mockRejectedValueOnce(queryFailed())
      ;(select.props('remoteMethod') as (q: string) => void)('华')
      await vi.advanceTimersByTimeAsync(250)
      await flushPromises()
      expect(wrapper.get('[data-test="filter-error-f_region"]').text()).toContain('req-416-bar')
      expect(wrapper.find('[data-test="filter-truncated-f_region"]').exists()).toBe(false)
    })
  })
})

describe('FilterBar: no values for want of a visible chart (#644, US-98)', () => {
  it.each([
    ['RESOURCE_NOT_VISIBLE', [[]]],
    ['QUERY_FAILED', undefined],
  ] as const)('%s: says so in place, and tells the page only what it can act on', async (code, emitted) => {
    api.listDashboardFilterValues.mockRejectedValue(new ApiError(403, { code, message: '后端说明' }))
    wrapper = mount(FilterBar, {
      props: { dashboardId: 10, filters: [regionFilter], modelValue: initialFilterValueMap([regionFilter]) },
      attachTo: document.body,
    })
    wrapper.findComponent(ElSelect).vm.$emit('visible-change', true)
    await flushPromises()
    expect(wrapper.text()).toContain('候选值加载失败：后端说明')
    expect(wrapper.emitted('not-visible')).toEqual(emitted)
  })
})
