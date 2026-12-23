// Unit tests for FilterConfigDialog.vue (PRD US-63): max 10 filters, valid unique IDs,
// BOOLEAN forced single-select, DATE_RANGE switching, chart scope (`excludedChartIds`), validation.
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { flushPromises, mount, type VueWrapper } from '@vue/test-utils'
import { ElDatePicker, ElSelect, ElSwitch } from 'element-plus'
import { ApiError } from '../../../api/errors'
import type { DashboardFilter } from '../../../api/types'
import { datasetPage, ordersDataset } from '../../../test/fixtures/datasets'
import { regionFilter, regionFilterValues, salesDashboard } from '../../../test/fixtures/dashboards'
import { FILTER_ID_PATTERN } from '../filters'
import FilterConfigDialog from '../FilterConfigDialog.vue'

const api = vi.hoisted(() => ({
  listDatasets: vi.fn(),
  getDataset: vi.fn(),
  listDatasetFieldValues: vi.fn(),
}))
vi.mock('../../../api/endpoints/datasets', () => ({
  listDatasets: api.listDatasets,
  getDataset: api.getDataset,
  listDatasetFieldValues: api.listDatasetFieldValues,
}))

let wrapper: VueWrapper

beforeEach(() => {
  vi.clearAllMocks()
  api.listDatasets.mockResolvedValue(datasetPage)
  api.getDataset.mockResolvedValue(ordersDataset)
  api.listDatasetFieldValues.mockResolvedValue(regionFilterValues)
})

afterEach(() => {
  wrapper?.unmount()
  document.body.innerHTML = ''
  vi.useRealTimers()
})

function mountDialog(filters: DashboardFilter[] = []) {
  wrapper = mount(FilterConfigDialog, {
    props: {
      visible: true,
      filters,
      charts: salesDashboard.charts,
      layoutChartIds: new Set(salesDashboard.layout.map((i) => i.chartId)),
    },
    attachTo: document.body,
  })
  return flushPromises()
}

