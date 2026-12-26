import { afterEach, describe, expect, it } from 'vitest'
import { mount, type VueWrapper } from '@vue/test-utils'
import type { Dataset, ReportTemplate, ReportTextContent } from '../../api/types'
import { analyzeTemplateParents } from '../parents'
import ReportCellPanel from '../ReportCellPanel.vue'

const SALES_DATASET: Dataset = {
  id: 1,
  name: 'sales_orders',
  kind: 'TABLE',
  datasourceId: 10,
  datasourceName: '示例库',
  datasourceType: 'POSTGRESQL',
  ownerId: 2,
  ownerName: '编辑者',
  version: 1,
  createdAt: '2026-12-01T00:00:00Z',
  updatedAt: '2026-12-01T00:00:00Z',
  fields: [
    { id: 101, columnName: 'order_id', displayName: '订单号', dataType: 'STRING', role: 'DIMENSION', ordinal: 1, hidden: false },
    { id: 102, columnName: 'order_date', displayName: '日期', dataType: 'DATE', role: 'DIMENSION', ordinal: 2, hidden: false },
    { id: 105, columnName: 'city', displayName: '城市', dataType: 'STRING', role: 'DIMENSION', ordinal: 3, hidden: false },
    { id: 107, columnName: 'customer_name', displayName: '客户', dataType: 'STRING', role: 'DIMENSION', ordinal: 4, hidden: false },
    { id: 110, columnName: 'amount', displayName: '金额', dataType: 'DECIMAL', role: 'MEASURE', defaultAggregation: 'SUM', ordinal: 5, hidden: false },
  ],
}

let wrapper: VueWrapper

function mountCellPanel(
  template: ReportTemplate,
  selection: { row: number; column: number },
  opts: { readonly?: boolean; datasetsById?: Map<number, Dataset> } = {},
): VueWrapper {
  wrapper = mount(ReportCellPanel, {
    props: {
      template,
      selection,
      readonly: opts.readonly ?? false,
      parentAnalysis: analyzeTemplateParents(template),
      datasetsById: opts.datasetsById ?? new Map([[1, SALES_DATASET]]),
      datasetNotGrantedIds: new Set<number>(),
    },
    attachTo: document.body,
  })
  return wrapper
}

afterEach(() => {
  wrapper?.unmount()
  document.body.innerHTML = ''
})

describe('ReportCellPanel (#537)', () => {
  it('shows resolved AUTO parent for text cell following right bound cell and keeps AUTO wording', () => {
    const template: ReportTemplate = {
      templateVersion: 1,
      rowCount: 5,
      columnCount: 6,
      sources: [{ id: 's1', name: '订单', datasetId: 1, filters: [] }],
      cells: [
        { id: 'c-a3', row: 3, column: 1, expand: 'DOWN', content: { type: 'GROUP', sourceId: 's1', fieldId: 105, direction: 'ASC' } },
        { id: 'c-b4', row: 4, column: 2, content: { type: 'TEXT', text: '小计' } },
        { id: 'c-d4', row: 4, column: 4, leftParent: { mode: 'CELL', cellId: 'c-a3' }, content: { type: 'AGGREGATE', sourceId: 's1', fieldId: 110, aggregation: 'SUM' } },
        { id: 'c-f4', row: 4, column: 6, content: { type: 'TEXT', text: '含税' } },
      ],
    }

    // B4 follows A3 via right bound cell D4 -> no text-once warning
    mountCellPanel(template, { row: 4, column: 2 })
    expect(wrapper.get('[data-test="auto-parent-info"]').text()).toContain('A3')
    expect(wrapper.get('[data-test="auto-parent-info"]').text()).toContain('城市')
    expect(wrapper.find('[data-test="auto-parent-right-bound-hint"]').exists()).toBe(true)
    expect(wrapper.find('[data-test="text-once-warning"]').exists()).toBe(false)

    wrapper.unmount()

    // F4 sits inside A3's block (row 4) with no parent -> shows text-once warning!
    mountCellPanel(template, { row: 4, column: 6 })
    expect(wrapper.get('[data-test="auto-parent-info"]').text()).toContain('无')
    const warning = wrapper.get('[data-test="text-once-warning"]')
    expect(warning.text()).toContain('只会出现一次')
    expect(warning.text()).toContain('A3')
  })

  it('manages DETAIL sorts (add, reorder, remove, empty warning)', async () => {
    const template: ReportTemplate = {
      templateVersion: 1,
      rowCount: 5,
      columnCount: 5,
      sources: [{ id: 's1', name: '订单', datasetId: 1, filters: [] }],
      cells: [
        {
          id: 'c-b3',
          row: 3,
          column: 2,
          expand: 'DOWN',
          content: {
            type: 'DETAIL',
            sourceId: 's1',
            fieldId: 101,
            sorts: [{ fieldId: 102, direction: 'ASC' }],
          },
        },
      ],
    }

    mountCellPanel(template, { row: 3, column: 2 })
    expect(wrapper.findAll('[data-test="detail-sort-item"]')).toHaveLength(1)

    await wrapper.get('[data-test="add-detail-sort"]').trigger('click')
    expect(wrapper.emitted('set-detail-sorts')![0]).toEqual([
      [
        { fieldId: 102, direction: 'ASC' },
        { fieldId: 101, direction: 'ASC' },
      ],
    ])

    await wrapper.get('[data-test="remove-detail-sort"]').trigger('click')
    expect(wrapper.emitted('set-detail-sorts')![1]).toEqual([[]])
  })

  it('switches leftParent mode between AUTO, NONE and CELL (emitting stable cell.id)', async () => {
    const template: ReportTemplate = {
      templateVersion: 1,
      rowCount: 5,
      columnCount: 5,
      sources: [{ id: 's1', name: '订单', datasetId: 1, filters: [] }],
      cells: [
        { id: 'c-a3', row: 3, column: 1, expand: 'DOWN', content: { type: 'GROUP', sourceId: 's1', fieldId: 105 } },
        { id: 'c-d4', row: 4, column: 4, content: { type: 'AGGREGATE', sourceId: 's1', fieldId: 110, aggregation: 'SUM' } },
      ],
    }

    mountCellPanel(template, { row: 4, column: 4 })
    const modeSelect = wrapper
      .findAllComponents({ name: 'ElSelect' })
      .find((c) => c.attributes('data-test') === 'left-parent-mode-select')!

    modeSelect.vm.$emit('update:modelValue', 'CELL')
    expect(wrapper.emitted('set-left-parent')![0]).toEqual([{ mode: 'CELL', cellId: 'c-a3' }])

    modeSelect.vm.$emit('update:modelValue', 'NONE')
    expect(wrapper.emitted('set-left-parent')![1]).toEqual([{ mode: 'NONE' }])

    modeSelect.vm.$emit('update:modelValue', 'AUTO')
    expect(wrapper.emitted('set-left-parent')![2]).toEqual([{ mode: 'AUTO' }])
  })
})

