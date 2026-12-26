// Parameter settings in the designer (#565): options, defaults, pending choices, removal.
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { flushPromises, mount, type VueWrapper } from '@vue/test-utils'
import { createPinia } from 'pinia'
import type { Dataset, DatasetField, ReportParameter, ReportTemplate } from '../../api/types'
import { updateParameter, type ParameterPatch } from '../parameterOps'
import { useAuthStore } from '../../stores/auth'
import { currentUsers } from '../../test/fixtures/users'
import type { ReportViewError } from '../renderError'
import ReportParameterPanel from '../ReportParameterPanel.vue'

const datasetApi = vi.hoisted(() => ({ listDatasets: vi.fn(), listDatasetFieldValues: vi.fn() }))
vi.mock('../../api/endpoints/datasets', () => datasetApi)
const boxMock = vi.hoisted(() => ({ confirm: vi.fn() }))
vi.mock('element-plus', async (importOriginal) => ({
  ...(await importOriginal<typeof import('element-plus')>()),
  ElMessageBox: { confirm: boxMock.confirm },
}))

const field = (id: number, dataType: DatasetField['dataType'], displayName: string): DatasetField => ({
  id,
  columnName: `c${id}`,
  displayName,
  dataType,
  role: 'DIMENSION',
  ordinal: id,
  hidden: false,
})
const REGIONS = {
  id: 2,
  name: 'regions',
  fields: [field(1, 'STRING', '区域名'), field(2, 'INTEGER', '编号'), field(3, 'DATE', '启用日'), field(4, 'BOOLEAN', '有效')],
} as unknown as Dataset

let wrapper: VueWrapper
let template: ReportTemplate

function mountPanel(
  parameter: ReportParameter,
  extra: { datasetErrors?: Map<number, ReportViewError>; readonly?: boolean; serverTimeZone?: string } = {},
) {
  const pinia = createPinia()
  useAuthStore(pinia).user = { ...currentUsers.EDITOR, serverTimeZone: extra.serverTimeZone ?? 'Asia/Shanghai' }
  template = { templateVersion: 1, rowCount: 1, columnCount: 1, parameters: [parameter], sources: [], cells: [] }
  const datasetsById = new Map([[2, REGIONS]])
  wrapper = mount(ReportParameterPanel, {
    props: {
      template,
      readonly: extra.readonly ?? false,
      datasetsById,
      datasetLoadingIds: new Set<number>(),
      datasetNotGrantedIds: new Set<number>(),
      datasetErrors: extra.datasetErrors ?? new Map<number, ReportViewError>(),
      onUpdate: (id: string, patch: ParameterPatch) => {
        template = updateParameter(template, id, patch, { row: 1, column: 1 }, (d) => datasetsById.get(d)?.fields).template
        void wrapper.setProps({ template })
      },
    },
    global: { plugins: [pinia] },
    attachTo: document.body,
  }) as unknown as VueWrapper
}

const current = () => template.parameters![0]
function select(testId: string) {
  const found = wrapper.findAllComponents({ name: 'ElSelect' }).find((c) => c.attributes('data-test') === testId)
  if (!found) throw new Error(`no select ${testId}`)
  return found
}
async function choose(testId: string, value: unknown): Promise<void> {
  select(testId).vm.$emit('update:modelValue', value)
  await flushPromises()
}

const SINGLE: ReportParameter = { id: 'p1', name: '区域', type: 'SINGLE_SELECT', valueType: 'STRING', required: false }

beforeEach(() => {
  vi.clearAllMocks()
  datasetApi.listDatasets.mockResolvedValue({ items: [{ id: 2, name: 'regions' }], page: 1, size: 100, total: 1 })
  datasetApi.listDatasetFieldValues.mockResolvedValue({ values: ['华东'], truncated: false })
  boxMock.confirm.mockResolvedValue('confirm')
})

afterEach(() => {
  wrapper?.unmount()
  document.body.innerHTML = ''
})

