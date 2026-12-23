// The chart editor's config panel (#146, US-50): type switching with the dropped-item notice
// between all four types, the missing-channel hint, table modes, style options (US-42～US-45) and
// the save button's disabled reasons.
import { afterEach, describe, expect, it } from 'vitest'
import { mount, type VueWrapper } from '@vue/test-utils'
import { ElInputNumber } from 'element-plus'
import type { ChartSpec, ChartType } from '../../../api/types'
import type { SpecIssue } from '../../../spec/validate'
import { ordersDataset } from '../../../test/fixtures/datasets'
import ConfigPanel from '../ConfigPanel.vue'

const fields = ordersDataset.fields

/** One spec per type, each with something the other types cannot keep. */
const SOURCES: Record<ChartType, ChartSpec> = {
  BAR: {
    specVersion: 1,
    datasetId: 1,
    chartType: 'BAR',
    dimensions: [{ fieldId: 101 }],
    measures: [
      { fieldId: 104, aggregation: 'SUM' },
      { fieldId: 105, aggregation: 'SUM' },
    ],
    series: [],
    sorts: [{ fieldId: 105, aggregation: 'SUM', direction: 'DESC' }],
    limit: 10,
    options: { orientation: 'HORIZONTAL', stacking: 'STACKED', showLegend: false, showLabels: true },
  },
  LINE: {
    specVersion: 1,
    datasetId: 1,
    chartType: 'LINE',
    dimensions: [{ fieldId: 102, timeGrain: 'MONTH' }],
    series: [{ fieldId: 101 }],
    measures: [{ fieldId: 104, aggregation: 'SUM' }],
    sorts: [{ fieldId: 102, direction: 'ASC' }],
    options: { area: true, stacked: true, smooth: true, showPoints: false, showLegend: false },
  },
  TABLE: {
    specVersion: 1,
    datasetId: 1,
    chartType: 'TABLE',
    mode: 'AGGREGATE',
    columns: [],
    dimensions: [{ fieldId: 101 }, { fieldId: 102 }, { fieldId: 106 }],
    measures: [
      { fieldId: 104, aggregation: 'SUM' },
      { fieldId: 105, aggregation: 'AVG' },
    ],
    sorts: [{ fieldId: 106, direction: 'ASC' }],
    limit: 50,
    options: { pageSize: 100 },
  },
  KPI: {
    specVersion: 1,
    datasetId: 1,
    chartType: 'KPI',
    measures: [{ fieldId: 104, aggregation: 'SUM' }],
    filters: [{ fieldId: 106, operator: 'EQ', values: [true] }],
    limit: 1,
    options: { target: 100 },
  },
  PIE: {
    specVersion: 1,
    datasetId: 1,
    chartType: 'PIE',
    dimensions: [{ fieldId: 101 }],
    measures: [{ fieldId: 105, aggregation: 'SUM' }],
    filters: [{ fieldId: 106, operator: 'EQ', values: [true] }],
    limit: 50,
    options: { donut: true, showPercent: false },
  },
  PIVOT: {
    specVersion: 1,
    datasetId: 1,
    chartType: 'PIVOT',
    dimensions: [{ fieldId: 101 }],
    series: [{ fieldId: 102, timeGrain: 'MONTH' }],
    measures: [{ fieldId: 104, aggregation: 'SUM' }],
    sorts: [{ fieldId: 101, direction: 'DESC' }],
    options: { showSubtotals: false, pageSize: 50 },
  },
}

/** Dropped items listed for each switch (US-50 rules, #101 / #104 / #185); no entry = nothing dropped. */
const DROPPED: Partial<Record<string, string[]>> = {
  'BAR→KPI': ['度量「数量（求和）」', 'X 轴「区域」', '排序「数量（求和）」'],
  'BAR→PIE': ['度量「数量（求和）」', '排序「数量（求和）」'],
  'LINE→KPI': ['X 轴「下单日期（按月）」', '系列「区域」', '排序「下单日期」'],
  'LINE→PIE': ['系列「区域」', '排序「下单日期」'],
  'TABLE→BAR': ['维度「下单日期」', '维度「是否已付款」', '排序「是否已付款」'],
  'TABLE→LINE': ['维度「下单日期」', '维度「是否已付款」', '排序「是否已付款」'],
  'TABLE→KPI': ['度量「数量（平均值）」', '维度「区域」', '维度「下单日期」', '维度「是否已付款」', '排序「是否已付款」'],
  'TABLE→PIE': ['维度「下单日期」', '维度「是否已付款」', '度量「数量（平均值）」', '排序「是否已付款」'],
  'PIE→KPI': ['维度「区域」'],
  'BAR→PIVOT': ['排序「数量（求和）」'],
  'PIVOT→KPI': ['行「区域」', '列「下单日期（按月）」', '排序「区域」'],
  'PIVOT→PIE': ['列「下单日期（按月）」', '排序「区域」'],
}