describe('FilterConfigDialog', () => {
  it('adds a filter with a valid unique ID and saves pruned configuration', async () => {
    await mountDialog([])
    await wrapper.get('[data-test="add-filter"]').trigger('click')
    await flushPromises()

    await wrapper.get('[data-test="filter-name-input"]').setValue('区域筛选')
    await wrapper.get('[data-test="filter-config-confirm"]').trigger('click')
    await flushPromises()

    const saved = wrapper.emitted('save')?.[0]?.[0] as DashboardFilter[]
    expect(saved).toHaveLength(1)
    expect(saved[0].id).toMatch(FILTER_ID_PATTERN)
    expect(saved[0].name).toBe('区域筛选')
    expect(saved[0].datasetId).toBe(1)
    expect(saved[0].type).toBe('SELECT')
    expect(saved[0].excludedChartIds).toEqual([])
  })

  it('saves STRING defaults including an empty string and significant spaces', async () => {
    await mountDialog([{ ...regionFilter, multiple: true }])
    const defaultSelect = wrapper.findAllComponents(ElSelect)
      .find((select) => select.attributes('data-test') === 'filter-default-select')!
    defaultSelect.vm.$emit('update:modelValue', [' 华东 ', ''])
    await flushPromises()
    await wrapper.get('[data-test="filter-config-confirm"]').trigger('click')

    const saved = wrapper.emitted('save')?.[0]?.[0] as DashboardFilter[]
    expect(saved[0].defaultValues).toEqual([' 华东 ', ''])
  })

  it('retries loading the same dataset after the dialog closes during its fetch', async () => {
    let finishFirstRequest!: (dataset: typeof ordersDataset) => void
    api.getDataset.mockReturnValueOnce(new Promise((resolve) => { finishFirstRequest = resolve }))
    await mountDialog([regionFilter])
    const firstSignal = api.getDataset.mock.calls.find(([id]) => id === regionFilter.datasetId)![1] as AbortSignal

    await wrapper.setProps({ visible: false })
    expect(firstSignal.aborted).toBe(true)
    await wrapper.setProps({ visible: true })
    await flushPromises()

    expect(api.getDataset.mock.calls.filter(([id]) => id === regionFilter.datasetId)).toHaveLength(2)
    const fieldSelect = wrapper.findAllComponents(ElSelect)
      .find((select) => select.attributes('data-test') === 'filter-field-select')!
    expect(fieldSelect.props('disabled')).toBe(false)
    finishFirstRequest(ordersDataset)
    await flushPromises()
  })

  it('enforces max 10 filters and disables add button at limit', async () => {
    const tenFilters: DashboardFilter[] = Array.from({ length: 10 }, (_, idx) => ({
      ...regionFilter,
      id: `f_${idx}`,
      name: `筛选 ${idx + 1}`,
    }))
    await mountDialog(tenFilters)
    const addBtn = wrapper.get('[data-test="add-filter"]')
    expect(addBtn.attributes('disabled')).toBeDefined()
    expect(wrapper.find('[data-test="filter-limit-hint"]').exists()).toBe(true)
  })

  it('forces BOOLEAN field to single-select (disables multi-select switch and shows hint)', async () => {
    // Field 106 in ordersDataset is BOOLEAN (`is_vip`)
    await mountDialog([{ ...regionFilter, multiple: true }])
    const fieldSelect = wrapper
      .findAllComponents(ElSelect)
      .find((s) => s.attributes('data-test') === 'filter-field-select')!
    fieldSelect.vm.$emit('update:modelValue', 106)
    await flushPromises()

    expect(wrapper.find('[data-test="boolean-single-hint"]').text()).toContain('布尔字段不支持多选')
    const multiSwitch = wrapper.findComponent(ElSwitch)
    expect(multiSwitch.props('disabled')).toBe(true)
    expect(multiSwitch.props('modelValue')).toBe(false)

    await wrapper.get('[data-test="filter-config-confirm"]').trigger('click')
    await flushPromises()
    const saved = wrapper.emitted('save')?.[0]?.[0] as DashboardFilter[]
    expect(saved[0].fieldId).toBe(106)
    expect(saved[0].type).toBe('SELECT')
    expect(saved[0].multiple).toBe(false)
  })

  it('switches to DATE_RANGE when selecting a DATE/DATETIME field and validates scope checkboxes', async () => {
    // Field 102 in ordersDataset is DATE (`order_date`); charts 7 and 8 use dataset 1, chart 9 uses dataset 2
    await mountDialog([{ ...regionFilter }])
    expect(wrapper.find('[data-test="filter-scope-chart-7"]').exists()).toBe(true)
    expect(wrapper.find('[data-test="filter-scope-chart-8"]').exists()).toBe(true)
    expect(wrapper.find('[data-test="filter-scope-chart-9"]').exists()).toBe(false)

    // Uncheck chart 8 so it goes into excludedChartIds
    await wrapper.get('[data-test="filter-scope-chart-8"] input').setValue(false)
    await flushPromises()

    // Switch field to DATE (102)
    const fieldSelect = wrapper
      .findAllComponents(ElSelect)
      .find((s) => s.attributes('data-test') === 'filter-field-select')!
    fieldSelect.vm.$emit('update:modelValue', 102)
    await flushPromises()

    expect(wrapper.find('[data-test="filter-multiple-switch"]').exists()).toBe(false)
    expect(wrapper.findAllComponents(ElDatePicker)).toHaveLength(2)

    await wrapper.get('[data-test="filter-config-confirm"]').trigger('click')
    await flushPromises()
    const saved = wrapper.emitted('save')?.[0]?.[0] as DashboardFilter[]
    expect(saved[0].type).toBe('DATE_RANGE')
    expect(saved[0].multiple).toBe(false)
    expect(saved[0].excludedChartIds).toEqual([8])
  })

  it('keeps validation errors on the corresponding saved filter ID', async () => {
    await mountDialog([regionFilter, { ...regionFilter, id: 'toString', name: '   ' }])
    await wrapper.get('[data-test="filter-config-confirm"]').trigger('click')
    await flushPromises()

    expect(wrapper.emitted('save')).toBeUndefined()
    expect(wrapper.get('[data-test="filter-validation-errors"]').text()).toContain('请输入名称')
    expect(wrapper.get('[data-test="filter-list-item-toString"]').classes()).toContain('filter-config__item--error')
    expect(wrapper.get('[data-test="filter-list-item-f_region"]').classes()).not.toContain('filter-config__item--error')

    await wrapper.get('[data-test="filter-name-input"]').setValue('渠道')
    await wrapper.get('[data-test="filter-config-confirm"]').trigger('click')
    expect(wrapper.emitted('save')?.[0]?.[0]).toEqual(expect.arrayContaining([
      expect.objectContaining({ id: 'toString', name: '渠道' }),
    ]))
  })

  describe('default value candidate errors (#416)', () => {
    const openDefaultSelect = async () => {
      wrapper.findAllComponents(ElSelect)
        .find((select) => select.attributes('data-test') === 'filter-default-select')!
        .vm.$emit('visible-change', true)
      await flushPromises()
    }
    const queryFailed = () =>
      new ApiError(502, {
        code: 'QUERY_FAILED',
        message: 'SQL 数据集查询失败（数据库错误码 22P02），请联系管理员处理',
        requestId: 'req-416-default',
      })
    const failOnce = () => api.listDatasetFieldValues.mockRejectedValueOnce(queryFailed())

    it('shows the error code and request ID, and clears them when a retry succeeds', async () => {
      failOnce()
      await mountDialog([regionFilter])
      await openDefaultSelect()

      const error = wrapper.get('[data-test="filter-default-error"]')
      expect(error.text()).toContain('候选值加载失败：SQL 数据集查询失败（数据库错误码 22P02），请联系管理员处理')
      expect(error.get('[data-testid="request-id"]').text()).toBe('req-416-default')
      expect(error.text()).toContain('可直接输入后回车添加')

      await openDefaultSelect()
      expect(wrapper.find('[data-test="filter-default-error"]').exists()).toBe(false)
    })

    it('does not carry the error over to another filter', async () => {
      const other = { ...regionFilter, id: 'f_other', name: '渠道' }
      failOnce()
      await mountDialog([regionFilter, other])
      await openDefaultSelect()
      await wrapper.get('[data-test="filter-list-item-f_other"]').trigger('click')
      expect(wrapper.find('[data-test="filter-default-error"]').exists()).toBe(false)
    })

    it('does not carry the error over when a failed validation switches to another filter', async () => {
      failOnce()
      await mountDialog([regionFilter, { ...regionFilter, id: 'f_other', name: '   ' }])
      await openDefaultSelect()
      expect(wrapper.find('[data-test="filter-default-error"]').exists()).toBe(true)
      await wrapper.get('[data-test="filter-config-confirm"]').trigger('click')
      await flushPromises()
      expect(wrapper.get('[data-test="filter-validation-errors"]').text()).toContain('请输入名称')
      expect(wrapper.find('[data-test="filter-default-error"]').exists()).toBe(false)
    })

    it('shows a failed search even when the previous candidates were truncated', async () => {
      api.listDatasetFieldValues.mockResolvedValueOnce({ values: ['华东'], truncated: true })
      await mountDialog([regionFilter])
      await openDefaultSelect()
      expect(wrapper.text()).toContain('候选值过多')

      vi.useFakeTimers()
      failOnce()
      const select = wrapper.findAllComponents(ElSelect)
        .find((item) => item.attributes('data-test') === 'filter-default-select')!
      ;(select.props('remoteMethod') as (q: string) => void)('华')
      await vi.advanceTimersByTimeAsync(250)
      await flushPromises()

      expect(wrapper.get('[data-test="filter-default-error"]').text()).toContain('req-416-default')
      expect(wrapper.text()).not.toContain('候选值过多')
    })

    it.each([
      ['clicking another filter', '渠道', '[data-test="filter-list-item-f_other"]'],
      ['a failed validation', '   ', '[data-test="filter-config-confirm"]'],
    ])('ignores a failure that arrives after switching by %s', async (_how, otherName, trigger) => {
      let failLate!: (e: ApiError) => void
      api.listDatasetFieldValues.mockReturnValueOnce(new Promise((_resolve, reject) => { failLate = reject }))
      await mountDialog([regionFilter, { ...regionFilter, id: 'f_other', name: otherName }])
      await openDefaultSelect()
      expect(api.listDatasetFieldValues).toHaveBeenCalledOnce()

      await wrapper.get(trigger).trigger('click')
      expect(wrapper.get('[data-test="filter-list-item-f_other"]').classes()).toContain('filter-config__item--active')
      failLate(queryFailed())
      await flushPromises()
      expect(wrapper.find('[data-test="filter-default-error"]').exists()).toBe(false)
    })
  })
})
