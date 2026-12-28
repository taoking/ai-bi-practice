// The cross filter switch of a chart (PRD US-64): turning it on and off, excluded charts, why a
// chart cannot be a source, and turning it on again after its dimensions changed.
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { flushPromises, mount, type VueWrapper } from '@vue/test-utils'
import { ElSwitch } from 'element-plus'
import type { ChartSpec, DashboardCrossFilter, QueryResult } from '../../../api/types'
import { savedBarChart, savedTableChart } from '../../../test/fixtures/charts'
import { ApiError } from '../../../api/errors'
import { NOT_GRANTED_NOTICE } from '../../../utils/datasourceAccess'
import { chartSamples } from '../../../test/fixtures/chartSamples'
import { salesDashboard, savedCustomersKpiChart } from '../../../test/fixtures/dashboards'
import { ordersDataset } from '../../../test/fixtures/datasets'
import { barRegionAmount, kpiTarget, lineMonthSeries, tableDetailTruncated } from '../../../test/fixtures/queryResults'
import CrossFilterDialog from '../CrossFilterDialog.vue'

const api = vi.hoisted(() => ({ getDataset: vi.fn() }))
vi.mock('../../../api/endpoints/datasets', () => ({ getDataset: api.getDataset }))

const barFrame = { spec: savedBarChart.spec as ChartSpec, result: barRegionAmount as QueryResult }
const decimalFrame = {
  ...barFrame,
  result: { ...barRegionAmount, columns: [{ ...barRegionAmount.columns[0], dataType: 'DECIMAL' }, barRegionAmount.columns[1]] } as QueryResult,
}
const on: DashboardCrossFilter = { fields: [{ fieldId: 101 }], excludedChartIds: [], stale: false }

let wrapper: VueWrapper
async function mountDialog(props: Record<string, unknown> = {}): Promise<void> {
  wrapper = mount(CrossFilterDialog, {
    props: { chart: salesDashboard.charts[0], crossFilter: null, savedCrossFilter: null, frame: barFrame, charts: salesDashboard.charts, ...props },
    global: { stubs: { teleport: true } },
    attachTo: document.body,
  })
  await flushPromises()
}
const find = (name: string) => wrapper.find(`[data-test="${name}"]`)
const updates = () => (wrapper.emitted('update') ?? []).map(([config]) => config)

beforeEach(() => {
  vi.clearAllMocks()
  api.getDataset.mockResolvedValue(ordersDataset)
})
afterEach(() => {
  wrapper.unmount()
  document.body.innerHTML = ''
})