/** What the switched-to type is missing (`missing-channel`), when anything. */
const MISSING: Partial<Record<string, string[]>> = {
  'KPI→BAR': ['「X 轴」还需要 1 个字段'],
  'KPI→LINE': ['「X 轴」还需要 1 个字段'],
  'KPI→PIE': ['「维度」还需要 1 个字段'],
  'KPI→PIVOT': ['「行」还需要 1 个字段'],
}

const TYPES = Object.keys(SOURCES) as ChartType[]
const SWITCHES = TYPES.flatMap((from) => TYPES.filter((to) => to !== from).map((to) => [from, to] as const))

let wrapper: VueWrapper
let emitted: ChartSpec[]

function mountPanel(spec: ChartSpec, issues: SpecIssue[] = []): VueWrapper {
  emitted = []
  wrapper = mount(ConfigPanel, {
    attachTo: document.body,
    props: {
      spec,
      fields,
      issues,
      'onUpdate:spec': (next: ChartSpec) => {
        emitted.push(next)
        return wrapper.setProps({ spec: next })
      },
    },
  })
  return wrapper
}

afterEach(() => wrapper?.unmount())

const texts = (selector: string) => wrapper.findAll(selector).map((n) => n.text())
const last = () => emitted[emitted.length - 1]

async function pick(selector: string): Promise<void> {
  await wrapper.get(`${selector} input`).setValue(true)
}

describe('type picker', () => {
  it('lists every registered type in registry order', () => {
    mountPanel(SOURCES.BAR)
    expect(wrapper.findAll('[data-test^="type-"]:not([data-test="type-picker"])').map((n) => n.attributes('data-test'))).toEqual([
      'type-BAR',
      'type-LINE',
      'type-TABLE',
      'type-KPI',
      'type-PIE',
      'type-PIVOT',
    ])
    expect(wrapper.get('[data-test="type-BAR"]').text()).toBe('柱状图')
    expect(wrapper.get('[data-test="type-PIE"]').text()).toBe('饼图')
  })

  it.each(SWITCHES)('%s → %s: lists each dropped item, and what is missing', async (from, to) => {
    mountPanel(SOURCES[from])
    await pick(`[data-test="type-${to}"]`)

    expect(last().chartType).toBe(to)
    const dropped = DROPPED[`${from}→${to}`]
    if (dropped) {
      expect(wrapper.get('[data-test="dropped-notice"]').text()).toContain(`去掉了 ${dropped.length} 项`)
      expect(texts('[data-test="dropped-item"]')).toEqual(dropped)
    } else {
      expect(wrapper.find('[data-test="dropped-notice"]').exists()).toBe(false)
    }
    expect(texts('[data-test="save-reason"]')).toEqual(MISSING[`${from}→${to}`] ?? [])
  })

  it.each(SWITCHES)('%s → %s: limit is not carried over nor reported; filters are carried', async (from, to) => {
    mountPanel(SOURCES[from])
    await pick(`[data-test="type-${to}"]`)
    expect(last()).not.toHaveProperty('limit')
    expect(texts('[data-test="dropped-item"]').join()).not.toMatch(/limit|条数/)
    expect(last().filters ?? []).toEqual(SOURCES[from].filters ?? [])
  })

  it('carries "显示图例" between bar and line only, other style options go back to defaults', async () => {
    mountPanel(SOURCES.BAR)
    await pick('[data-test="type-LINE"]')
    expect(last().options).toEqual({ area: false, stacked: false, smooth: false, showPoints: true, showLegend: false })
    await pick('[data-test="type-TABLE"]')
    expect(last().options).toEqual({ pageSize: 20 })
    await pick('[data-test="type-BAR"]')
    expect(last().options).toEqual({ orientation: 'VERTICAL', stacking: 'GROUPED', showLegend: true, showLabels: false })
  })

  it('picking the current type changes nothing', async () => {
    mountPanel(SOURCES.BAR)
    await pick('[data-test="type-BAR"]')
    expect(emitted).toEqual([])
  })

  it('the notice is replaced by the next switch and can be closed', async () => {
    mountPanel(SOURCES.TABLE)
    await pick('[data-test="type-KPI"]')
    expect(texts('[data-test="dropped-item"]')).toHaveLength(5)
    await pick('[data-test="type-BAR"]')
    expect(wrapper.find('[data-test="dropped-notice"]').exists()).toBe(false)

    mountPanel(SOURCES.TABLE)
    await pick('[data-test="type-KPI"]')
    await wrapper.get('[data-test="dropped-notice"] .el-alert__close-btn').trigger('click')
    expect(wrapper.find('[data-test="dropped-notice"]').exists()).toBe(false)
  })
})

