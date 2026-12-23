import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { flushPromises, mount, type VueWrapper } from '@vue/test-utils'
import { defineComponent, nextTick } from 'vue'
import { ElMessage, ElOption, ElSelect } from 'element-plus'
import type { SpecIssue } from '../../../spec/validate'
import { createChartTypeRegistry, type AnyChartTypeModule } from '../../../charts/index'
import { ordersDataset } from '../../../test/fixtures/datasets'
import FieldZone from '../FieldZone.vue'
import { emptyFieldZone, type FieldZoneValue } from '../fieldZoneState'

const fields = ordersDataset.fields

function barRegistry() {
  const registry = createChartTypeRegistry()
  const bar: AnyChartTypeModule = {
    type: 'BAR',
    label: '柱状图',
    icon: defineComponent({ render: () => null }),
    channels: [],
    defaultOptions: () => ({}),
    styleOptions: [],
    validate: () => [],
    render: () => ({ kind: 'kpi', label: '', value: null, dataType: 'DECIMAL' }),
    migrateFrom: () => ({
      spec: { specVersion: 1, chartType: 'BAR', datasetId: 1, dimensions: [], measures: [] },
      dropped: [],
    }),
  }
  registry.register(bar)
  return registry
}

let wrapper: VueWrapper
let emittedIssues: SpecIssue[][]
let current: FieldZoneValue

function mountZone(initial: FieldZoneValue = emptyFieldZone(), chartType: 'BAR' | 'PIE' = 'BAR') {
  emittedIssues = []
  current = initial
  wrapper = mount(FieldZone, {
    attachTo: document.body,
    props: {
      modelValue: initial,
      fields,
      datasetId: 1,
      chartType,
      registry: barRegistry(),
      'onUpdate:modelValue': (v: FieldZoneValue) => {
        current = v
        return wrapper.setProps({ modelValue: v })
      },
      onIssues: (list: SpecIssue[]) => emittedIssues.push(list),
    },
  })
  return wrapper
}

const value = () => current
const zone = (key: string) => wrapper.get(`[data-test="zone-${key}"]`)
const fieldItem = (id: number) => wrapper.get(`[data-test="field-item"][data-field-id="${id}"]`)
const zoneNames = (key: string) => zone(key).findAll('[data-test="zone-item-name"]').map((n) => n.text())

/** Props of the el-option children of a select wrapper. */
function optionProps(select: VueWrapper): Record<string, unknown>[] {
  return select.findAllComponents(ElOption).map((o) => (o as unknown as VueWrapper).props() as Record<string, unknown>)
}

/** `data-test` of the el-option children of a select wrapper (what E2E selects options by). */
function optionTestIds(select: VueWrapper): (string | undefined)[] {
  return select.findAllComponents(ElOption).map((o) => (o as unknown as VueWrapper).attributes('data-test'))
}

/** Fake DataTransfer: jsdom has none. */
function dataTransfer() {
  const data = new Map<string, string>()
  return {
    setData: (k: string, v: string) => data.set(k, v),
    getData: (k: string) => data.get(k) ?? '',
    effectAllowed: 'none',
    dropEffect: 'none',
  }
}

async function dragField(id: number, to: string, beforeIndex?: number) {
  const dt = dataTransfer()
  await fieldItem(id).trigger('dragstart', { dataTransfer: dt })
  const target =
    beforeIndex === undefined ? zone(to) : zone(to).findAll('[data-test="zone-item"]')[beforeIndex]
  await target.trigger('dragover', { dataTransfer: dt })
  await target.trigger('drop', { dataTransfer: dt })
  await fieldItem(id).trigger('dragend')
}

async function dragItem(from: string, index: number, to: string, beforeIndex?: number) {
  const dt = dataTransfer()
  const item = zone(from).findAll('[data-test="zone-item"]')[index]
  await item.trigger('dragstart', { dataTransfer: dt })
  const target =
    beforeIndex === undefined ? zone(to) : zone(to).findAll('[data-test="zone-item"]')[beforeIndex]
  await target.trigger('dragover', { dataTransfer: dt })
  await target.trigger('drop', { dataTransfer: dt })
}

