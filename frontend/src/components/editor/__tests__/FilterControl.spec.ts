import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { flushPromises, mount, type VueWrapper } from '@vue/test-utils'
import { ElDatePicker, ElInput, ElOption, ElSelect } from 'element-plus'
import { ApiError } from '../../../api/errors'
import type { DatasetField, Filter, FilterOperator, ScalarValue } from '../../../api/types'
import { OPERATORS_BY_TYPE } from '../../../spec/rules'
import { ordersDataset } from '../../../test/fixtures/datasets'
import FilterControl from '../FilterControl.vue'

const api = vi.hoisted(() => ({
  listDatasetFieldValues: vi.fn(),
}))
vi.mock('../../../api/endpoints/datasets', () => ({
  listDatasetFieldValues: api.listDatasetFieldValues,
}))

const fieldById = (id: number): DatasetField => ordersDataset.fields.find((f) => f.id === id)!

let wrapper: VueWrapper

function mountFilter(
  filter: Filter,
  field = fieldById(filter.fieldId),
  readonly = false,
  datasetId: number | null = ordersDataset.id,
): VueWrapper {
  wrapper = mount(FilterControl, {
    attachTo: document.body,
    props: { filter, field, readonly, ...(datasetId === null ? {} : { datasetId }) },
  })
  return wrapper
}

beforeEach(() => {
  api.listDatasetFieldValues.mockReset()
  api.listDatasetFieldValues.mockResolvedValue({ values: ['华东', '华北', '华南'], truncated: false })
})

afterEach(() => {
  vi.useRealTimers()
  wrapper?.unmount()
  document.body.innerHTML = ''
})

