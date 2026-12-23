// The chart editor with the pivot table in its registry (#440 registers it in the app): type
// switching, zones, sorts and switches in the config panel, and that the app does not offer it yet.
import { afterEach, describe, expect, it, vi } from 'vitest'
import { mount, type VueWrapper } from '@vue/test-utils'
import { ElMessage } from 'element-plus'
import type { ChartSpec, PivotChartSpec, TableChartSpec } from '../../../api/types'
import ConfigPanel from '../../../components/editor/ConfigPanel.vue'
import FieldZone from '../../../components/editor/FieldZone.vue'
import { applyZoneValue, newSpec, zonesOf, zoneValueOf } from '../../../components/editor/specDraft'
import { ordersDataset } from '../../../test/fixtures/datasets'
import { chartTypes } from '../../index'
import { withPivot } from './registry'

const fields = ordersDataset.fields

const pivot: PivotChartSpec = {
  specVersion: 1,
  datasetId: 1,
  chartType: 'PIVOT',
  dimensions: [{ fieldId: 101 }],
  series: [{ fieldId: 102, timeGrain: 'MONTH' }],
  measures: [{ fieldId: 104, aggregation: 'SUM' }],
  sorts: [{ fieldId: 102, direction: 'DESC' }],
}

let wrapper: VueWrapper
let emitted: ChartSpec[]

function mountPanel(spec: ChartSpec, registry = withPivot): void {
  emitted = []
  wrapper = mount(ConfigPanel, {
    attachTo: document.body,
    props: {
      spec,
      fields,
      issues: [],
      registry,
      'onUpdate:spec': (next: ChartSpec) => {
        emitted.push(next)
        return wrapper.setProps({ spec: next })
      },
    },
  })
}

const texts = (selector: string) => wrapper.findAll(selector).map((n) => n.text())

afterEach(() => {
  wrapper?.unmount()
  vi.restoreAllMocks()
})

it('is not offered in the app yet', () => {
  mountPanel(newSpec(1), chartTypes)
  expect(wrapper.find('[data-test="type-BAR"]').exists()).toBe(true)
  expect(wrapper.find('[data-test="type-PIVOT"]').exists()).toBe(false)
  expect(wrapper.text()).not.toContain('透视表')
  expect(chartTypes.validate(pivot, { fieldsOf: () => fields }).map((i) => `${i.path} ${i.reason}`)).toEqual([
    'chartType INVALID_STRUCTURE',
  ])
})

it('switching from a table lists what was dropped', async () => {
  const table: TableChartSpec = {
    specVersion: 1,
    datasetId: 1,
    chartType: 'TABLE',
    mode: 'AGGREGATE',
    dimensions: [101, 102, 103, 106, 108, 105].map((fieldId) => ({ fieldId })),
    measures: [{ fieldId: 104, aggregation: 'SUM' }],
    sorts: [{ fieldId: 104, aggregation: 'SUM', direction: 'DESC' }],
  }
  mountPanel(table)
  await wrapper.get('[data-test="type-PIVOT"] input').setValue(true)
  expect(emitted.at(-1)).toMatchObject({ chartType: 'PIVOT', series: [{ fieldId: 106 }, { fieldId: 108 }] })
  expect(wrapper.get('[data-test="dropped-notice"]').text()).toContain('已切换为透视表，去掉了 2 项')
  expect(texts('[data-test="dropped-item"]')).toEqual(['维度「数量」', '排序「金额（求和）」'])
})

it('switching to a KPI card names the rows and columns as the pivot table does', async () => {
  mountPanel(pivot)
  await wrapper.get('[data-test="type-KPI"] input').setValue(true)
  expect(texts('[data-test="dropped-item"]')).toEqual(['行「区域」', '列「下单日期（按月）」', '排序「下单日期」'])
})

describe('config panel', () => {
  it('has the total and subtotal switches, on by default, and the page size', async () => {
    mountPanel(pivot)
    const switches = () => wrapper.findAll('[data-test="style-options"] .el-switch')
    expect(texts('.config-panel__label')).toEqual(['行总计（最右列）', '列总计（最下一行）', '右下角总计', '行维度小计', '每页行数'])
    expect(switches().map((s) => s.classes('is-checked'))).toEqual([true, true, true, true])

    await wrapper.get('[data-test="option-showSubtotals"] .el-switch').trigger('click')
    expect(emitted.at(-1)?.options).toEqual({ showSubtotals: false })
    await wrapper.get('[data-test="option-pageSize-100"] input').setValue(true)
    expect(emitted.at(-1)?.options).toEqual({ showSubtotals: false, pageSize: 100 })
  })

  it('counts sorts up to 5 and shows the default limit', () => {
    mountPanel(pivot)
    expect(wrapper.get('[data-test="sort-add"]').text()).toBe('添加排序（1/5）')
    expect(wrapper.get('[data-test="limit-input"]').attributes('placeholder')).toContain('默认 10000')
  })
})

describe('field zone', () => {
  it('shows 行, 列, 度量 and refuses a field that is already on the other side', async () => {
    const warning = vi.spyOn(ElMessage, 'warning').mockImplementation((() => {}) as never)
    const zones = zonesOf(pivot, withPivot)
    expect(zones.map((z) => z.label)).toEqual(['行', '列', '度量', '筛选'])
    wrapper = mount(FieldZone, {
      props: { modelValue: zoneValueOf(pivot), fields, datasetId: 1, chartType: 'PIVOT', registry: withPivot, zones },
    })
    expect(wrapper.emitted('issues')).toEqual([[[]]])
    wrapper.getComponent({ name: 'FieldPanel' }).vm.$emit('add', 101, 'series')
    expect(warning).toHaveBeenCalledWith('「区域」已在「行」区')
    expect(wrapper.emitted('update:modelValue')).toBeUndefined()
  })

  it('dragging an item to another zone is refused in the same words', async () => {
    const warning = vi.spyOn(ElMessage, 'warning').mockImplementation((() => {}) as never)
    const counted: PivotChartSpec = { ...pivot, measures: [{ fieldId: 101, aggregation: 'COUNT_DISTINCT' }] }
    wrapper = mount(FieldZone, {
      props: {
        modelValue: zoneValueOf(counted), fields, datasetId: 1, chartType: 'PIVOT', registry: withPivot,
        zones: zonesOf(counted, withPivot),
      },
    })
    const zone = (key: string) => wrapper.findAllComponents({ name: 'ChannelZone' }).find((z) => z.props('zone') === key)!
    zone('measures').vm.$emit('item-dragstart', 0)
    zone('series').vm.$emit('drop', undefined)
    expect(warning).toHaveBeenCalledWith('「区域」已在「行」区')
    expect(wrapper.emitted('update:modelValue')).toBeUndefined()
  })

  it('removing a column drops its sort', () => {
    const { spec, dropped } = applyZoneValue(pivot, { ...zoneValueOf(pivot), series: [] }, zonesOf(pivot, withPivot))
    expect(spec).toMatchObject({ series: [], sorts: [] })
    expect(dropped).toEqual(['sorts[0]'])
  })
})
