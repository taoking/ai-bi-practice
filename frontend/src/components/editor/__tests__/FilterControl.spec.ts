import { afterEach, describe, expect, it } from 'vitest'
import { mount, type VueWrapper } from '@vue/test-utils'
import { ElDatePicker, ElInput, ElOption, ElSelect } from 'element-plus'
import type { DatasetField, Filter, FilterOperator, ScalarValue } from '../../../api/types'
import { OPERATORS_BY_TYPE } from '../../../spec/rules'
import { ordersDataset } from '../../../test/fixtures/datasets'
import FilterControl from '../FilterControl.vue'

const fieldById = (id: number): DatasetField => ordersDataset.fields.find((f) => f.id === id)!

let wrapper: VueWrapper

function mountFilter(filter: Filter, field = fieldById(filter.fieldId), readonly = false): VueWrapper {
  wrapper = mount(FilterControl, {
    attachTo: document.body,
    props: { filter, field, readonly },
  })
  return wrapper
}

afterEach(() => {
  wrapper?.unmount()
  document.body.innerHTML = ''
})

describe('FilterControl (US-40, US-52)', () => {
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
    expect(wrapper.find('[data-test="filter-bool-select"]').exists()).toBe(false)
  })

  it('edits string EQ and comma-separated IN values', async () => {
    mountFilter({ fieldId: 101, operator: 'EQ', values: [] })
    const input = wrapper.getComponent(ElInput)
    input.vm.$emit('update:modelValue', '华东')
    expect(wrapper.emitted('values')?.at(-1)).toEqual([['华东']])

    await wrapper.setProps({ filter: { fieldId: 101, operator: 'IN', values: [] } })
    const listInput = wrapper.getComponent(ElInput)
    listInput.vm.$emit('update:modelValue', '华东, 华北，华南')
    expect(wrapper.emitted('values')?.at(-1)).toEqual([['华东', '华北', '华南']])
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