describe('CrossFilterDialog (US-64)', () => {
  it('is off at first, names the fields it opens, and turns on with the fields of the chart', async () => {
    await mountDialog()
    const toggle = wrapper.getComponent(ElSwitch)
    expect(toggle.props()).toMatchObject({ modelValue: false, disabled: false })
    expect(find('cross-filter-fields').text()).toBe('开启后，查看者能按这些字段过滤其他图表：区域')
    expect(find('cross-filter-targets').exists()).toBe(false)
    toggle.vm.$emit('update:modelValue', true)
    expect(updates()).toEqual([{ fields: [{ fieldId: 101 }], excludedChartIds: [] }])
  })

  it('always opens every dimension of the chart, X axis and series: the backend rejects a part of them', async () => {
    const line = { spec: chartSamples.find((s) => s.sample === 'line-month-series')!.spec, result: lineMonthSeries }
    const fields = [{ fieldId: 102, timeGrain: 'MONTH' }, { fieldId: 101 }]
    await mountDialog({ frame: line })
    expect(find('cross-filter-fields').text()).toContain('下单日期（按月）、区域')
    wrapper.getComponent(ElSwitch).vm.$emit('update:modelValue', true)
    await wrapper.setProps({ crossFilter: { ...on, stale: true } })
    await find('cross-filter-reopen').trigger('click')
    expect(updates()).toEqual([{ fields, excludedChartIds: [] }, { fields, excludedChartIds: [] }])
  })

  it('turns off', async () => {
    await mountDialog({ crossFilter: on })
    wrapper.getComponent(ElSwitch).vm.$emit('update:modelValue', false)
    expect(updates()).toEqual([null])
  })

  it('lists the other charts on the same dataset and excludes the unchecked ones', async () => {
    await mountDialog({ crossFilter: on })
    // Chart 9 is on another dataset, 7 is the chart itself.
    expect(wrapper.findAll('[data-test^="cross-filter-target-"]')).toHaveLength(1)
    await find('cross-filter-target-8').get('input').setValue(false)
    expect(updates()).toEqual([{ ...on, excludedChartIds: [8] }])
    await wrapper.setProps({ crossFilter: { ...on, excludedChartIds: [8] } })
    await find('cross-filter-target-8').get('input').setValue(true)
    expect(updates()[1]).toEqual({ ...on, excludedChartIds: [] })
  })

  it.each([
    ['no data yet', null, '图表还没有取到数据，取到后才能开启'],
    ['a KPI card', { spec: savedCustomersKpiChart.spec, result: kpiTarget }, '指标卡不能作为联动的来源'],
    ['a detail table', { spec: savedTableChart.spec, result: tableDetailTruncated }, '图表没有维度（例如明细表的明细模式），不能作为联动的来源'],
    ['a decimal dimension', decimalFrame, '图表的维度都不能点击：小数字段、没有时间粒度的日期时间字段不支持联动'],
  ])('cannot be turned on for %s, and says why', async (_name, frame, reason) => {
    await mountDialog({ frame })
    expect(wrapper.getComponent(ElSwitch).props('disabled')).toBe(true)
    expect(find('cross-filter-unavailable').text()).toBe(reason)
  })

  it('shows the old and new dimensions once stopped, and turns on again keeping the excluded charts', async () => {
    const stopped = { fields: [{ fieldId: 102, timeGrain: 'MONTH' }], excludedChartIds: [8], stale: true }
    await mountDialog({ crossFilter: stopped })
    // The old field is no longer on the chart: its name comes from the dataset.
    expect(api.getDataset).toHaveBeenCalledWith(1, expect.any(AbortSignal))
    expect(find('cross-filter-old-fields').text()).toBe('原来的维度：下单日期（按月）')
    expect(find('cross-filter-new-fields').text()).toBe('现在的维度：区域')
    await find('cross-filter-reopen').trigger('click')
    const reopened = { fields: [{ fieldId: 101 }], excludedChartIds: [8] }
    expect(updates()).toEqual([reopened])
    await wrapper.setProps({ crossFilter: reopened })
    expect(find('cross-filter-outdated').exists()).toBe(false)
  })

  it('knows from the chart alone that its dimensions changed, before the dashboard says so', async () => {
    await mountDialog({ crossFilter: { ...on, fields: [{ fieldId: 103 }] } })
    expect(find('cross-filter-outdated').exists()).toBe(true)
  })

  it('cannot be turned on again when the chart lost all its dimensions, but can be turned off', async () => {
    await mountDialog({ crossFilter: { ...on, stale: true }, frame: { spec: savedCustomersKpiChart.spec, result: kpiTarget } })
    expect(find('cross-filter-new-fields').text()).toBe('现在的维度：指标卡不能作为联动的来源')
    expect(find('cross-filter-reopen').attributes('disabled')).toBeDefined()
    expect(wrapper.getComponent(ElSwitch).props('disabled')).toBe(false)
  })

  it('falls back to field IDs when the names cannot be loaded', async () => {
    vi.spyOn(console, 'error').mockImplementation(() => {})
    api.getDataset.mockRejectedValue(new Error('offline'))
    await mountDialog({ crossFilter: { ...on, fields: [{ fieldId: 103 }], stale: true } })
    expect(find('cross-filter-old-fields').text()).toBe('原来的维度：字段 #103')
  })
})

