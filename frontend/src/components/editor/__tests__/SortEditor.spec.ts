import { afterEach, describe, expect, it } from 'vitest'
import { nextTick } from 'vue'
import { mount, type VueWrapper } from '@vue/test-utils'
import { ElOption, ElSelect } from 'element-plus'
import type { BarChartSpec, ChartSpec, PivotChartSpec, Sort, TableChartSpec } from '../../../api/types'
import type { SpecIssue } from '../../../spec/validate'
import { ordersDataset } from '../../../test/fixtures/datasets'
import SortEditor from '../SortEditor.vue'

const fields = ordersDataset.fields

const barSpec: BarChartSpec = {
  specVersion: 1,
  datasetId: 1,
  chartType: 'BAR',
  dimensions: [{ fieldId: 101 }],
  series: [{ fieldId: 102, timeGrain: 'MONTH' }],
  measures: [
    { fieldId: 104, aggregation: 'SUM' },
    { fieldId: 105, aggregation: 'AVG' },
  ],
  sorts: [],
}

const detailSpec: TableChartSpec = {
  specVersion: 1,
  datasetId: 1,
  chartType: 'TABLE',
  mode: 'DETAIL',
  columns: [{ fieldId: 101 }, { fieldId: 102 }, { fieldId: 107 }, { fieldId: 108 }],
  sorts: [],
}

let wrapper: VueWrapper
let emitted: Sort[][]

function mountSort(spec: ChartSpec, issues: SpecIssue[] = [], readonly = false): VueWrapper {
  emitted = []
  wrapper = mount(SortEditor, {
    attachTo: document.body,
    props: {
      spec,
      fields,
      issues,
      readonly,
      'onUpdate:sorts': (next: Sort[]) => {
        emitted.push(next)
        return wrapper.setProps({ spec: { ...spec, sorts: next } as ChartSpec })
      },
    },
  })
  return wrapper
}

afterEach(() => {
  wrapper?.unmount()
  document.body.innerHTML = ''
})