async function addByMenu(id: number, to: string) {
  await wrapper.get(`[data-test="field-menu"][data-field-id="${id}"]`).trigger('click')
  await flushPromises()
  const item = document.body.querySelector<HTMLElement>(`[data-test="add-to-${to}"][data-field-id="${id}"]`)
  expect(item, `menu item add-to-${to} of field ${id}`).not.toBeNull()
  item?.click()
  await flushPromises()
}

beforeEach(() => {
  vi.spyOn(ElMessage, 'warning').mockImplementation(() => ({ close: () => undefined }))
})

afterEach(() => {
  wrapper?.unmount()
  vi.restoreAllMocks()
  document.body.innerHTML = ''
})

describe('FieldZone: field list', () => {
  it('groups visible fields by role with their type icon, without hidden fields', () => {
    mountZone()
    const names = (group: string) =>
      wrapper.get(`[data-test="field-group-${group}"]`).findAll('[data-test="field-name"]').map((n) => n.text())
    expect(names('dimensions')).toEqual(['区域', '下单日期', '创建时间', '是否已付款', '备注'])
    expect(names('measures')).toEqual(['金额', '数量'])
    expect(wrapper.text()).not.toContain('原始报文')
    expect(fieldItem(104).get('[data-test="field-type"]').attributes('aria-label')).toBe('小数')
    expect(fieldItem(102).get('[data-test="field-type"]').attributes('aria-label')).toBe('日期')
  })

  it('searches fields', async () => {
    mountZone()
    await wrapper.get('[data-test="field-search"]').setValue('金')
    expect(wrapper.findAll('[data-test="field-item"]').map((n) => n.attributes('data-field-id'))).toEqual(['104'])
    expect(wrapper.get('[data-test="field-group-dimensions"] [data-test="field-group-empty"]').text()).toBe(
      '没有匹配的字段',
    )
  })
})

describe('FieldZone: adding fields', () => {
  it('adds through the field menu to each zone', async () => {
    mountZone()
    await addByMenu(101, 'dimensions')
    await addByMenu(101, 'measures')
    await addByMenu(104, 'filters')
    expect(value()).toEqual({
      dimensions: [{ fieldId: 101 }],
      measures: [{ fieldId: 101, aggregation: 'COUNT_DISTINCT' }],
      filters: [{ fieldId: 104, operator: 'EQ', values: [] }],
    })
    expect(zoneNames('dimensions')).toEqual(['区域'])
  })

  it('adds by dragging, at the end or before an item', async () => {
    mountZone()
    await dragField(101, 'dimensions')
    await dragField(104, 'measures')
    await dragField(105, 'measures', 0)
    expect(value().dimensions).toEqual([{ fieldId: 101 }])
    expect(value().measures).toEqual([
      { fieldId: 105, aggregation: 'SUM' },
      { fieldId: 104, aggregation: 'SUM' },
    ])
  })

  it('takes a measure field into the dimension zone', async () => {
    mountZone()
    await dragField(104, 'dimensions')
    expect(value().dimensions).toEqual([{ fieldId: 104 }])
  })

  it('warns and changes nothing when the zone refuses the field', async () => {
    mountZone({ ...emptyFieldZone(), dimensions: [{ fieldId: 101 }] })
    await addByMenu(101, 'dimensions')
    expect(ElMessage.warning).toHaveBeenCalledWith('「区域」已在「维度」区')
    expect(wrapper.emitted('update:modelValue')).toBeUndefined()
  })

  it('ignores drops that did not start in the field zone (e.g. files)', async () => {
    mountZone()
    await zone('dimensions').trigger('drop', { dataTransfer: dataTransfer() })
    expect(wrapper.emitted('update:modelValue')).toBeUndefined()
  })
})