describe('table mode', () => {
  it('is offered for the table only', () => {
    mountPanel(SOURCES.BAR)
    expect(wrapper.find('[data-test="mode-picker"]').exists()).toBe(false)
    mountPanel(SOURCES.TABLE)
    expect(texts('[data-test="mode-picker"] .el-radio-button')).toEqual(['明细', '汇总'])
  })

  it('switching mode moves fields and lists what was dropped', async () => {
    mountPanel({ ...SOURCES.TABLE, sorts: [{ fieldId: 104, aggregation: 'SUM', direction: 'DESC' }] } as ChartSpec)
    await pick('[data-test="mode-DETAIL"]')
    expect(last()).toMatchObject({
      mode: 'DETAIL',
      columns: [{ fieldId: 101 }, { fieldId: 102 }, { fieldId: 106 }, { fieldId: 104 }, { fieldId: 105 }],
      dimensions: [],
      measures: [],
      sorts: [],
    })
    expect(wrapper.get('[data-test="dropped-notice"]').text()).toContain('已切换为明细模式，去掉了 1 项')
    expect(texts('[data-test="dropped-item"]')).toEqual(['排序「金额（求和）」'])

    await wrapper.setProps({ spec: { ...last(), columns: [{ fieldId: 101 }, { fieldId: 107 }] } as ChartSpec })
    await pick('[data-test="mode-AGGREGATE"]')
    expect(last()).toMatchObject({ mode: 'AGGREGATE', dimensions: [{ fieldId: 101 }], columns: [] })
    expect(texts('[data-test="dropped-item"]')).toEqual(['列「原始报文」'])
  })
})

describe('style options (US-42～US-46)', () => {
  it.each([
    ['BAR', ['orientation', 'stacking', 'showLegend', 'showLabels']],
    ['LINE', ['area', 'stacked', 'smooth', 'showPoints', 'showLegend']],
    ['TABLE', ['pageSize']],
    ['KPI', ['target']],
    ['PIE', ['donut', 'showPercent']],
  ] as const)('%s shows its options', (type, keys) => {
    mountPanel(SOURCES[type])
    const shown = wrapper.findAll('[data-test^="option-"]').map((n) => n.attributes('data-test'))
    expect(shown.filter((t) => !/^option-\w+-/.test(t ?? ''))).toEqual(keys.map((k) => `option-${k}`))
  })

  it('line: "堆叠" only for areas', async () => {
    mountPanel(SOURCES.LINE)
    expect(wrapper.find('[data-test="option-stacked"]').exists()).toBe(true)
    await pick('[data-test="option-area-false"]')
    expect(last().options).toMatchObject({ area: false })
    expect(wrapper.find('[data-test="option-stacked"]').exists()).toBe(false)
  })

  it('bar: choices and switches set the option', async () => {
    mountPanel(SOURCES.BAR)
    await pick('[data-test="option-orientation-VERTICAL"]')
    expect(last().options).toMatchObject({ orientation: 'VERTICAL', stacking: 'STACKED' })
    await wrapper.get('[data-test="option-showLegend"] .el-switch').trigger('click')
    expect(last().options).toMatchObject({ showLegend: true })
  })

  it('table: page size', async () => {
    mountPanel(SOURCES.TABLE)
    await pick('[data-test="option-pageSize-50"]')
    expect(last().options).toEqual({ pageSize: 50 })
  })

  it('KPI: the target is a number, or null when cleared', async () => {
    mountPanel(SOURCES.KPI)
    const input = wrapper.getComponent(ElInputNumber)
    expect(input.props('modelValue')).toBe(100)
    input.vm.$emit('update:modelValue', 80.5)
    expect(last().options).toEqual({ target: 80.5 })
    input.vm.$emit('update:modelValue', null)
    expect(last().options).toEqual({ target: null })
  })

  it('PIE: donut choice and showPercent switch set the options; sort editor hidden and default limit 50', async () => {
    mountPanel(SOURCES.PIE)
    expect(wrapper.find('[data-test="sort-section"]').exists()).toBe(false)
    expect(wrapper.get('[data-test="limit-input"]').attributes('placeholder')).toContain('默认 50')
    await pick('[data-test="option-donut-false"]')
    expect(last().options).toMatchObject({ donut: false, showPercent: false })
    await wrapper.get('[data-test="option-showPercent"] .el-switch').trigger('click')
    expect(last().options).toMatchObject({ donut: false, showPercent: true })
  })
})