describe('SortEditor (US-52)', () => {
  it('adds up to 3 sort keys across dimensions, series and measures, toggles direction, reorders and removes', async () => {
    mountSort(barSpec)
    expect(wrapper.find('[data-test="sort-empty"]').exists()).toBe(true)

    const addBtn = () => wrapper.get('[data-test="sort-add"]')
    await addBtn().trigger('click')
    expect(emitted.at(-1)).toEqual([{ fieldId: 101, direction: 'ASC' }])

    await addBtn().trigger('click')
    expect(emitted.at(-1)).toEqual([
      { fieldId: 101, direction: 'ASC' },
      { fieldId: 102, direction: 'ASC' },
    ])

    await addBtn().trigger('click')
    expect(emitted.at(-1)).toEqual([
      { fieldId: 101, direction: 'ASC' },
      { fieldId: 102, direction: 'ASC' },
      { fieldId: 104, aggregation: 'SUM', direction: 'DESC' },
    ])

    // Max 3 sort keys reached -> add button disabled.
    expect(addBtn().attributes('disabled')).toBeDefined()

    // Switch direction of the first sort to DESC.
    await wrapper.findAll('[data-test="sort-item"]')[0].get('[data-test="sort-dir-DESC"] input').setValue(true)
    expect(emitted.at(-1)?.[0]).toEqual({ fieldId: 101, direction: 'DESC' })

    // Move the second sort up.
    await wrapper.findAll('[data-test="sort-item"]')[1].get('[data-test="sort-up"]').trigger('click')
    expect(emitted.at(-1)?.map((s) => s.fieldId)).toEqual([102, 101, 104])

    // Change the first sort to another available candidate (105:AVG).
    wrapper.findAllComponents(ElSelect)[0].vm.$emit('update:modelValue', '105:AVG')
    await nextTick()
    expect(emitted.at(-1)?.[0]).toEqual({ fieldId: 105, aggregation: 'AVG', direction: 'ASC' })

    // Remove the middle sort.
    await wrapper.findAll('[data-test="sort-item"]')[1].get('[data-test="sort-remove"]').trigger('click')
    expect(emitted.at(-1)?.map((s) => s.fieldId)).toEqual([105, 104])
  })

  it('excludes UNKNOWN columns from DETAIL mode candidates (US-52, R19)', async () => {
    mountSort({ ...detailSpec, sorts: [{ fieldId: 101, direction: 'ASC' }] })
    const options = wrapper.getComponent(ElSelect).findAllComponents(ElOption).map((o) => o.props('label'))
    expect(options).toEqual(['区域', '下单日期', '备注'])
    expect(options).not.toContain('原始报文')
  })

  it('highlights invalid sort keys and shows their validation issues', () => {
    const broken: BarChartSpec = {
      ...barSpec,
      measures: [{ fieldId: 105, aggregation: 'AVG' }],
      sorts: [{ fieldId: 104, aggregation: 'SUM', direction: 'DESC' }],
    }
    mountSort(broken, [{ path: 'sorts[0]', reason: 'SORT_KEY_INVALID', message: '排序键必须是已选的维度、度量或明细列' }])
    expect(wrapper.get('[data-test="sort-item"]').classes()).toContain('has-issue')
    expect(wrapper.get('[data-test="sort-item-issue"]').text()).toBe('排序键必须是已选的维度、度量或明细列')
    const labels = wrapper.getComponent(ElSelect).findAllComponents(ElOption).map((o) => o.props('label'))
    expect(labels[0]).toBe('金额（求和）（已失效）')
  })

  describe('pivot tables (US-53)', () => {
    const pivotSpec: PivotChartSpec = {
      specVersion: 1,
      datasetId: 1,
      chartType: 'PIVOT',
      dimensions: [{ fieldId: 101 }, { fieldId: 108 }, { fieldId: 106 }],
      series: [{ fieldId: 102, timeGrain: 'MONTH' }, { fieldId: 103, timeGrain: 'YEAR' }],
      measures: [{ fieldId: 104, aggregation: 'SUM' }],
      sorts: [],
    }

    it('adds one key per row and column dimension, up to 5, and never a measure', async () => {
      mountSort(pivotSpec)
      expect(wrapper.get('[data-test="sort-empty"]').text()).toBe('未设置的行、列维度都按升序排列')
      const addBtn = () => wrapper.get('[data-test="sort-add"]')
      expect(addBtn().text()).toBe('添加排序（0/5）')
      for (let i = 0; i < 5; i++) await addBtn().trigger('click')
      expect(emitted.at(-1)).toEqual([101, 108, 106, 102, 103].map((fieldId) => ({ fieldId, direction: 'ASC' })))
      expect(addBtn().attributes('disabled')).toBeDefined()

      const labels = wrapper.findAllComponents(ElSelect)[0].findAllComponents(ElOption).map((o) => o.props('label'))
      expect(labels).toEqual(['区域', '备注', '是否已付款', '下单日期（按月）', '创建时间（按年）'])
    })

    it('has no ordering controls: the keys only set directions', async () => {
      mountSort({ ...pivotSpec, sorts: [{ fieldId: 101, direction: 'ASC' }, { fieldId: 102, direction: 'ASC' }] })
      expect(wrapper.find('[data-test="sort-up"]').exists()).toBe(false)
      expect(wrapper.find('[data-test="sort-down"]').exists()).toBe(false)
      await wrapper.findAll('[data-test="sort-item"]')[1].get('[data-test="sort-dir-DESC"] input').setValue(true)
      expect(emitted.at(-1)).toEqual([{ fieldId: 101, direction: 'ASC' }, { fieldId: 102, direction: 'DESC' }])
    })
  })

  it('hides mutation controls in readonly mode', () => {
    mountSort({ ...barSpec, sorts: [{ fieldId: 101, direction: 'ASC' }] }, [], true)
    expect(wrapper.find('[data-test="sort-add"]').exists()).toBe(false)
    expect(wrapper.find('[data-test="sort-remove"]').exists()).toBe(false)
    expect(wrapper.getComponent(ElSelect).props('disabled')).toBe(true)
  })
})
