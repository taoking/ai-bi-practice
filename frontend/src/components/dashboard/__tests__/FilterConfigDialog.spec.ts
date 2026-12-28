// Unit tests for FilterConfigDialog.vue (PRD US-63): max 10 filters, valid unique IDs,
// BOOLEAN forced single-select, DATE_RANGE switching, chart scope (`excludedChartIds`), validation.
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { flushPromises, mount, type VueWrapper } from '@vue/test-utils'
import { createPinia, setActivePinia } from 'pinia'
import { ElDatePicker, ElSelect, ElSwitch } from 'element-plus'
import { ApiError } from '../../../api/errors'
import type { DashboardFilter, Role } from '../../../api/types'
import { PICKER_LOAD_FAILED } from '../../../composables/usePickerState'
import { useAuthStore } from '../../../stores/auth'
import { datasetPage, ordersDataset } from '../../../test/fixtures/datasets'
import { orderDateFilter, regionFilter, regionFilterValues, salesDashboard } from '../../../test/fixtures/dashboards'
import { currentUsers } from '../../../test/fixtures/users'
import { GRANTED_ONLY_NOTICE, NOT_GRANTED_NOTICE } from '../../../utils/datasourceAccess'
import { FILTER_ID_PATTERN } from '../filters'
import FilterConfigDialog from '../FilterConfigDialog.vue'

const api = vi.hoisted(() => ({
  listDatasets: vi.fn(),
  getDataset: vi.fn(),
  listDatasetFieldValues: vi.fn(),
}))
const handleApiError = vi.hoisted(() => vi.fn())
vi.mock('../../../utils/handleError', () => ({ handleApiError }))
vi.mock('../../../api/endpoints/datasets', () => ({
  listDatasets: api.listDatasets,
  getDataset: api.getDataset,
  listDatasetFieldValues: api.listDatasetFieldValues,
}))

let wrapper: VueWrapper

function setRole(role: Role): void {
  const auth = useAuthStore()
  auth.user = { ...currentUsers[role] }
  auth.loaded = true
}

