import { afterEach, describe, expect, it } from 'vitest'
import { mount, type VueWrapper } from '@vue/test-utils'
import type { Dataset, ReportTemplate, ReportTextContent } from '../../api/types'
import { analyzeTemplateParents } from '../parents'
import type { ReportViewError } from '../renderError'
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
  opts: {
    readonly?: boolean
    datasetsById?: Map<number, Dataset>
    notGranted?: number[]
    errors?: Map<number, ReportViewError>
  } = {},
): VueWrapper {
  wrapper = mount(ReportCellPanel, {
    props: {
      template,
      selection,
      readonly: opts.readonly ?? false,
      parentAnalysis: analyzeTemplateParents(template),
      datasetsById: opts.datasetsById ?? new Map([[1, SALES_DATASET]]),
      datasetNotGrantedIds: new Set(opts.notGranted ?? []),
      datasetErrors: opts.errors ?? new Map(),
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
    expect(wrapper.emitted('set-parent')![0]).toEqual(['left', { mode: 'CELL', cellId: 'c-a3' }])

    modeSelect.vm.$emit('update:modelValue', 'NONE')
    expect(wrapper.emitted('set-parent')![1]).toEqual(['left', { mode: 'NONE' }])

    modeSelect.vm.$emit('update:modelValue', 'AUTO')
    expect(wrapper.emitted('set-parent')![2]).toEqual(['left', { mode: 'AUTO' }])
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

describe('expanding right, up parents and styles (#567)', () => {
  const bound = { sourceId: 's1', fieldId: 110 }
  const template: ReportTemplate = {
    templateVersion: 1,
    rowCount: 5,
    columnCount: 4,
    sources: [{ id: 's1', name: '订单', datasetId: 1, filters: [] }],
    cells: [
      { id: 'quarter', row: 2, column: 3, expand: 'RIGHT', content: { type: 'GROUP', sourceId: 's1', fieldId: 102, timeGrain: 'QUARTER' } },
      { id: 'city', row: 3, column: 1, expand: 'DOWN', content: { type: 'GROUP', sourceId: 's1', fieldId: 105 } },
      { id: 'order', row: 4, column: 1, expand: 'DOWN', content: { type: 'DETAIL', sourceId: 's1', fieldId: 101, sorts: [{ fieldId: 101, direction: 'ASC' }] } },
      { id: 'value', row: 4, column: 2, content: { type: 'VALUE', ...bound } },
      { id: 'sum', row: 3, column: 3, style: { numberFormat: { type: 'DECIMAL', decimals: 3 } }, content: { type: 'AGGREGATE', ...bound, aggregation: 'SUM' } },
      { id: 'note', row: 5, column: 3, content: { type: 'TEXT', text: '注' } },
    ],
  }
  const select = (test: string) =>
    wrapper.findAllComponents({ name: 'ElSelect' }).find((c) => c.attributes('data-test') === test)!
  const options = (test: string) =>
    Object.fromEntries(
      select(test)
        .findAllComponents({ name: 'ElOption' })
        .map((o) => [o.props('value'), !o.props('disabled')]),
    )
  const last = (event: string) => wrapper.emitted(event)?.at(-1)
  const open = (id: string) => {
    wrapper?.unmount()
    const { row, column } = template.cells.find((c) => c.id === id)!
    mountCellPanel(template, { row, column })
  }

  it('only a group can expand right', () => {
    open('city')
    expect(options('cell-expand-select')).toEqual({ DOWN: true, RIGHT: true, NONE: false })
    select('cell-expand-select').vm.$emit('update:modelValue', 'RIGHT')
    expect(last('set-expand')).toEqual(['RIGHT'])
    open('order')
    expect(options('cell-expand-select')).toEqual({ DOWN: true, RIGHT: false, NONE: false })
  })

  it('a cell follows either direction; parents of the other one are listed but cannot be chosen', () => {
    open('sum')
    expect(wrapper.get('[data-test="inspector-parent"]').text()).toContain('A3')
    expect(wrapper.get('[data-test="inspector-up-parent"]').text()).toContain('C2')
    select('up-parent-mode-select').vm.$emit('update:modelValue', 'CELL')
    expect(last('set-parent')).toEqual(['up', { mode: 'CELL', cellId: 'quarter' }])

    const cells = template.cells.map((c) => (c.id === 'sum' ? { ...c, upParent: { mode: 'CELL' as const, cellId: 'quarter' } } : c))
    wrapper.unmount()
    mountCellPanel({ ...template, cells }, { row: 3, column: 3 })
    expect(options('up-parent-cell-select')).toEqual({ quarter: true, city: false, order: false })
  })

  it.each([
    ['city', 'up', '向下扩展的格子不能有上父格，也不能放在向右扩展的块占的列里，请放到这些列以外'],
    ['value', 'up', '明细行里的取值格不能有上父格'],
    ['quarter', 'left', '向右扩展的格子不能有左父格，也不能放在向下扩展的块占的行里，请放到这些行以外'],
  ])('%s cannot be given a parent along %s, and it says where to put it', (id, axis, hint) => {
    open(id)
    expect(options(`${axis}-parent-mode-select`)).toEqual({ AUTO: true, NONE: true, CELL: false })
    expect(wrapper.get(`[data-test="${axis === 'up' ? 'up-' : ''}no-parent-hint"]`).text()).toContain(hint)
    select(`${axis}-parent-mode-select`).vm.$emit('update:modelValue', 'CELL')
    expect(wrapper.emitted('set-parent')).toBeUndefined()
  })

  it('warns when a text appears only once along the columns', () => {
    const cells = template.cells.map((c) => (c.id === 'note' ? { ...c, upParent: { mode: 'NONE' as const } } : c))
    mountCellPanel({ ...template, cells }, { row: 5, column: 3 })
    expect(wrapper.get('[data-test="up-text-once-warning"]').text()).toMatch(/扩展格 C2 占的列里/)
    expect(wrapper.find('[data-test="text-once-warning"]').exists()).toBe(false)
  })

  it('sets alignment and number format, the latter for bound cells only', async () => {
    open('sum')
    expect(wrapper.get('[data-test="number-format-example"]').text()).toContain('1,234.568')
    select('cell-align-select').vm.$emit('update:modelValue', 'CENTER')
    expect(last('set-style')).toEqual([{ align: 'CENTER' }])
    select('cell-align-select').vm.$emit('update:modelValue', 'DEFAULT')
    expect(last('set-style')).toEqual([{ align: null }])
    wrapper.getComponent({ name: 'ElInputNumber' }).vm.$emit('change', 4, 3)
    expect(last('set-style')).toEqual([{ numberFormat: { type: 'DECIMAL', decimals: 4 } }])
    wrapper.getComponent({ name: 'ElCheckbox' }).vm.$emit('update:modelValue', false)
    expect(last('set-style')).toEqual([{ numberFormat: { type: 'DECIMAL', decimals: 3, grouping: false } }])
    select('number-format-select').vm.$emit('update:modelValue', 'PERCENT')
    expect(last('set-style')).toEqual([{ numberFormat: { type: 'PERCENT' } }])
    open('note')
    expect(wrapper.find('[data-test="number-format-select"]').exists()).toBe(false)
    expect(wrapper.find('[data-test="cell-align-select"]').exists()).toBe(true)
  })
})

describe('links between sources (#592)', () => {
  const REGIONS: Dataset = {
    ...SALES_DATASET,
    id: 2,
    name: 'regions',
    fields: [
      { id: 201, columnName: 'open_time', displayName: '开店时间', dataType: 'DATETIME', role: 'DIMENSION', ordinal: 1, hidden: false },
      { id: 202, columnName: 'city', displayName: '城市', dataType: 'STRING', role: 'DIMENSION', ordinal: 2, hidden: false },
      { id: 203, columnName: 'code', displayName: '编码', dataType: 'STRING', role: 'DIMENSION', ordinal: 1, hidden: false },
    ],
  }
  const both = new Map([[1, SALES_DATASET], [2, REGIONS]])
  /** A2 城市 of 订单; B2 of 区域表 repeats with it. A3 is a total of 区域表. */
  function twoSources(patch: { links?: ReportTemplate['sources'][number]['links']; group?: object } = {}): ReportTemplate {
    return {
      templateVersion: 1,
      rowCount: 4,
      columnCount: 4,
      sources: [
        { id: 's1', name: '订单', datasetId: 1 },
        { id: 's2', name: '区域表', datasetId: 2, ...(patch.links ? { links: patch.links } : {}) },
        { id: 's3', name: '上月', datasetId: 1 },
      ],
      cells: [
        { id: 'c-a2', row: 2, column: 1, expand: 'DOWN', content: { type: 'GROUP', sourceId: 's1', fieldId: 105, ...patch.group } },
        { id: 'c-b2', row: 2, column: 2, content: { type: 'VALUE', sourceId: 's2', fieldId: 203 } },
        { id: 'c-c2', row: 2, column: 3, content: { type: 'TEXT', text: '说明' } },
        { id: 'c-a3', row: 3, column: 1, content: { type: 'AGGREGATE', sourceId: 's2', fieldId: 203, aggregation: 'COUNT' } },
      ],
    }
  }
  const rows = () => wrapper.findAll('[data-test="source-link"]')
  const fieldSelect = (i = 0) =>
    rows()[i].findComponent({ name: 'ElSelect' })
  const options = (i = 0) => fieldSelect(i).findAllComponents({ name: 'ElOption' }).map((o) => o.props('value'))
  const error = (i = 0) => rows()[i].find('[data-test="source-link-error"]')
  const hint = (i = 0) => rows()[i].find('[data-test="source-link-hint"]')

  it('a cell that repeats with a group of another source asks for the field, and guesses none', () => {
    mountCellPanel(twoSources(), { row: 2, column: 2 }, { datasetsById: both })
    expect(rows()).toHaveLength(1)
    expect(rows()[0].text()).toContain('「区域表」的哪个字段对上 A2「城市」')
    expect(fieldSelect().props('modelValue')).toBeUndefined()
    expect(options()).toEqual([202, 203]) // same type only, same name first
    expect(error().text()).toBe('B2 会跟着 A2 重复，还没有选用哪个字段对上，选好才能预览和保存。')
    fieldSelect().vm.$emit('update:modelValue', 202)
    expect(wrapper.emitted('set-link')).toEqual([['s2', 'c-a2', 202]])
  })

  it('a group asks for every other source; only those with cells that repeat with it need a field', () => {
    mountCellPanel(twoSources({ links: [{ fieldId: 202, cellId: 'c-a2' }] }), { row: 2, column: 1 }, { datasetsById: both })
    expect(rows().map((r) => r.attributes('data-link-source'))).toEqual(['s2', 's3'])
    expect(fieldSelect(0).props('modelValue')).toBe(202)
    expect(error(0).exists()).toBe(false)
    expect(error(1).exists()).toBe(false)
    expect(fieldSelect(1).props('placeholder')).toBe('不关联')
    fieldSelect(0).vm.$emit('update:modelValue', undefined) // cleared
    expect(wrapper.emitted('set-link')).toEqual([['s2', 'c-a2', null]])
  })

  it('texts, totals and reports with one source have nothing to link', () => {
    for (const column of [3, 4]) {
      mountCellPanel(twoSources(), { row: 2, column }, { datasetsById: both })
      expect(wrapper.find('[data-test="cell-links"]').exists()).toBe(false)
      wrapper.unmount()
    }
    mountCellPanel(twoSources(), { row: 3, column: 1 }, { datasetsById: both })
    expect(wrapper.find('[data-test="cell-links"]').exists()).toBe(false)
    wrapper.unmount()
    const single = twoSources()
    single.sources = [single.sources[0]]
    mountCellPanel(single, { row: 2, column: 1 }, { datasetsById: both })
    expect(wrapper.find('[data-test="cell-links"]').exists()).toBe(false)
  })

  it('explains a different type in place, and keeps showing the field chosen', () => {
    const group = { fieldId: 102, timeGrain: 'MONTH' }
    mountCellPanel(twoSources({ group, links: [{ fieldId: 201, cellId: 'c-a2' }] }), { row: 2, column: 2 }, { datasetsById: both })
    expect(error().text()).toContain('「开店时间」是日期时间，A2 的「日期」是日期，类型不同，对不上。日期和日期时间也算不同类型')
    expect(options()).toEqual([201])
    wrapper.unmount()

    // Nothing of that type at all
    mountCellPanel(twoSources({ group }), { row: 2, column: 2 }, { datasetsById: both })
    expect(options()).toEqual([])
    expect(hint().text()).toBe('「区域表」里没有日期字段，对不上 A2。两边的字段类型必须相同。')
  })

  it('says that the grain of the group applies to the field, too', () => {
    mountCellPanel(twoSources({ group: { fieldId: 102, timeGrain: 'MONTH' } }), { row: 2, column: 1 }, { datasetsById: both })
    expect(rows()[1].text()).toContain('「上月」的哪个字段对上 A2「日期」（按月）')
    expect(options(1)).toEqual([102])
    expect(hint(1).text()).toBe('A2 按月分组，选的字段也会按月去对。只列出日期字段。')
  })

  it('cannot be chosen without the fields of both sides, nor in a read-only report', () => {
    mountCellPanel(twoSources({ links: [{ fieldId: 202, cellId: 'c-a2' }] }), { row: 2, column: 2 }, { datasetsById: new Map([[2, REGIONS]]) })
    expect(fieldSelect().props('disabled')).toBe(true)
    expect(hint().text()).toBe('还没有读到字段列表，暂时不能选。')
    expect(options()).toEqual([202])
    wrapper.unmount()

    mountCellPanel(twoSources(), { row: 2, column: 2 }, { datasetsById: both, readonly: true })
    expect(fieldSelect().props('disabled')).toBe(true)
    fieldSelect().vm.$emit('update:modelValue', 202)
    expect(wrapper.emitted('set-link')).toBeUndefined()
  })

  it('asks for another field when the one chosen is no longer in the dataset', () => {
    mountCellPanel(twoSources({ links: [{ fieldId: 299, cellId: 'c-a2' }] }), { row: 2, column: 2 }, { datasetsById: both })
    expect(error().text()).toBe('原来选的字段已经不在数据集里了，请重新选择。')
    expect(fieldSelect().props('modelValue')).toBe(299)
  })

  describe('a source whose fields are not there to choose from', () => {
    const blocked = () => wrapper.findAll('[data-test="cell-source-blocked"]').map((h) => h.text())
    const disabledSources = () =>
      wrapper
        .findAllComponents({ name: 'ElSelect' })
        .find((c) => c.attributes('data-test') === 'cell-source-select')!
        .findAllComponents({ name: 'ElOption' })
        .filter((o) => o.props('disabled'))
        .map((o) => o.props('value'))
    const failed: ReportViewError = { kind: 'general', message: '加载失败', retryable: true }

    it.each([
      ['still loading', {}, '正在加载「区域表」的字段，加载完才能改成这个来源。'],
      ['not granted', { notGranted: [2] }, '没有「区域表」的数据源使用授权，读不到字段，不能改成这个来源。'],
      ['failed', { errors: new Map([[2, failed]]) }, '「区域表」的字段加载失败，暂时不能改成这个来源，可以在上方「数据来源」里查看原因。'],
      ['nothing usable', { datasetsById: new Map([[1, SALES_DATASET], [2, { ...REGIONS, fields: [] }]]) }, '「区域表」没有可用的字段，不能改成这个来源。'],
    ])('cannot be chosen, and says why: %s', (_, opts, text) => {
      mountCellPanel(twoSources(), { row: 2, column: 1 }, opts)
      expect(disabledSources()).toEqual(['s2']) // 上月 has the dataset of 订单
      expect(blocked()).toEqual([text])
    })

    it('can be chosen once they are read; the same dataset always can', () => {
      mountCellPanel(twoSources(), { row: 2, column: 1 }, { datasetsById: both })
      expect(disabledSources()).toEqual([])
      expect(blocked()).toEqual([])
      wrapper.unmount()
      mountCellPanel(twoSources(), { row: 2, column: 1 }, { datasetsById: new Map([[2, REGIONS]]), notGranted: [1] })
      expect(disabledSources()).toEqual([])
    })

    it('several of them share one line; none in a read-only report', () => {
      const none = { datasetsById: new Map<number, Dataset>() }
      mountCellPanel(twoSources(), { row: 2, column: 2 }, none)
      expect(blocked()).toEqual(['正在加载「订单」、「上月」的字段，加载完才能改成这个来源。'])
      wrapper.unmount()
      mountCellPanel(twoSources(), { row: 2, column: 2 }, { ...none, readonly: true })
      expect(blocked()).toEqual([])
    })
  })
})