describe('save button', () => {
  const issue = (path: string, message: string): SpecIssue => ({ path, reason: 'CHANNEL_COUNT', message })

  it('is enabled for a valid spec and emits save', async () => {
    mountPanel(SOURCES.BAR)
    const button = wrapper.get('[data-test="save"]')
    expect(button.attributes('disabled')).toBeUndefined()
    expect(wrapper.find('[data-test="save-blocked"]').exists()).toBe(false)
    await button.trigger('click')
    expect(wrapper.emitted('save')).toHaveLength(1)
  })

  it('is disabled while the spec has issues, stating missing channels once in channel wording', async () => {
    mountPanel(
      { ...SOURCES.BAR, dimensions: [] } as ChartSpec,
      [
        issue('dimensions', '维度必须恰好 1 个'),
        { path: 'filters[0].values', reason: 'VALUE_COUNT', message: 'EQ 需要 1 个值' },
        { path: 'filters[1].values', reason: 'VALUE_COUNT', message: 'EQ 需要 1 个值' },
      ],
    )
    const button = wrapper.get('[data-test="save"]')
    expect(button.attributes('disabled')).toBeDefined()
    expect(texts('[data-test="save-reason"]')).toEqual(['「X 轴」还需要 1 个字段', 'EQ 需要 1 个值'])
    await button.trigger('click')
    expect(wrapper.emitted('save')).toBeUndefined()
  })
})

describe('sort editor and row limit (US-52)', () => {
  it('shows sort editor for BAR/LINE/TABLE and hides it for KPI', () => {
    mountPanel(SOURCES.BAR)
    expect(wrapper.find('[data-test="sort-section"]').exists()).toBe(true)
    wrapper.unmount()

    mountPanel(SOURCES.KPI)
    expect(wrapper.find('[data-test="sort-section"]').exists()).toBe(false)
  })

  it('edits row limit and displays limit validation errors', async () => {
    mountPanel(SOURCES.BAR)
    const input = wrapper.get('[data-test="limit-input"]')
    expect((input.element as HTMLInputElement).value).toBe('10')

    await input.setValue('250')
    expect(last().limit).toBe(250)

    await input.setValue('')
    expect(last()).not.toHaveProperty('limit')

    await input.setValue('10001')
    expect(last().limit).toBe(10001)
    await wrapper.setProps({
      issues: [{ path: 'limit', reason: 'LIMIT_EXCEEDED', message: 'limit 不能超过 10000' }],
    })
    expect(wrapper.get('[data-test="limit-issue"]').text()).toBe('limit 不能超过 10000')
  })

  it('shows external dropped notice and hides save button in readonly mode', async () => {
    wrapper = mount(ConfigPanel, {
      attachTo: document.body,
      props: {
        spec: SOURCES.BAR,
        fields,
        issues: [],
        externalNotice: { title: '字段变动，去掉了 1 项：', items: ['排序「金额（求和）」'] },
        readonly: true,
      },
    })
    expect(wrapper.get('[data-test="dropped-notice"]').text()).toContain('字段变动，去掉了 1 项')
    expect(texts('[data-test="dropped-item"]')).toEqual(['排序「金额（求和）」'])
    expect(wrapper.find('[data-test="save"]').exists()).toBe(false)
    await wrapper.get('[data-test="dropped-notice"] .el-alert__close-btn').trigger('click')
    expect(wrapper.emitted('clear-notice')).toHaveLength(1)
  })
})