beforeEach(() => {
  setActivePinia(createPinia())
  setRole('EDITOR')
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

  describe('no dataset to pick (#522)', () => {
    const none = { items: [], page: 1, size: 100, total: 0 }
    const note = () => wrapper.find('[data-test="granted-only"]')
    const select = () =>
      wrapper.findAllComponents(ElSelect).find((s) => s.attributes('data-test') === 'filter-dataset-select')!
    const search = async (q: string) => {
      ;(select().props('remoteMethod') as (q: string) => void)(q)
      await flushPromises()
    }

    /** A new filter in a dashboard without charts: nothing is picked for it. */
    async function addToEmptyDashboard(): Promise<void> {
      await mountDialog([])
      await wrapper.setProps({ charts: [], layoutChartIds: new Set<number>(), visible: false })
      await wrapper.setProps({ visible: true })
      await flushPromises()
      await wrapper.get('[data-test="add-filter"]').trigger('click')
      await flushPromises()
    }

    it('tells an EDITOR that only granted datasources are listed, also while searching', async () => {
      api.listDatasets.mockResolvedValue(none)
      await addToEmptyDashboard()
      expect(note().text()).toBe(GRANTED_ONLY_NOTICE)
      await search('abc')
      expect(note().text()).toBe(GRANTED_ONLY_NOTICE)
      expect(select().props('noDataText')).toBe('没有匹配的数据集')

      api.listDatasets.mockResolvedValue(datasetPage)
      await search('')
      expect(note().exists()).toBe(false)
    })

    it('says nothing to ADMIN', async () => {
      setRole('ADMIN')
      api.listDatasets.mockResolvedValue(none)
      await addToEmptyDashboard()
      expect(select().exists()).toBe(true)
      expect(note().exists()).toBe(false)
    })

    it('a search without a match is only that', async () => {
      await addToEmptyDashboard()
      api.listDatasets.mockResolvedValue(none)
      await search('abc')
      expect(note().exists()).toBe(false)
      expect(select().props('noDataText')).toBe('没有匹配的数据集')
    })

    it('a failed request is neither, and forgets what the dialog knew before it was closed', async () => {
      api.listDatasets.mockResolvedValue(none)
      await addToEmptyDashboard()
      expect(note().exists()).toBe(true)

      api.listDatasets.mockRejectedValue(new ApiError(500, { code: 'INTERNAL_ERROR', message: '服务器错误' }))
      await wrapper.setProps({ visible: false })
      await wrapper.setProps({ visible: true })
      await flushPromises()
      await wrapper.get('[data-test="add-filter"]').trigger('click')
      await flushPromises()
      expect(note().exists()).toBe(false)
      expect(select().props('noDataText')).toBe(PICKER_LOAD_FAILED)
      expect(handleApiError).toHaveBeenCalledOnce()
    })

    it('not beside a locked dataset: the refusal is explained already', async () => {
      api.listDatasets.mockResolvedValue(none)
      api.getDataset.mockRejectedValue(
        new ApiError(403, { code: 'DATASOURCE_NOT_GRANTED', message: '你没有这个数据源的使用授权，请联系管理员' }),
      )
      await mountDialog([regionFilter])
      expect(wrapper.find('[data-test="not-granted"]').exists()).toBe(true)
      expect(note().exists()).toBe(false)
    })
  })

  describe('no usage grant for a filter\'s datasource (US-95)', () => {
    const refused = () =>
      new ApiError(403, { code: 'DATASOURCE_NOT_GRANTED', message: '你没有这个数据源的使用授权，请联系管理员' })
    const selectOf = (name: string) =>
      wrapper.findAllComponents(ElSelect).find((s) => s.attributes('data-test') === name)!
    const saved = () => wrapper.emitted('save')?.[0]?.[0] as DashboardFilter[]
    const confirm = () => wrapper.get('[data-test="filter-config-confirm"]').trigger('click')

    /** Dataset 1 is refused, dataset 2 (of chart 9) can be used. */
    beforeEach(() => {
      api.getDataset.mockImplementation((id: number) =>
        id === 1 ? Promise.reject(refused()) : Promise.resolve({ ...ordersDataset, id, name: '客户' }),
      )
      api.listDatasets.mockResolvedValue({ ...datasetPage, items: [{ ...datasetPage.items[0], id: 2, name: '客户' }], total: 1 })
    })

    it('says why in the dialog, without a toast, and locks what needs the dataset', async () => {
      await mountDialog([regionFilter])
      expect(wrapper.get('[data-test="not-granted"]').text()).toContain(NOT_GRANTED_NOTICE)
      expect(handleApiError).not.toHaveBeenCalled()
      for (const name of ['filter-dataset-select', 'filter-field-select', 'filter-default-select']) {
        expect(selectOf(name).props('disabled'), name).toBe(true)
      }
      const types = wrapper.get('[data-test="filter-type-group"]').findAll('input')
      expect(types.map((i) => i.attributes('disabled'))).toEqual(['', ''])
      expect(selectOf('filter-dataset-select').text()).toContain('数据集 #1')
      expect(selectOf('filter-field-select').text()).toContain('字段 #101')
    })

    it('still renames, excludes a chart and deletes, keeping the binding', async () => {
      await mountDialog([regionFilter, orderDateFilter])
      await wrapper.get('[data-test="filter-name-input"]').setValue('大区')
      await wrapper.get('[data-test="filter-scope-chart-8"] input').setValue(false)
      await wrapper.get(`[data-test="delete-filter-${orderDateFilter.id}"]`).trigger('click')
      await confirm()
      expect(saved()).toEqual([{ ...regionFilter, name: '大区', excludedChartIds: [8] }])
    })

    it('still edits the default dates of a date range', async () => {
      await mountDialog([orderDateFilter])
      wrapper.getComponent(ElDatePicker).vm.$emit('update:modelValue', '2026-02-01')
      await confirm()
      expect(saved()[0].defaultValues).toEqual(['2026-02-01', '2026-12-31'])
    })

    it('locks only the filters on that datasource', async () => {
      await mountDialog([regionFilter, { ...regionFilter, id: 'f_other', datasetId: 2 }])
      await wrapper.get('[data-test="filter-list-item-f_other"]').trigger('click')
      expect(wrapper.find('[data-test="not-granted"]').exists()).toBe(false)
      expect(selectOf('filter-dataset-select').props('disabled')).toBe(false)
      expect(selectOf('filter-field-select').props('disabled')).toBe(false)
    })

    it('starts a new filter on a dataset that can be used', async () => {
      await mountDialog([])
      await wrapper.get('[data-test="add-filter"]').trigger('click')
      expect(selectOf('filter-dataset-select').props('modelValue')).toBe(2)
      expect(wrapper.find('[data-test="not-granted"]').exists()).toBe(false)
    })

    it('a new filter added before the refusal arrived can take another dataset', async () => {
      let refuse!: () => void
      api.getDataset.mockImplementation((id: number) =>
        id === 1 ? new Promise((_, reject) => { refuse = () => reject(refused()) }) : Promise.resolve({ ...ordersDataset, id }),
      )
      await mountDialog([])
      await wrapper.get('[data-test="add-filter"]').trigger('click')
      refuse()
      await flushPromises()
      expect(wrapper.get('[data-test="not-granted"]').text()).toContain('请换一个数据集')
      expect(selectOf('filter-dataset-select').props('disabled')).toBe(false)
      selectOf('filter-dataset-select').vm.$emit('update:modelValue', 2)
      await flushPromises()
      expect(wrapper.find('[data-test="not-granted"]').exists()).toBe(false)
      expect(selectOf('filter-field-select').props('disabled')).toBe(false)
    })

    it('asks again when the dialog is opened again', async () => {
      await mountDialog([regionFilter])
      await wrapper.setProps({ visible: false })
      api.getDataset.mockResolvedValue(ordersDataset)
      await wrapper.setProps({ visible: true })
      await flushPromises()
      expect(wrapper.find('[data-test="not-granted"]').exists()).toBe(false)
      expect(selectOf('filter-field-select').props('disabled')).toBe(false)

      // Taken away again: the fields read before are not kept.
      await wrapper.setProps({ visible: false })
      api.getDataset.mockRejectedValue(refused())
      await wrapper.setProps({ visible: true })
      await flushPromises()
      expect(wrapper.find('[data-test="not-granted"]').exists()).toBe(true)
      expect(selectOf('filter-field-select').props('disabled')).toBe(true)
    })

    it('other failures to load a dataset are still reported as before', async () => {
      const error = new ApiError(500, { code: 'INTERNAL_ERROR', message: 'x' })
      api.getDataset.mockRejectedValue(error)
      await mountDialog([regionFilter])
      expect(handleApiError).toHaveBeenCalledWith(error)
      expect(wrapper.find('[data-test="not-granted"]').exists()).toBe(false)
    })
  })
})