describe('CrossFilterDialog: no usage grant for the datasource (US-95)', () => {
  let log: ReturnType<typeof vi.spyOn>
  beforeEach(() => {
    log = vi.spyOn(console, 'error').mockImplementation(() => {})
    api.getDataset.mockRejectedValue(new ApiError(403, { code: 'DATASOURCE_NOT_GRANTED', message: 'x' }))
  })
  afterEach(() => {
    expect(log).not.toHaveBeenCalled()
    log.mockRestore()
  })
  const toggle = () => wrapper.getComponent(ElSwitch)

  it('says why, and cannot be turned on', async () => {
    await mountDialog()
    expect(find('not-granted').text()).toContain(NOT_GRANTED_NOTICE)
    expect(toggle().props('disabled')).toBe(true)
  })

  it('still excludes charts and turns off', async () => {
    await mountDialog({ crossFilter: on, savedCrossFilter: on })
    await find('cross-filter-target-8').get('input').setValue(false)
    expect(toggle().props('disabled')).toBe(false)
    toggle().vm.$emit('update:modelValue', false)
    expect(updates()).toEqual([{ ...on, excludedChartIds: [8] }, null])
  })

  it('turned off by mistake: brings back what is saved, not what the chart offers now', async () => {
    const saved = { fields: [{ fieldId: 103 }], excludedChartIds: [8], stale: true }
    await mountDialog({ savedCrossFilter: saved })
    expect(toggle().props('disabled')).toBe(false)
    expect(find('cross-filter-fields').text()).toBe('开启后，查看者能按这些字段过滤其他图表：字段 #103')
    toggle().vm.$emit('update:modelValue', true)
    expect(updates()).toEqual([saved])
  })

  it('brings back what is saved even when the chart has no data or no dimensions now', async () => {
    await mountDialog({ savedCrossFilter: on, frame: null })
    expect(toggle().props('disabled')).toBe(false)
    expect(find('cross-filter-unavailable').exists()).toBe(false)
  })

  it('cannot be reopened for the current dimensions', async () => {
    const stopped = { ...on, fields: [{ fieldId: 103 }], stale: true }
    await mountDialog({ crossFilter: stopped, savedCrossFilter: stopped })
    expect(find('cross-filter-reopen').attributes('disabled')).toBeDefined()
  })

  it('asks again for the next chart', async () => {
    await mountDialog()
    await wrapper.setProps({ chart: null })
    api.getDataset.mockResolvedValue(ordersDataset)
    await wrapper.setProps({ chart: salesDashboard.charts[0] })
    await flushPromises()
    expect(find('not-granted').exists()).toBe(false)
    expect(toggle().props('disabled')).toBe(false)
  })
})

describe('CrossFilterDialog: excluded charts the user may not see (#644, US-98)', () => {
  const hidden = { ...salesDashboard.charts[0], id: 30, accessible: false, name: null, chartType: null, datasetId: null }
  const charts = [...salesDashboard.charts, hidden]

  it.each([['with', true], ['without', false]])('stay excluded %s a grant when the others change, are not listed', async (_name, granted) => {
    if (!granted) api.getDataset.mockRejectedValue(new ApiError(403, { code: 'DATASOURCE_NOT_GRANTED', message: 'x' }))
    const config = { ...on, excludedChartIds: [30] }
    await mountDialog({ crossFilter: config, savedCrossFilter: config, charts })
    expect(find('cross-filter-target-30').exists()).toBe(false)
    await find('cross-filter-target-8').get('input').setValue(false)
    expect(updates()).toEqual([{ ...on, excludedChartIds: [30, 8] }])
  })

  it.each([
    ['with', true, [30]],
    ['without', false, [30, 8]],
  ])('stay excluded %s a grant when it is turned off and on', async (_name, granted, excludedChartIds) => {
    if (!granted) api.getDataset.mockRejectedValue(new ApiError(403, { code: 'DATASOURCE_NOT_GRANTED', message: 'x' }))
    await mountDialog({ crossFilter: null, savedCrossFilter: { ...on, excludedChartIds: [30, 8] }, charts })
    wrapper.getComponent(ElSwitch).vm.$emit('update:modelValue', true)
    expect(updates()).toEqual([expect.objectContaining({ fields: on.fields, excludedChartIds })])
  })
})