describe('ReportParameterPanel', () => {
  it('writes an option source only when both dataset and field are chosen, and survives other edits in between', async () => {
    mountPanel(SINGLE)
    await choose('parameter-option-mode', 'DATASET')
    await choose('parameter-option-dataset', 2)
    expect(wrapper.emitted('load-dataset')).toEqual([[2, false]])
    expect(current()).not.toHaveProperty('optionSource')
    expect(wrapper.find('[data-test="parameter-option-pending"]').exists()).toBe(true)

    await wrapper.get('input[data-test="parameter-name"]').setValue('地区')
    expect(select('parameter-option-dataset').props('modelValue')).toBe(2)

    const labels = select('parameter-option-field')
      .findAllComponents({ name: 'ElOption' })
      .map((o) => o.props('value'))
    expect(labels).toEqual([1, 2, 4]) // no dates
    await choose('parameter-option-field', 2)
    expect(current()).toEqual({
      id: 'p1',
      name: '地区',
      type: 'SINGLE_SELECT',
      valueType: 'INTEGER',
      required: false,
      optionSource: { datasetId: 2, fieldId: 2 },
    })
    expect(select('parameter-value-type').props('disabled')).toBe(true)

    await choose('parameter-option-mode', 'FREE')
    expect(current()).not.toHaveProperty('optionSource')
    expect(select('parameter-value-type').props('disabled')).toBe(false)
  })

  it('stores a fixed default only while it has a value, and reports a wrong one', async () => {
    mountPanel({ ...SINGLE, valueType: 'INTEGER' })
    await choose('parameter-default-mode', 'FIXED')
    expect(current()).not.toHaveProperty('defaultValue')
    expect(wrapper.find('[data-test="parameter-default-empty"]').exists()).toBe(true)
    const input = wrapper.get('input[data-test="param-text"]')
    await input.setValue('12')
    expect(current().defaultValue).toEqual({ mode: 'FIXED', value: 12 })
    await input.setValue('12a')
    expect(wrapper.get('[data-test="parameter-default-error"]').text()).toContain('不是整数')
    await input.setValue('')
    expect(current()).not.toHaveProperty('defaultValue')
    expect(select('parameter-default-mode').props('modelValue')).toBe('FIXED')
    await choose('parameter-default-mode', 'NONE')
    expect(wrapper.find('[data-test="param-input"]').exists()).toBe(false)
  })

  it('points out a fixed default that cannot be stored exactly', async () => {
    mountPanel({ ...SINGLE, valueType: 'DECIMAL' })
    await choose('parameter-default-mode', 'FIXED')
    const input = wrapper.get<HTMLInputElement>('input[data-test="param-text"]')
    // 1e20 is exact, but the template would open read-only afterwards (compatibility.ts).
    for (const raw of ['12345678901234567891.12', '1e20']) {
      await input.setValue(raw)
      expect(wrapper.get('[data-test="parameter-default-error"]').text()).toContain('超出能准确处理的范围')
      expect(input.element.value).toBe(raw)
    }
    await input.setValue('1e2')
    expect(wrapper.find('[data-test="parameter-default-error"]').exists()).toBe(false)
    expect(current().defaultValue).toEqual({ mode: 'FIXED', value: 100 })
  })

  it('offers relative defaults for dates only, with the presets of the type', async () => {
    mountPanel(SINGLE)
    const modes = () =>
      select('parameter-default-mode').findAllComponents({ name: 'ElOption' }).map((o) => o.props('value'))
    expect(modes()).toEqual(['NONE', 'FIXED'])
    await choose('parameter-type', 'MONTH')
    expect(modes()).toEqual(['NONE', 'FIXED', 'RELATIVE'])
    expect(current()).toEqual({ id: 'p1', name: '区域', type: 'MONTH', required: false })
    await choose('parameter-default-mode', 'RELATIVE')
    expect(
      select('parameter-default-preset').findAllComponents({ name: 'ElOption' }).map((o) => o.props('value')),
    ).toEqual(['THIS_MONTH', 'LAST_MONTH'])
    await choose('parameter-default-preset', 'LAST_MONTH')
    expect(current().defaultValue).toEqual({ mode: 'RELATIVE', preset: 'LAST_MONTH' })
  })

  it.each([
    ['Asia/Shanghai', '按服务器时区（Asia/Shanghai）计算，现在是 2026-07'],
    ['UTC', '按服务器时区（UTC）计算，现在是 2026-06'],
    ['Mars/Olympus', '按服务器时区（Mars/Olympus）计算'], // a zone the browser does not know
  ])('says what a relative default is now in the server time zone %s', (serverTimeZone, hint) => {
    vi.useFakeTimers({ now: new Date('2026-06-30T17:00:00Z'), toFake: ['Date'] })
    try {
      mountPanel(
        { id: 'p1', name: '月份', type: 'MONTH', required: false, defaultValue: { mode: 'RELATIVE', preset: 'THIS_MONTH' } },
        { serverTimeZone },
      )
      expect(wrapper.get('[data-test="parameter-default-preset-hint"]').text()).toBe(hint)
    } finally {
      vi.useRealTimers()
    }
  })

  it('goes back to the stored name when an invalid one is left', async () => {
    mountPanel(SINGLE)
    const input = wrapper.get<HTMLInputElement>('input[data-test="parameter-name"]')
    await input.setValue(' ')
    expect(wrapper.find('[data-test="parameter-name-error"]').exists()).toBe(true)
    expect(current().name).toBe('区域')
    await input.trigger('blur')
    expect(input.element.value).toBe('区域')
    expect(wrapper.find('[data-test="parameter-name-error"]').exists()).toBe(false)
  })

  it('offers to load the fields again after a failure', async () => {
    mountPanel(
      { ...SINGLE, optionSource: { datasetId: 9, fieldId: 1 } },
      { datasetErrors: new Map([[9, { kind: 'general', message: '加载失败', retryable: true }]]) },
    )
    await wrapper.get('[data-test="parameter-option-dataset-retry"]').trigger('click')
    expect(wrapper.emitted('load-dataset')).toEqual([[9, true]])
  })

  it('removes an unused parameter without asking, and nothing can be changed read-only', async () => {
    mountPanel(SINGLE)
    await wrapper.get('[data-test="remove-parameter"]').trigger('click')
    expect(boxMock.confirm).not.toHaveBeenCalled()
    expect(wrapper.emitted('remove')).toEqual([['p1']])
    wrapper.unmount()

    mountPanel(SINGLE, { readonly: true })
    expect(wrapper.get('[data-test="add-parameter"]').attributes('disabled')).toBeDefined()
    expect(wrapper.get('[data-test="remove-parameter"]').attributes('disabled')).toBeDefined()
    for (const s of wrapper.findAllComponents({ name: 'ElSelect' })) expect(s.props('disabled')).toBe(true)
  })
})