describe('FieldZone: items in zones', () => {
  const three: FieldZoneValue = {
    dimensions: [{ fieldId: 101 }, { fieldId: 102 }, { fieldId: 106 }],
    measures: [],
    filters: [],
  }

  it('removes an item', async () => {
    mountZone(three)
    await zone('dimensions').findAll('[data-test="zone-item-remove"]')[1].trigger('click')
    expect(zoneNames('dimensions')).toEqual(['区域', '是否已付款'])
  })

  it('reorders by dragging an item before another', async () => {
    mountZone(three)
    await dragItem('dimensions', 2, 'dimensions', 0)
    expect(zoneNames('dimensions')).toEqual(['是否已付款', '区域', '下单日期'])
    await dragItem('dimensions', 0, 'dimensions')
    expect(zoneNames('dimensions')).toEqual(['区域', '下单日期', '是否已付款'])
  })

  it('reorders with Alt+Up / Alt+Down', async () => {
    mountZone(three)
    await zone('dimensions').findAll('[data-test="zone-item"]')[0].trigger('keydown', { key: 'ArrowDown', altKey: true })
    expect(zoneNames('dimensions')).toEqual(['下单日期', '区域', '是否已付款'])
    await zone('dimensions').findAll('[data-test="zone-item"]')[2].trigger('keydown', { key: 'ArrowUp', altKey: true })
    expect(zoneNames('dimensions')).toEqual(['下单日期', '是否已付款', '区域'])
  })

  it('keeps focus on the item moved with Alt+Up / Alt+Down', async () => {
    mountZone(three)
    const items = () => zone('dimensions').findAll('[data-test="zone-item"]')
    const focusedName = () =>
      (document.activeElement as HTMLElement | null)?.querySelector('[data-test="zone-item-name"]')?.textContent
    const press = async (index: number, key: 'ArrowUp' | 'ArrowDown') => {
      const el = items()[index].element as HTMLElement
      el.focus()
      el.dispatchEvent(new KeyboardEvent('keydown', { key, altKey: true, bubbles: true }))
      await flushPromises()
    }

    await press(0, 'ArrowDown')
    expect(zoneNames('dimensions')).toEqual(['下单日期', '区域', '是否已付款'])
    expect(document.activeElement).toBe(items()[1].element)
    expect(focusedName()).toBe('区域')

    await press(1, 'ArrowDown')
    expect(zoneNames('dimensions')).toEqual(['下单日期', '是否已付款', '区域'])
    expect(focusedName()).toBe('区域')

    await press(2, 'ArrowUp')
    expect(zoneNames('dimensions')).toEqual(['下单日期', '区域', '是否已付款'])
    expect(focusedName()).toBe('区域')

    // At the edge nothing moves and focus stays.
    await press(0, 'ArrowUp')
    expect(zoneNames('dimensions')).toEqual(['下单日期', '区域', '是否已付款'])
    expect(focusedName()).toBe('下单日期')
    await press(2, 'ArrowDown')
    expect(zoneNames('dimensions')).toEqual(['下单日期', '区域', '是否已付款'])
    expect(focusedName()).toBe('是否已付款')
  })

  it('moves an item to another zone', async () => {
    mountZone(three)
    await dragItem('dimensions', 0, 'measures')
    expect(value()).toEqual({
      dimensions: [{ fieldId: 102 }, { fieldId: 106 }],
      measures: [{ fieldId: 101, aggregation: 'COUNT_DISTINCT' }],
      filters: [],
    })
  })

  it('lists only the aggregations the field type allows, and switches', async () => {
    mountZone({
      ...emptyFieldZone(),
      measures: [
        { fieldId: 102, aggregation: 'MAX' },
        { fieldId: 102, aggregation: 'MIN' },
      ],
    })
    const select = zone('measures').findAllComponents(ElSelect)[0]
    const options = optionProps(select).map((o) => [o.value, o.disabled])
    expect(options).toEqual([
      ['MIN', true],
      ['MAX', false],
      ['COUNT', false],
      ['COUNT_DISTINCT', false],
    ])
    expect(optionTestIds(select)).toEqual(['agg-MIN', 'agg-MAX', 'agg-COUNT', 'agg-COUNT_DISTINCT'])
    select.vm.$emit('update:modelValue', 'COUNT')
    await nextTick()
    expect(value().measures[0]).toEqual({ fieldId: 102, aggregation: 'COUNT' })
  })

  it('offers a time grain on date dimensions only, and clears it', async () => {
    mountZone(three)
    const grains = zone('dimensions').findAll('[data-test="time-grain-select"]')
    expect(grains).toHaveLength(1)
    const select = zone('dimensions').findAllComponents(ElSelect)[0]
    expect(optionProps(select).map((o) => o.value)).toEqual([
      'DAY',
      'WEEK',
      'MONTH',
      'QUARTER',
      'YEAR',
    ])
    expect(optionTestIds(select)).toEqual([
      'grain-DAY',
      'grain-WEEK',
      'grain-MONTH',
      'grain-QUARTER',
      'grain-YEAR',
    ])
    select.vm.$emit('update:modelValue', 'MONTH')
    await nextTick()
    expect(value().dimensions[1]).toEqual({ fieldId: 102, timeGrain: 'MONTH' })
    select.vm.$emit('update:modelValue', '')
    await nextTick()
    expect(value().dimensions[1]).toEqual({ fieldId: 102 })
  })

  it('shows a hidden field already in the spec by its display name', () => {
    mountZone({ ...emptyFieldZone(), filters: [{ fieldId: 107, operator: 'IS_NULL' }] })
    expect(zoneNames('filters')).toEqual(['原始报文'])
  })
})