// The dataset of a hidden chart is not known here. Were it lost from the list, the filter would act on it again: refused
// without a grant, unnoticed with one.
describe('FilterConfigDialog: charts the user may not see (#644, US-98)', () => {
  const hidden = { ...salesDashboard.charts[0], id: 30, accessible: false, name: null, chartType: null, datasetId: null }
  const saved = () => wrapper.emitted('save')?.[0]?.[0] as DashboardFilter[]
  const check = (id: number, on: boolean) => wrapper.get(`[data-test="filter-scope-chart-${id}"] input`).setValue(on)
  const confirm = () => wrapper.get('[data-test="filter-config-confirm"]').trigger('click')
  const mountHidden = (filters: DashboardFilter[], charts = [...salesDashboard.charts, hidden]) => {
    wrapper = mount(FilterConfigDialog, {
      props: { visible: true, filters, charts, layoutChartIds: new Set(charts.map((c) => c.id)) },
      attachTo: document.body,
    })
    return flushPromises()
  }

  it.each([['with', true], ['without', false]])('stay excluded when the scope is changed %s a grant', async (_name, granted) => {
    if (!granted) api.getDataset.mockRejectedValue(new ApiError(403, { code: 'DATASOURCE_NOT_GRANTED', message: 'x' }))
    await mountHidden([{ ...regionFilter, excludedChartIds: [30, 8] }])
    expect(wrapper.find('[data-test="not-granted"]').exists()).toBe(!granted)
    await check(7, false)
    await check(8, true)
    await confirm()
    expect(saved()[0].excludedChartIds).toEqual([30, 7])
  })

  it('stay excluded when the dataset is changed and changed back', async () => {
    await mountHidden([{ ...regionFilter, excludedChartIds: [30, 8] }])
    const dataset = wrapper.findAllComponents(ElSelect).find((s) => s.attributes('data-test') === 'filter-dataset-select')!
    for (const id of [2, 1]) {
      dataset.vm.$emit('update:modelValue', id)
      await flushPromises()
    }
    wrapper.findAllComponents(ElSelect).find((s) => s.attributes('data-test') === 'filter-field-select')!
      .vm.$emit('update:modelValue', 101)
    await flushPromises()
    await confirm()
    expect(saved()[0].excludedChartIds).toEqual([30])
  })

  it('are not listed, only mentioned, and that says nothing about this filter', async () => {
    await mountHidden([regionFilter], [hidden])
    expect(wrapper.find('[data-test="filter-scope-charts"]').exists()).toBe(false)
    expect(wrapper.get('[data-test="filter-scope-empty"]').text()).toContain('暂无你可查看的、使用该数据集的图表')
    expect(wrapper.get('[data-test="filter-scope-hidden"]').text()).toBe('你无权查看的图表不在这里列出，它们原来是否排除保持不变。')
    wrapper.unmount()
    await mountHidden([regionFilter], salesDashboard.charts)
    expect(wrapper.find('[data-test="filter-scope-hidden"]').exists()).toBe(false)
  })
})