describe('text cells with parameters (#565)', () => {
  const templateWith = (content: ReportTextContent): ReportTemplate => ({
    templateVersion: 1,
    rowCount: 1,
    columnCount: 1,
    parameters: [
      { id: 'p1', name: '区域', type: 'SINGLE_SELECT', valueType: 'STRING' },
      { id: 'p2', name: '月份', type: 'MONTH' },
    ],
    sources: [],
    cells: [{ id: 'c1', row: 1, column: 1, content }],
  })
  const PARTS: ReportTextContent = {
    type: 'TEXT',
    text: '',
    parts: [
      { type: 'LITERAL', text: '截至 ' },
      { type: 'PARAMETER', parameterId: 'p2' },
      { type: 'LITERAL', text: ' 明细' },
    ],
  }
  const at = { row: 1, column: 1 }
  const insert = (id: string) =>
    wrapper
      .findAllComponents({ name: 'ElSelect' })
      .find((c) => c.attributes('data-test') === 'insert-text-parameter')!
      .vm.$emit('update:modelValue', id)
  const last = () => wrapper.emitted('set-text-content')?.at(-1)?.[0]

  it('inserts a parameter after the plain text, or alone into an empty cell', () => {
    mountCellPanel(templateWith({ type: 'TEXT', text: '明细 ' }), at)
    expect(wrapper.find('[data-test="text-parts"]').exists()).toBe(false)
    insert('p1')
    expect(last()).toEqual({
      type: 'TEXT',
      text: '',
      parts: [{ type: 'LITERAL', text: '明细 ' }, { type: 'PARAMETER', parameterId: 'p1' }],
    })
    wrapper.unmount()
    mountCellPanel(templateWith({ type: 'TEXT', text: '' }), at)
    insert('p1')
    expect(last()).toEqual({ type: 'TEXT', text: '', parts: [{ type: 'PARAMETER', parameterId: 'p1' }] })
  })

  it('edits, moves and removes parts; without a parameter left it is plain text', async () => {
    mountCellPanel(templateWith(PARTS), at)
    expect(wrapper.find('[data-test="cell-text-input"]').exists()).toBe(false)
    expect(wrapper.get('[data-test="inspector-content"]').text()).toBe('截至 {月份} 明细')
    await wrapper.findAll('input[data-test="text-part-literal"]')[1].setValue(' 汇总')
    expect(last()).toEqual({ ...PARTS, parts: [...PARTS.parts!.slice(0, 2), { type: 'LITERAL', text: ' 汇总' }] })
    await wrapper.findAll('[data-test="text-part-down"]')[0].trigger('click')
    expect(last()).toEqual({ ...PARTS, parts: [PARTS.parts![1], PARTS.parts![0], PARTS.parts![2]] })
    await wrapper.findAll('[data-test="text-part-remove"]')[1].trigger('click')
    expect(last()).toEqual({ type: 'TEXT', text: '截至  明细' })
    expect(wrapper.emitted('edit-text')).toBeUndefined()
  })

  it('offers nothing to insert without parameters', () => {
    mountCellPanel({ ...templateWith({ type: 'TEXT', text: 'x' }), parameters: undefined }, at)
    expect(wrapper.find('[data-test="insert-text-parameter"]').exists()).toBe(false)
  })
})