describe('FilterControl (US-35, US-40, US-52)', () => {
  it.each([
    [101, 'STRING'],
    [105, 'INTEGER'],
    [104, 'DECIMAL'],
    [102, 'DATE'],
    [103, 'DATETIME'],
    [106, 'BOOLEAN'],
  ] as const)('lists exact US-40 operators for field %i (%s)', (fieldId, dataType) => {
    const field = fieldById(fieldId)
    expect(field.dataType).toBe(dataType)
    mountFilter({ fieldId, operator: OPERATORS_BY_TYPE[dataType][0], values: [] }, field)
    const select = wrapper.findAllComponents(ElSelect)[0]
    const ops = select.findAllComponents(ElOption).map((o) => o.props('value'))
    expect(ops).toEqual(OPERATORS_BY_TYPE[dataType])
  })

  it('hides value inputs for IS_NULL and IS_NOT_NULL', () => {
    mountFilter({ fieldId: 101, operator: 'IS_NULL', values: [] })
    expect(wrapper.find('[data-test="filter-value-input"]').exists()).toBe(false)
    expect(wrapper.find('[data-test="filter-list-input"]').exists()).toBe(false)
    expect(wrapper.find('[data-test="filter-list-select"]').exists()).toBe(false)
    expect(wrapper.find('[data-test="filter-bool-select"]').exists()).toBe(false)
  })

  it('edits string EQ and numeric comma-separated IN values', async () => {
    mountFilter({ fieldId: 101, operator: 'EQ', values: [] })
    const input = wrapper.getComponent(ElInput)
    input.vm.$emit('update:modelValue', '华东')
    expect(wrapper.emitted('values')?.at(-1)).toEqual([['华东']])

    wrapper.unmount()

    // Numeric IN keeps comma-separated manual input.
    mountFilter({ fieldId: 105, operator: 'IN', values: [] })
    const listInput = wrapper.getComponent(ElInput)
    listInput.vm.$emit('update:modelValue', '1, 2，3')
    expect(wrapper.emitted('values')?.at(-1)).toEqual([[1, 2, 3]])
  })

  describe('string IN / NOT_IN candidate dropdown (US-35, US-52)', () => {
    it.each(['IN', 'NOT_IN'] as const)(
      '%s: fetches candidates on open, supports multi-select and manual allow-create input',
      async (operator) => {
        mountFilter({ fieldId: 101, operator, values: [] })
        const listSelect = wrapper.findAllComponents(ElSelect)[1]
        expect(listSelect.props('multiple')).toBe(true)
        expect(listSelect.props('filterable')).toBe(true)
        expect(listSelect.props('allowCreate')).toBe(true)
        expect(listSelect.props('remote')).toBe(true)

        // Does not fetch eagerly before the user opens the dropdown.
        expect(api.listDatasetFieldValues).not.toHaveBeenCalled()

        // Opening dropdown fetches candidates from GET /api/datasets/{id}/fields/{fieldId}/values.
        listSelect.vm.$emit('visible-change', true)
        await flushPromises()
        expect(api.listDatasetFieldValues).toHaveBeenCalledWith(1, 101, {}, expect.any(AbortSignal))
        expect(listSelect.findAllComponents(ElOption).map((o) => o.props('value'))).toEqual(['华东', '华北', '华南'])

        // Multi-select + manually entered value (not in candidate list).
        listSelect.vm.$emit('update:modelValue', ['华东', '自定义区域'])
        expect(wrapper.emitted('values')?.at(-1)).toEqual([['华东', '自定义区域']])
      },
    )

    it('remote search debounces q, trims & caps at 64 chars, and preserves selected values in options', async () => {
      vi.useFakeTimers()
      mountFilter({ fieldId: 101, operator: 'IN', values: ['华南'] })
      const listSelect = wrapper.findAllComponents(ElSelect)[1]
      const remoteMethod = listSelect.props('remoteMethod') as (q: string) => void

      api.listDatasetFieldValues.mockResolvedValueOnce({ values: ['华北'], truncated: false })
      remoteMethod('  华  ')
      remoteMethod(`  ${'北'.repeat(80)}  `)
      expect(api.listDatasetFieldValues).not.toHaveBeenCalled()

      await vi.advanceTimersByTimeAsync(250)
      await flushPromises()
      expect(api.listDatasetFieldValues).toHaveBeenCalledTimes(1)
      expect(api.listDatasetFieldValues).toHaveBeenCalledWith(
        1,
        101,
        { q: '北'.repeat(64) },
        expect.any(AbortSignal),
      )
      // Fetched candidate + previously selected value both present so tags keep labels.
      expect(listSelect.findAllComponents(ElOption).map((o) => o.props('value'))).toEqual(['华北', '华南'])
    })

    it('shows truncated notice when API returns truncated: true', async () => {
      api.listDatasetFieldValues.mockResolvedValueOnce({
        values: ['华东', '华北'],
        truncated: true,
      })
      mountFilter({ fieldId: 101, operator: 'IN', values: [] })
      const listSelect = wrapper.findAllComponents(ElSelect)[1]
      listSelect.vm.$emit('visible-change', true)
      await flushPromises()

      expect(wrapper.get('[data-test="filter-candidates-truncated"]').text()).toContain('仅显示前 2 项')
    })

    it('shows fallback hint on fetch error while keeping manual entry working', async () => {
      api.listDatasetFieldValues.mockRejectedValueOnce(new Error('network'))
      mountFilter({ fieldId: 101, operator: 'IN', values: [] })
      const listSelect = wrapper.findAllComponents(ElSelect)[1]
      listSelect.vm.$emit('visible-change', true)
      await flushPromises()

      expect(wrapper.get('[data-test="filter-candidates-error"]').text()).toContain('可直接输入后回车添加')
      listSelect.vm.$emit('update:modelValue', ['手输值'])
      expect(wrapper.emitted('values')?.at(-1)).toEqual([['手输值']])
    })

    it('shows the error code and request ID of a failed fetch, also over a truncated list (#416)', async () => {
      vi.useFakeTimers()
      api.listDatasetFieldValues.mockResolvedValueOnce({ values: ['华东'], truncated: true })
      mountFilter({ fieldId: 101, operator: 'IN', values: [] })
      const listSelect = wrapper.findAllComponents(ElSelect)[1]
      listSelect.vm.$emit('visible-change', true)
      await flushPromises()

      api.listDatasetFieldValues.mockRejectedValueOnce(
        new ApiError(502, {
          code: 'QUERY_FAILED',
          message: 'SQL 数据集查询失败（数据库错误码 22P02），请联系管理员处理',
          requestId: 'req-416-editor',
        }),
      )
      ;(listSelect.props('remoteMethod') as (q: string) => void)('华')
      await vi.advanceTimersByTimeAsync(250)
      await flushPromises()

      const error = wrapper.get('[data-test="filter-candidates-error"]')
      expect(error.text()).toContain('候选值加载失败：SQL 数据集查询失败（数据库错误码 22P02），请联系管理员处理')
      expect(error.get('[data-testid="request-id"]').text()).toBe('req-416-editor')
      expect(error.text()).toContain('可直接输入后回车添加')
      expect(wrapper.find('[data-test="filter-candidates-truncated"]').exists()).toBe(false)
    })

    it('aborts in-flight candidate request on unmount', async () => {
      let capturedSignal: AbortSignal | undefined
      api.listDatasetFieldValues.mockImplementationOnce(
        (_id: number, _fieldId: number, _query: unknown, signal?: AbortSignal) => {
          capturedSignal = signal
          return new Promise(() => undefined)
        },
      )
      mountFilter({ fieldId: 101, operator: 'IN', values: [] })
      const listSelect = wrapper.findAllComponents(ElSelect)[1]
      listSelect.vm.$emit('visible-change', true)
      await flushPromises()

      expect(capturedSignal?.aborted).toBe(false)
      wrapper.unmount()
      expect(capturedSignal?.aborted).toBe(true)
    })

    it('works with manual entry when datasetId is omitted and disables in readonly mode', () => {
      mountFilter({ fieldId: 101, operator: 'IN', values: ['华东'] }, fieldById(101), false, null)
      const listSelect = wrapper.findAllComponents(ElSelect)[1]
      expect(listSelect.props('remote')).toBe(false)
      expect(listSelect.props('allowCreate')).toBe(true)
      wrapper.unmount()

      mountFilter({ fieldId: 101, operator: 'IN', values: ['华东'] }, fieldById(101), true, 1)
      const readonlySelect = wrapper.findAllComponents(ElSelect)[1]
      expect(readonlySelect.props('disabled')).toBe(true)
      readonlySelect.vm.$emit('visible-change', true)
      expect(api.listDatasetFieldValues).not.toHaveBeenCalled()
    })
  })

  it('edits numeric BETWEEN values and preserves trailing draft while typing', async () => {
    mountFilter({ fieldId: 104, operator: 'BETWEEN', values: [] })
    const inputs = wrapper.findAllComponents(ElInput)
    expect(inputs).toHaveLength(2)
    inputs[0].vm.$emit('update:modelValue', '100.5')
    expect(wrapper.emitted('values')?.at(-1)).toEqual([[100.5]])
    inputs[1].vm.$emit('update:modelValue', '500')
    expect(wrapper.emitted('values')?.at(-1)).toEqual([[100.5, 500]])
  })

  it('edits boolean EQ via true/false select', () => {
    mountFilter({ fieldId: 106, operator: 'EQ', values: [true] })
    const selects = wrapper.findAllComponents(ElSelect)
    expect(selects[1].props('modelValue')).toBe(true)
    selects[1].vm.$emit('update:modelValue', false)
    expect(wrapper.emitted('values')?.at(-1)).toEqual([[false]])
    selects[1].vm.$emit('update:modelValue', '')
    expect(wrapper.emitted('values')?.at(-1)).toEqual([[]])
  })

  it('edits DATE and DATETIME (preserving saved YYYY-MM-DD and allowing mode switch)', async () => {
    mountFilter({ fieldId: 102, operator: 'BETWEEN', values: ['2026-01-01', '2026-01-31'] })
    const pickers = wrapper.findAllComponents(ElDatePicker)
    expect(pickers).toHaveLength(2)
    expect(pickers[0].props('type')).toBe('date')
    expect(pickers[0].props('valueFormat')).toBe('YYYY-MM-DD')
    pickers[1].vm.$emit('update:modelValue', '2026-02-01')
    expect(wrapper.emitted('values')?.at(-1)).toEqual([['2026-01-01', '2026-02-01']])

    wrapper.unmount()

    // Saved DATETIME with date-only value stays in date mode without rewriting the saved value.
    mountFilter({ fieldId: 103, operator: 'EQ', values: ['2026-01-05'] })
    expect(wrapper.getComponent(ElDatePicker).props('type')).toBe('date')
    expect(wrapper.emitted('values')).toBeUndefined()

    // Toggling switches to datetime mode and clears incompatible value.
    await wrapper.get('[data-test="datetime-mode-toggle"]').trigger('click')
    expect(wrapper.getComponent(ElDatePicker).props('type')).toBe('datetime')
    expect(wrapper.getComponent(ElDatePicker).props('valueFormat')).toBe('YYYY-MM-DDTHH:mm:ss')
    expect(wrapper.emitted('values')?.at(-1)).toEqual([[]])
  })

  it('DATE BETWEEN: picking end date first then start date keeps end date in the end picker', async () => {
    const filter: Filter = { fieldId: 102, operator: 'BETWEEN', values: [] }
    mountFilter(filter)
    const pickers = () => wrapper.findAllComponents(ElDatePicker)

    // Pick end date first; parent echoes emitted values back into props.
    pickers()[1].vm.$emit('update:modelValue', '2026-01-31')
    await wrapper.setProps({ filter: { ...filter, values: ['2026-01-31'] } })
    expect(pickers()[0].props('modelValue')).toBe('')
    expect(pickers()[1].props('modelValue')).toBe('2026-01-31')

    // Now pick start date: emits both [start, end] without overwriting end.
    pickers()[0].vm.$emit('update:modelValue', '2026-01-01')
    await wrapper.setProps({ filter: { ...filter, values: ['2026-01-01', '2026-01-31'] } })
    expect(wrapper.emitted('values')?.at(-1)).toEqual([['2026-01-01', '2026-01-31']])
    expect(pickers()[0].props('modelValue')).toBe('2026-01-01')
    expect(pickers()[1].props('modelValue')).toBe('2026-01-31')
  })

  it('DATE BETWEEN: clearing start date and re-picking keeps the existing end date', async () => {
    const filter: Filter = { fieldId: 102, operator: 'BETWEEN', values: ['2026-01-01', '2026-01-31'] }
    mountFilter(filter)
    const pickers = () => wrapper.findAllComponents(ElDatePicker)

    // Clear start date -> end date stays in the end picker.
    pickers()[0].vm.$emit('update:modelValue', null)
    await wrapper.setProps({ filter: { ...filter, values: ['2026-01-31'] } })
    expect(wrapper.emitted('values')?.at(-1)).toEqual([['2026-01-31']])
    expect(pickers()[0].props('modelValue')).toBe('')
    expect(pickers()[1].props('modelValue')).toBe('2026-01-31')

    // Pick a new start date -> combines with the preserved end date.
    pickers()[0].vm.$emit('update:modelValue', '2026-01-10')
    await wrapper.setProps({ filter: { ...filter, values: ['2026-01-10', '2026-01-31'] } })
    expect(wrapper.emitted('values')?.at(-1)).toEqual([['2026-01-10', '2026-01-31']])
    expect(pickers()[0].props('modelValue')).toBe('2026-01-10')
    expect(pickers()[1].props('modelValue')).toBe('2026-01-31')
  })

  it('emits operator change', () => {
    mountFilter({ fieldId: 101, operator: 'EQ', values: ['华东'] })
    wrapper.getComponent(ElSelect).vm.$emit('update:modelValue', 'CONTAINS' satisfies FilterOperator)
    expect(wrapper.emitted('operator')).toEqual([['CONTAINS']])
  })

  it('disables controls in readonly mode', () => {
    const filter: Filter = { fieldId: 101, operator: 'EQ', values: ['华东' as ScalarValue] }
    mountFilter(filter, fieldById(101), true)
    expect(wrapper.getComponent(ElSelect).props('disabled')).toBe(true)
    expect(wrapper.getComponent(ElInput).props('disabled')).toBe(true)
  })
})
