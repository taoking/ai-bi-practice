// Value control of a report parameter (#565): typing, candidates, races and failures.
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { flushPromises, mount, type VueWrapper } from '@vue/test-utils'
import { ApiError } from '../../api/errors'
import type { FieldValues } from '../../api/types'
import ReportParameterInput from '../ReportParameterInput.vue'

let wrapper: VueWrapper

type Props = InstanceType<typeof ReportParameterInput>['$props']

/** Mounted like the bar uses it: an emitted value comes back as the prop. */
function mountInput(props: Partial<Props>): VueWrapper {
  wrapper = mount(ReportParameterInput, {
    props: {
      type: 'SINGLE_SELECT',
      value: null,
      label: '参数',
      ...props,
      onChange: (value: Props['value']) => void wrapper.setProps({ value }),
    } as Props,
    attachTo: document.body,
  }) as unknown as VueWrapper
  return wrapper
}

const select = () => wrapper.getComponent({ name: 'ElSelect' })
const lastChange = () => wrapper.emitted('change')?.at(-1)?.[0]
const optionLabels = () => wrapper.findAllComponents({ name: 'ElOption' }).map((o) => o.props('label'))

beforeEach(() => {
  vi.useFakeTimers()
})

afterEach(() => {
  wrapper?.unmount()
  vi.useRealTimers()
  document.body.innerHTML = ''
})

describe('free input', () => {
  it('emits text, and null once emptied', async () => {
    mountInput({ valueType: 'STRING' })
    const input = wrapper.get('input[data-test="param-text"]')
    await input.setValue(' a ')
    expect(lastChange()).toBe(' a ')
    await input.setValue('')
    expect(lastChange()).toBeNull()
  })

  it('emits numbers, keeps what is being typed, and passes wrong text on to be reported', async () => {
    mountInput({ valueType: 'DECIMAL' })
    const input = wrapper.get<HTMLInputElement>('input[data-test="param-text"]')
    await input.setValue('1.50')
    expect(lastChange()).toBe(1.5)
    expect(input.element.value).toBe('1.50')
    await input.setValue('1.5x')
    expect(lastChange()).toBe('1.5x')
    await wrapper.setProps({ value: 7 })
    expect(input.element.value).toBe('7')
  })

  it('converts typed entries of a multi select, without duplicates', () => {
    mountInput({ type: 'MULTI_SELECT', valueType: 'INTEGER', value: [1] })
    select().vm.$emit('update:modelValue', [1, '2', '02', 'x'])
    expect(lastChange()).toEqual([1, 2, 'x'])
    select().vm.$emit('update:modelValue', [])
    expect(lastChange()).toEqual([])
  })

  it('offers 是 / 否 for booleans and never asks for candidates', async () => {
    const loadCandidates = vi.fn()
    mountInput({ valueType: 'BOOLEAN', loadCandidates })
    select().vm.$emit('visible-change', true)
    await flushPromises()
    expect(loadCandidates).not.toHaveBeenCalled()
    expect(select().props('allowCreate')).toBe(false)
    select().vm.$emit('update:modelValue', false)
    expect(lastChange()).toBe(false)
    select().vm.$emit('update:modelValue', undefined)
    expect(lastChange()).toBeNull()
  })
})

describe('dates', () => {
  it('emits both ends, one end, or null', async () => {
    mountInput({ type: 'DATE_RANGE', value: ['2026-06-01', '2026-06-30'] })
    const pickers = wrapper.findAllComponents({ name: 'ElDatePicker' })
    pickers[0].vm.$emit('update:modelValue', null)
    await flushPromises()
    expect(lastChange()).toEqual([null, '2026-06-30'])
    pickers[1].vm.$emit('update:modelValue', null)
    expect(lastChange()).toBeNull()
  })

  it('emits a month', () => {
    mountInput({ type: 'MONTH', value: '2026-06' })
    const picker = wrapper.getComponent({ name: 'ElDatePicker' })
    expect(picker.props('modelValue')).toBe('2026-06')
    picker.vm.$emit('update:modelValue', '2026-07')
    expect(lastChange()).toBe('2026-07')
    picker.vm.$emit('update:modelValue', null)
    expect(lastChange()).toBeNull()
  })
})

describe('candidates', () => {
  function deferredLoader() {
    const calls: Array<{
      q: string
      signal: AbortSignal
      resolve: (v: FieldValues) => void
      reject: (e: unknown) => void
    }> = []
    const load = (q: string, signal: AbortSignal) =>
      new Promise<FieldValues>((resolve, reject) => calls.push({ q, signal, resolve, reject }))
    return { calls, load }
  }

  it('drops the late answer of an earlier search', async () => {
    const { calls, load } = deferredLoader()
    mountInput({ valueType: 'STRING', value: '旧值', loadCandidates: load })
    select().vm.$emit('visible-change', true)
    ;(select().props('remoteMethod') as (q: string) => void)('华')
    ;(select().props('remoteMethod') as (q: string) => void)(' 华北 ')
    expect(calls).toHaveLength(1)
    await vi.advanceTimersByTimeAsync(250)
    expect(calls.map((c) => c.q)).toEqual(['', '华北'])
    expect(calls[0].signal.aborted).toBe(true)

    calls[1].resolve({ values: ['华北'], truncated: false })
    await flushPromises()
    calls[0].resolve({ values: ['过期'], truncated: true })
    await flushPromises()
    expect(optionLabels()).toEqual(['华北', '旧值'])
    expect(wrapper.find('[data-test="param-candidates-truncated"]').exists()).toBe(false)
    expect(select().props('loading')).toBe(false)
  })

  it('says why loading failed and still takes typed values', async () => {
    const load = vi.fn().mockRejectedValueOnce(
      new ApiError(504, { code: 'QUERY_TIMEOUT', message: '查询超时', requestId: 'req-9' }),
    )
    mountInput({ valueType: 'INTEGER', loadCandidates: load })
    select().vm.$emit('visible-change', true)
    await flushPromises()
    const error = wrapper.get('[data-test="param-candidates-error"]').text()
    expect(error).toContain('查询超时')
    expect(error).toContain('req-9')
    expect(error).toContain('可直接输入')
    expect(select().props('allowCreate')).toBe(true)
    select().vm.$emit('update:modelValue', '42')
    expect(lastChange()).toBe(42)

    // Opening again tries once more.
    load.mockResolvedValueOnce({ values: [1, 2], truncated: true })
    select().vm.$emit('visible-change', true)
    await flushPromises()
    expect(wrapper.find('[data-test="param-candidates-error"]').exists()).toBe(false)
    expect(wrapper.get('[data-test="param-candidates-truncated"]').text()).toContain('前 2 项')
  })

  it('forgets the candidates when they come from somewhere else, and aborts on unmount', async () => {
    const { calls, load } = deferredLoader()
    mountInput({ valueType: 'STRING', loadCandidates: load, candidateKey: '1:1' })
    select().vm.$emit('visible-change', true)
    calls[0].resolve({ values: ['甲'], truncated: false })
    await flushPromises()
    expect(optionLabels()).toEqual(['甲'])
    await wrapper.setProps({ candidateKey: '1:2' })
    expect(optionLabels()).toEqual([])
    select().vm.$emit('visible-change', true)
    expect(calls).toHaveLength(2)
    wrapper.unmount()
    expect(calls[1].signal.aborted).toBe(true)
  })
})