describe('FieldZone: validation through the registry', () => {
  it('shows and emits issues where they belong', async () => {
    mountZone()
    expect(emittedIssues.at(-1)?.map((i) => i.path)).toEqual(['dimensions', 'measures'])
    expect(zone('dimensions').get('[data-test="zone-issue"]').text()).toBe('维度必须恰好 1 个')

    await dragField(101, 'dimensions')
    await dragField(104, 'measures')
    expect(emittedIssues.at(-1)).toEqual([])
    expect(wrapper.find('[data-test="zone-issue"]').exists()).toBe(false)

    await dragField(101, 'filters')
    expect(emittedIssues.at(-1)?.map((i) => i.path)).toEqual(['filters[0].values'])
    expect(zone('filters').get('[data-test="item-issue"]').text()).toBe('EQ 需要 1 个值')
  })

  it('shows issues outside the zones on top (e.g. a chart type not registered yet)', () => {
    mountZone(emptyFieldZone(), 'PIE')
    expect(wrapper.get('[data-test="spec-issue"]').text()).toBe('不支持的图表类型')
  })

  it('edits filter operator and values (including string IN multi-select and AND hint for multiple filters)', async () => {
    mountZone({
      dimensions: [{ fieldId: 101 }],
      measures: [{ fieldId: 104, aggregation: 'SUM' }],
      filters: [{ fieldId: 101, operator: 'EQ', values: [] }],
    })
    expect(wrapper.find('[data-test="filter-and-hint"]').exists()).toBe(false)
    expect(emittedIssues.at(-1)?.map((i) => i.path)).toEqual(['filters[0].values'])

    // Switch operator to IN and pick values in the string multi-select -> becomes valid.
    const filterZone = zone('filters')
    filterZone.findComponent(ElSelect).vm.$emit('update:modelValue', 'IN')
    await nextTick()
    expect(value().filters[0]).toEqual({ fieldId: 101, operator: 'IN', values: [] })

    const selects = filterZone.findAllComponents(ElSelect)
    selects[1].vm.$emit('update:modelValue', ['华东', '华北'])
    await nextTick()
    expect(value().filters[0]).toEqual({ fieldId: 101, operator: 'IN', values: ['华东', '华北'] })
    expect(emittedIssues.at(-1)).toEqual([])

    // Adding a second filter shows the AND hint.
    await addByMenu(105, 'filters')
    expect(wrapper.get('[data-test="filter-and-hint"]').text()).toContain('AND')
  })
})
