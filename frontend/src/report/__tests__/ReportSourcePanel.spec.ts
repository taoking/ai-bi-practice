import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { flushPromises, mount, type VueWrapper } from '@vue/test-utils'
import { createPinia, setActivePinia } from 'pinia'
import type { Dataset, ReportFilter, ReportTemplate } from '../../api/types'
import { useAuthStore } from '../../stores/auth'
import { currentUsers } from '../../test/fixtures/users'
import { GRANTED_ONLY_NOTICE, NOT_GRANTED_NOTICE } from '../../utils/datasourceAccess'
import { analyzeTemplateParents } from '../parents'
import ReportSourcePanel from '../ReportSourcePanel.vue'

const datasetApi = vi.hoisted(() => ({
  listDatasets: vi.fn(),
  listDatasetFieldValues: vi.fn(),
}))
vi.mock('../../api/endpoints/datasets', () => datasetApi)

const boxMock = vi.hoisted(() => ({
  confirm: vi.fn(),
}))
vi.mock('element-plus', async (importOriginal) => ({
  ...(await importOriginal<typeof import('element-plus')>()),
  ElMessageBox: { confirm: boxMock.confirm },
}))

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
    { id: 102, columnName: 'order_date', displayName: '日期', dataType: 'DATE', role: 'DIMENSION', ordinal: 1, hidden: false },
    { id: 104, columnName: 'region', displayName: '区域', dataType: 'STRING', role: 'DIMENSION', ordinal: 2, hidden: false },
    { id: 110, columnName: 'amount', displayName: '金额', dataType: 'DECIMAL', role: 'MEASURE', defaultAggregation: 'SUM', ordinal: 3, hidden: false },
    { id: 111, columnName: 'blob', displayName: '未知列', dataType: 'UNKNOWN', role: 'DIMENSION', ordinal: 4, hidden: false },
  ],
}

let wrapper: VueWrapper

function mountPanel(
  template: ReportTemplate,
  opts: {
    role?: 'ADMIN' | 'EDITOR'
    datasetsById?: Map<number, Dataset>
    datasetNotGrantedIds?: Set<number>
    readonly?: boolean
  } = {},
): VueWrapper {
  const pinia = createPinia()
  setActivePinia(pinia)
  const auth = useAuthStore()
  auth.user = { ...currentUsers[opts.role ?? 'EDITOR'] }
  auth.loaded = true

  wrapper = mount(ReportSourcePanel, {
    props: {
      template,
      readonly: opts.readonly ?? false,
      parentAnalysis: analyzeTemplateParents(template),
      datasetsById: opts.datasetsById ?? new Map([[1, SALES_DATASET]]),
      datasetLoadingIds: new Set<number>(),
      datasetNotGrantedIds: opts.datasetNotGrantedIds ?? new Set<number>(),
      datasetErrors: new Map(),
    },
    global: { plugins: [pinia] },
    attachTo: document.body,
  })
  return wrapper
}

beforeEach(() => {
  datasetApi.listDatasets.mockReset()
  datasetApi.listDatasetFieldValues.mockReset()
  boxMock.confirm.mockReset()
  datasetApi.listDatasets.mockResolvedValue({
    items: [{ id: 1, name: 'sales_orders', kind: 'TABLE', datasourceId: 10, datasourceName: '示例库', ownerId: 2, ownerName: '编辑者', version: 1, createdAt: '', updatedAt: '' }],
    page: 1,
    size: 100,
    total: 1,
  })
  datasetApi.listDatasetFieldValues.mockResolvedValue({ values: ['华东', '华北'], truncated: false })
  boxMock.confirm.mockResolvedValue('confirm')
})

afterEach(() => {
  wrapper?.unmount()
  document.body.innerHTML = ''
})

describe('ReportSourcePanel (#537)', () => {
  it('opens add-source form, picks a dataset, auto-fills source name, and emits add-source', async () => {
    const emptyTpl: ReportTemplate = { templateVersion: 1, rowCount: 5, columnCount: 5, sources: [], cells: [] }
    mountPanel(emptyTpl, { datasetsById: new Map() })

    await wrapper.get('[data-test="add-source-btn"]').trigger('click')
    await flushPromises()
    expect(datasetApi.listDatasets).toHaveBeenCalledOnce()

    // Pick dataset 1 via component event
    const select = wrapper.findComponent({ name: 'ElSelect' })
    select.vm.$emit('update:modelValue', 1)
    await flushPromises()

    // Name auto-populated from dataset name, can be edited
    const nameInput = wrapper.get('input[data-test="new-source-name-input"]')
    expect((nameInput.element as HTMLInputElement).value).toBe('sales_orders')
    await nameInput.setValue('订单')

    await wrapper.get('[data-test="confirm-add-source"]').trigger('click')
    expect(wrapper.emitted('add-source')).toEqual([[{ name: '订单', datasetId: 1 }]])
  })

  it('shows GRANTED_ONLY_NOTICE for EDITOR when dataset list is empty', async () => {
    datasetApi.listDatasets.mockResolvedValueOnce({ items: [], page: 1, size: 100, total: 0 })
    const emptyTpl: ReportTemplate = { templateVersion: 1, rowCount: 5, columnCount: 5, sources: [], cells: [] }
    mountPanel(emptyTpl, { role: 'EDITOR', datasetsById: new Map() })

    await wrapper.get('[data-test="add-source-btn"]').trigger('click')
    await flushPromises()

    expect(wrapper.get('[data-test="source-granted-only-notice"]').text()).toBe(GRANTED_ONLY_NOTICE)
  })

  it('adds and edits fixed filters via FilterControl and enforces the 20-filter limit', async () => {
    const tpl: ReportTemplate = {
      templateVersion: 1,
      rowCount: 5,
      columnCount: 5,
      sources: [
        {
          id: 's1',
          name: '订单',
          datasetId: 1,
          filters: [{ fieldId: 104, operator: 'EQ', values: ['华东'] }],
        },
      ],
      cells: [],
    }
    mountPanel(tpl)

    // FilterControl is rendered with operator & value input
    expect(wrapper.findAll('[data-test="source-filter-item"]')).toHaveLength(1)
    const valInput = wrapper.get('input[data-test="filter-value-input"]')
    expect((valInput.element as HTMLInputElement).value).toBe('华东')

    // Add a new filter by selecting a DATE field (order_date = 102)
    const addSelect = wrapper
      .findAllComponents({ name: 'ElSelect' })
      .find((c) => c.attributes('data-test') === 'add-source-filter-select')!
    addSelect.vm.$emit('update:modelValue', 102)
    await flushPromises()
    expect(wrapper.emitted('update-filters')![0]).toEqual([
      's1',
      [
        { fieldId: 104, operator: 'EQ', values: ['华东'] },
        { fieldId: 102, operator: 'EQ', values: [] },
      ],
    ])

    // Update filter value -> emits update-filters
    await valInput.setValue('华南')
    expect(wrapper.emitted('update-filters')![1]).toEqual([
      's1',
      [{ fieldId: 104, operator: 'EQ', values: ['华南'] }],
    ])

    // Remove filter
    await wrapper.get('[data-test="remove-source-filter"]').trigger('click')
    expect(wrapper.emitted('update-filters')![2]).toEqual(['s1', []])

    // At 20 filters: add-filter select is disabled and blocks adding a 21st filter
    const fullTpl: ReportTemplate = {
      ...tpl,
      sources: [
        {
          id: 's1',
          name: '订单',
          datasetId: 1,
          filters: Array.from({ length: 20 }, () => ({ fieldId: 104, operator: 'EQ' as const, values: ['华东'] })),
        },
      ],
    }
    await wrapper.setProps({ template: fullTpl })
    await flushPromises()
    expect(wrapper.text()).toContain('筛选条件（20/20）')
    const fullAddSelect = wrapper
      .findAllComponents({ name: 'ElSelect' })
      .find((c) => c.attributes('data-test') === 'add-source-filter-select')!
    expect(fullAddSelect.props('disabled')).toBe(true)
    expect(fullAddSelect.props('placeholder')).toContain('已达筛选上限（20 条）')
    const prevEmitCount = wrapper.emitted('update-filters')!.length
    fullAddSelect.vm.$emit('update:modelValue', 102)
    await flushPromises()
    expect(wrapper.emitted('update-filters')!).toHaveLength(prevEmitCount)
  })

  it('restores default dataset list after a non-empty remote search and resets add-source form when sessionKey changes', async () => {
    const emptyTpl: ReportTemplate = { templateVersion: 1, rowCount: 5, columnCount: 5, sources: [], cells: [] }
    mountPanel(emptyTpl, { datasetsById: new Map() })

    await wrapper.get('[data-test="add-source-btn"]').trigger('click')
    await flushPromises()
    expect(datasetApi.listDatasets).toHaveBeenCalledTimes(1)

    // User searches for a keyword with no match
    datasetApi.listDatasets.mockResolvedValueOnce({ items: [], page: 1, size: 100, total: 0 })
    const select = wrapper
      .findAllComponents({ name: 'ElSelect' })
      .find((c) => c.attributes('data-test') === 'new-source-dataset-select')!
    const remoteMethod = select.props('remoteMethod') as (q: string) => void
    remoteMethod('不存在')
    await flushPromises()
    expect(datasetApi.listDatasets).toHaveBeenLastCalledWith(
      expect.objectContaining({ q: '不存在' }),
      expect.any(AbortSignal),
    )

    // Closing and reopening the dropdown refetches default list because lastQuery was non-empty
    select.vm.$emit('visible-change', true)
    await flushPromises()
    expect(datasetApi.listDatasets).toHaveBeenCalledTimes(3)
    expect(datasetApi.listDatasets.mock.calls[2][0]).not.toHaveProperty('q')

    // Switching report context (sessionKey changes) closes transient add-source form
    expect(wrapper.find('[data-test="add-source-form"]').exists()).toBe(true)
    await wrapper.setProps({ sessionKey: 2 })
    await flushPromises()
    expect(wrapper.find('[data-test="add-source-form"]').exists()).toBe(false)
    expect(wrapper.find('[data-test="source-empty"]').exists()).toBe(true)
  })

  it('renders NotGrantedNotice in place when source dataset is not granted and still allows deleting the source', async () => {
    const tpl: ReportTemplate = {
      templateVersion: 1,
      rowCount: 5,
      columnCount: 5,
      sources: [
        {
          id: 's1',
          name: '受限订单',
          datasetId: 1,
          filters: [{ fieldId: 104, operator: 'EQ', values: ['华东'] }],
        },
      ],
      cells: [],
    }
    mountPanel(tpl, { datasetsById: new Map(), datasetNotGrantedIds: new Set([1]) })

    expect(wrapper.find('[data-test="source-not-granted"]').exists()).toBe(true)
    expect(wrapper.text()).toContain(NOT_GRANTED_NOTICE)
    // Basic info & fallback filter remain visible
    expect((wrapper.get('input[data-test="source-name-input"]').element as HTMLInputElement).value).toBe('受限订单')
    expect(wrapper.text()).toContain('字段 #104')

    // Removing source with no bound cells emits immediately
    await wrapper.get('[data-test="remove-source-btn"]').trigger('click')
    expect(wrapper.emitted('remove-source')).toEqual([['s1']])
  })

  it('prompts confirmation listing affected cells when removing a source referenced by bound cells', async () => {
    const tpl: ReportTemplate = {
      templateVersion: 1,
      rowCount: 5,
      columnCount: 5,
      sources: [{ id: 's1', name: '订单', datasetId: 1, filters: [] }],
      cells: [
        { id: 'c-a3', row: 3, column: 1, expand: 'DOWN', content: { type: 'GROUP', sourceId: 's1', fieldId: 104 } },
        { id: 'c-b3', row: 3, column: 2, content: { type: 'AGGREGATE', sourceId: 's1', fieldId: 110, aggregation: 'SUM' } },
      ],
    }
    mountPanel(tpl)

    // Cancel confirmation -> does not emit
    boxMock.confirm.mockRejectedValueOnce('cancel')
    await wrapper.get('[data-test="remove-source-btn"]').trigger('click')
    await flushPromises()
    expect(boxMock.confirm).toHaveBeenCalledOnce()
    expect(boxMock.confirm.mock.calls[0][0]).toContain('A3、B3')
    expect(wrapper.emitted('remove-source')).toBeUndefined()

    // Confirm -> emits remove-source
    boxMock.confirm.mockResolvedValueOnce('confirm')
    await wrapper.get('[data-test="remove-source-btn"]').trigger('click')
    await flushPromises()
    expect(wrapper.emitted('remove-source')).toEqual([['s1']])
  })
})

describe('filters that take their value from a parameter (#565)', () => {
  const PARAMETERS: ReportTemplate['parameters'] = [
    { id: 'p-region', name: '区域', type: 'SINGLE_SELECT', valueType: 'STRING' },
    { id: 'p-month', name: '月份', type: 'MONTH' },
    { id: 'p-range', name: '日期', type: 'DATE_RANGE' },
  ]
  const withFilter = (filter: ReportFilter): ReportTemplate => ({
    templateVersion: 1,
    rowCount: 1,
    columnCount: 1,
    parameters: PARAMETERS,
    sources: [{ id: 's1', name: '订单', datasetId: 1, filters: [filter] }],
    cells: [],
  })
  const select = (testId: string) =>
    wrapper.findAllComponents({ name: 'ElSelect' }).find((c) => c.attributes('data-test') === testId)!
  const optionsOf = (testId: string) =>
    select(testId)
      .findAllComponents({ name: 'ElOption' })
      .map((o) => o.props('value'))
  const lastFilters = () => wrapper.emitted('update-filters')?.at(-1)?.[1]

  it('offers no parameters while the report has none', () => {
    mountPanel({ ...withFilter({ fieldId: 104, operator: 'EQ', values: [] }), parameters: undefined })
    expect(wrapper.find('[data-test="source-filter-parameter"]').exists()).toBe(false)
  })

  it('offers the parameters that fit the field, and switches between fixed value and parameter', async () => {
    mountPanel(withFilter({ fieldId: 102, operator: 'EQ', values: ['2026-06-01'] }))
    expect(optionsOf('source-filter-parameter')).toEqual(['', 'p-month', 'p-range'])
    select('source-filter-parameter').vm.$emit('update:modelValue', 'p-month')
    expect(lastFilters()).toEqual([{ fieldId: 102, operator: 'BETWEEN', parameterId: 'p-month' }])

    await wrapper.setProps({ template: withFilter({ fieldId: 102, operator: 'BETWEEN', parameterId: 'p-month' }) })
    expect(wrapper.findComponent({ name: 'FilterControl' }).exists()).toBe(false)
    expect(optionsOf('source-filter-parameter-operator')).toEqual(['BETWEEN', 'GTE', 'LTE', 'GT', 'LT'])
    select('source-filter-parameter').vm.$emit('update:modelValue', '')
    expect(lastFilters()).toEqual([{ fieldId: 102, operator: 'BETWEEN', values: [] }])
  })

  it('sets, changes and removes the offset; a month cannot be shifted by days', async () => {
    const filter: ReportFilter = { fieldId: 102, operator: 'BETWEEN', parameterId: 'p-month' }
    mountPanel(withFilter(filter))
    select('date-offset-direction').vm.$emit('update:modelValue', 'BACK')
    expect(lastFilters()).toEqual([{ ...filter, dateOffset: { unit: 'MONTH', amount: -1 } }])

    await wrapper.setProps({ template: withFilter({ ...filter, dateOffset: { unit: 'MONTH', amount: -1 } }) })
    expect(optionsOf('date-offset-unit')).toEqual(['MONTH', 'YEAR'])
    wrapper.getComponent({ name: 'ElInputNumber' }).vm.$emit('update:modelValue', 12)
    expect(lastFilters()).toEqual([{ ...filter, dateOffset: { unit: 'MONTH', amount: -12 } }])
    select('date-offset-unit').vm.$emit('update:modelValue', 'YEAR')
    expect(lastFilters()).toEqual([{ ...filter, dateOffset: { unit: 'YEAR', amount: -1 } }])
    select('date-offset-direction').vm.$emit('update:modelValue', 'NONE')
    expect(lastFilters()).toEqual([filter])

    await wrapper.setProps({ template: withFilter({ ...filter, parameterId: 'p-range', dateOffset: { unit: 'DAY', amount: 0 } }) })
    expect(optionsOf('date-offset-unit')).toEqual(['DAY', 'MONTH', 'YEAR'])
  })

  it('showing a filter does not change it, whatever offset it has', async () => {
    for (const amount of [0, 3660, -3660]) {
      mountPanel(withFilter({ fieldId: 102, operator: 'BETWEEN', parameterId: 'p-range', dateOffset: { unit: 'DAY', amount } }))
      await flushPromises()
      expect(wrapper.emitted('update-filters')).toBeUndefined()
      wrapper.unmount()
    }
  })

  it('keeps the parameter on a field it fits, and goes back to fixed values otherwise', () => {
    mountPanel(withFilter({ fieldId: 104, operator: 'EQ', parameterId: 'p-region' }))
    select('source-filter-field').vm.$emit('update:modelValue', 102)
    expect(lastFilters()).toEqual([{ fieldId: 102, operator: 'EQ', values: [] }])
  })

  it('marks a parameter that does not fit the field, and one that is missing', async () => {
    mountPanel(withFilter({ fieldId: 104, operator: 'EQ', parameterId: 'p-month' }))
    expect(wrapper.get('[data-test="source-filter-parameter-error"]').text()).toContain('类型与字段类型不符')
    await wrapper.setProps({ template: withFilter({ fieldId: 104, operator: 'EQ', parameterId: 'p-gone' }) })
    expect(wrapper.get('[data-test="source-filter-parameter-error"]').text()).toContain('不存在')
  })
})

describe('numbers in fixed filters (#565)', () => {
  const FIELDS = [...SALES_DATASET.fields, { ...SALES_DATASET.fields[2], id: 112, displayName: '数量', dataType: 'INTEGER' as const }]
  const withFilter = (filter: ReportFilter, parameters?: ReportTemplate['parameters']): ReportTemplate => ({
    templateVersion: 1,
    rowCount: 1,
    columnCount: 1,
    ...(parameters ? { parameters } : {}),
    sources: [{ id: 's1', name: '订单', datasetId: 1, filters: [filter] }],
    cells: [],
  })
  const datasetsById = new Map([[1, { ...SALES_DATASET, fields: FIELDS }]])
  const lastValues = () => (wrapper.emitted('update-filters')?.at(-1)?.[1] as ReportFilter[])[0].values
  /** Types, then hands the result back like the page does. */
  async function type(testId: string, raw: string): Promise<void> {
    await wrapper.get(`input[data-test="${testId}"]`).setValue(raw)
    await wrapper.setProps({ template: withFilter((wrapper.emitted('update-filters')!.at(-1)![1] as ReportFilter[])[0]) })
  }
  const error = () => wrapper.find('[data-test="source-filter-number-error"]')

  it('keeps a number that would be rounded as text and points it out; equal spellings are fine', async () => {
    mountPanel(withFilter({ fieldId: 110, operator: 'EQ', values: [] }), { datasetsById })
    await type('filter-value-input', '12345678901234567891.12')
    expect(lastValues()).toEqual(['12345678901234567891.12'])
    expect(error().text()).toBe('“12345678901234567891.12”超出能准确处理的范围，请减少位数')
    for (const [raw, value] of [['1.50', 1.5], ['1e2', 100]] as const) {
      await type('filter-value-input', raw)
      expect(lastValues()).toEqual([value])
      expect(error().exists()).toBe(false)
      expect(wrapper.get<HTMLInputElement>('input[data-test="filter-value-input"]').element.value).toBe(raw)
    }
    // Exact, but such a template would open read-only.
    await type('filter-value-input', '1e20')
    expect(error().exists()).toBe(true)
  })

  it('checks both ends of a range and every item of a list, integers too', async () => {
    mountPanel(withFilter({ fieldId: 110, operator: 'BETWEEN', values: [1, 2] }), { datasetsById })
    await type('filter-between-end', '0.12345678901234567891')
    expect(lastValues()).toEqual([1, '0.12345678901234567891'])
    expect(error().exists()).toBe(true)
    wrapper.unmount()
    mountPanel(withFilter({ fieldId: 112, operator: 'IN', values: [] }), { datasetsById })
    await type('filter-list-input', '1, 9007199254740993,')
    expect(lastValues()).toEqual([1, '9007199254740993'])
    expect(error().text()).toContain('9007199254740993')
    expect(wrapper.get<HTMLInputElement>('input[data-test="filter-list-input"]').element.value).toBe('1, 9007199254740993,')
  })

  it('marks a numeric field whose parameter has become a month, and does not offer it elsewhere', () => {
    const month: ReportTemplate['parameters'] = [{ id: 'p1', name: '数量', type: 'MONTH' }]
    mountPanel(withFilter({ fieldId: 112, operator: 'GTE', parameterId: 'p1' }, month), { datasetsById })
    expect(wrapper.get('[data-test="source-filter-parameter-error"]').text()).toContain('类型与字段类型不符')
    wrapper.unmount()
    mountPanel(withFilter({ fieldId: 112, operator: 'GTE', values: [] }, month), { datasetsById })
    expect(wrapper.findAll('[data-test="source-filter-parameter-option"]')).toHaveLength(0)
    const select = wrapper.findAllComponents({ name: 'ElSelect' }).find((c) => c.attributes('data-test') === 'source-filter-parameter')!
    expect(select.findAllComponents({ name: 'ElOption' }).map((o) => o.props('value'))).toEqual([''])
  })
})

describe('several sources (#592)', () => {
  const LINK = { fieldId: 104, cellId: 'c-a2' }
  function twoSources(links?: ReportTemplate['sources'][number]['links']): ReportTemplate {
    return {
      templateVersion: 1,
      rowCount: 5,
      columnCount: 5,
      sources: [
        { id: 's1', name: '本月', datasetId: 1, filters: [{ fieldId: 104, operator: 'EQ', values: ['华东'] }] },
        { id: 's2', name: '上月', datasetId: 1, filters: [], ...(links ? { links } : {}) },
      ],
      cells: [
        { id: 'c-a2', row: 2, column: 1, expand: 'DOWN', content: { type: 'GROUP', sourceId: 's1', fieldId: 104 } },
        { id: 'c-b2', row: 2, column: 2, content: { type: 'AGGREGATE', sourceId: 's2', fieldId: 110, aggregation: 'SUM' } },
      ],
    }
  }
  const items = () => wrapper.findAll('[data-test="source-item"]')
  const activeId = () => wrapper.get('[data-test="active-source-card"]').attributes('data-source-id')
  const nameInput = () => wrapper.get('input[data-test="source-name-input"]')
  async function setTemplate(template: ReportTemplate): Promise<void> {
    await wrapper.setProps({ template, parentAnalysis: analyzeTemplateParents(template) })
    await flushPromises()
  }

  it('lists them, marks the one without a link it needs, and edits the one that is picked', async () => {
    mountPanel(twoSources())
    expect(items().map((i) => i.text())).toEqual(['本月', '上月关联要处理'])
    expect(activeId()).toBe('s1')
    expect(wrapper.findAll('[data-test="source-filter-item"]')).toHaveLength(1)

    await items()[1].trigger('click')
    expect(activeId()).toBe('s2')
    expect(wrapper.findAll('[data-test="source-filter-item"]')).toHaveLength(0)
    await nameInput().setValue('去年')
    expect(wrapper.emitted('rename-source')).toEqual([['s2', '去年']])

    // The link can be set here as well.
    const link = wrapper.get('[data-test="source-links"] [data-test="source-link"]')
    expect(link.text()).toContain('「上月」的哪个字段对上 A2「区域」')
    wrapper.getComponent({ name: 'ReportLinkField' }).vm.$emit('change', 104)
    expect(wrapper.emitted('set-link')).toEqual([['s2', 'c-a2', 104]])

    await setTemplate(twoSources([LINK]))
    expect(wrapper.find('[data-test="source-item-warning"]').exists()).toBe(false)
  })

  it('goes on with the source just added, and names the same dataset differently', async () => {
    const one = twoSources()
    one.sources = [{ id: 's1', name: 'sales_orders', datasetId: 1 }]
    one.cells = []
    mountPanel(one)
    expect(wrapper.find('[data-test="source-list"]').exists()).toBe(false)
    await wrapper.get('[data-test="add-source-btn"]').trigger('click')
    await flushPromises()
    expect(wrapper.find('[data-test="active-source-card"]').exists()).toBe(false)
    wrapper.getComponent({ name: 'ElSelect' }).vm.$emit('update:modelValue', 1)
    await flushPromises()
    await wrapper.get('[data-test="confirm-add-source"]').trigger('click')
    expect(wrapper.emitted('add-source')).toEqual([[{ name: 'sales_orders 2', datasetId: 1 }]])
    await setTemplate({ ...one, sources: [...one.sources, { id: 's2', name: 'sales_orders 2', datasetId: 1 }] })
    expect(activeId()).toBe('s2')
    // Removed again: back to one that is there.
    await setTemplate(one)
    expect(activeId()).toBe('s1')
  })

  it('picks the first one again in another report', async () => {
    mountPanel(twoSources())
    await items()[1].trigger('click')
    await wrapper.setProps({ sessionKey: 2 })
    expect(activeId()).toBe('s1')
  })

  it('has room for 10', () => {
    const template = twoSources()
    template.sources = Array.from({ length: 10 }, (_, i) => ({ id: `s${i + 1}`, name: `来源 ${i + 1}`, datasetId: 1 }))
    mountPanel(template)
    expect(wrapper.text()).toContain('10 / 10')
    expect(wrapper.get('[data-test="add-source-btn"]').attributes('disabled')).toBeDefined()
  })

  it('names the links that go before removing a source or changing its dataset', async () => {
    mountPanel(twoSources([LINK]))
    boxMock.confirm.mockRejectedValueOnce('cancel')
    await wrapper.get('[data-test="remove-source-btn"]').trigger('click')
    await flushPromises()
    expect(boxMock.confirm.mock.calls[0][0]).toContain('还会删掉「上月」对上 A2 的关联。确定删除吗？')
    expect(wrapper.emitted('remove-source')).toBeUndefined()

    // A source with nothing but a link asks, too.
    const linkOnly = twoSources([LINK])
    linkOnly.cells.pop()
    await setTemplate(linkOnly)
    await items()[1].trigger('click')
    await wrapper.get('[data-test="remove-source-btn"]').trigger('click')
    await flushPromises()
    expect(boxMock.confirm.mock.calls[1][0]).toBe('删除来源「上月」会删掉「上月」对上 A2 的关联。确定删除吗？')
    expect(wrapper.emitted('remove-source')).toEqual([['s2']])

    wrapper
      .findAllComponents({ name: 'ElSelect' })
      .find((c) => c.attributes('data-test') === 'source-dataset-select')!
      .vm.$emit('update:modelValue', 2)
    await flushPromises()
    expect(boxMock.confirm.mock.calls[2][0]).toBe('切换数据集将删掉「上月」对上 A2 的关联。确定继续吗？')
    expect(wrapper.emitted('change-dataset')).toEqual([['s2', 2]])
  })

  it('a link whose group is gone can still be removed', () => {
    const template = twoSources([{ fieldId: 104, cellId: 'gone' }])
    template.sources.reverse()
    mountPanel(template)
    const row = wrapper.get('[data-link-cell="gone"]')
    expect(row.get('[data-test="source-link-error"]').text()).toContain('已经不在了')
    expect(row.findComponent({ name: 'ElSelect' }).props('disabled')).toBe(false)
  })

  it('marks a link of another type, and one whose field is gone, without going there', async () => {
    const marked = () => items().filter((i) => i.find('[data-test="source-item-warning"]').exists()).map((i) => i.attributes('data-source-id'))
    mountPanel(twoSources([LINK]))
    expect(marked()).toEqual([])
    await setTemplate(twoSources([{ fieldId: 102, cellId: 'c-a2' }])) // a date for 区域
    expect(marked()).toEqual(['s2'])
    await setTemplate(twoSources([{ fieldId: 999, cellId: 'c-a2' }]))
    expect(marked()).toEqual(['s2'])

    // So does a group that got a field of another type, needed by a cell or not.
    const regrouped = twoSources([LINK])
    regrouped.cells = [{ ...regrouped.cells[0], content: { type: 'GROUP', sourceId: 's1', fieldId: 102, timeGrain: 'MONTH' } }]
    await setTemplate(regrouped)
    expect(marked()).toEqual(['s2'])

    // Fields that are not read yet are not judged.
    await wrapper.setProps({ datasetsById: new Map() })
    expect(marked()).toEqual([])
  })

  it.each([{}, 'x', 5, [null], ['c-a2'], [{ cellId: 3, fieldId: 104 }]])('shows links it does not know as none: %j', async (links) => {
    mountPanel(twoSources(links as never), { readonly: true })
    await items()[1].trigger('click')
    expect(wrapper.findAll('[data-test="source-link"]').map((l) => l.attributes('data-link-cell'))).toEqual(['c-a2']) // the one needed
    expect(wrapper.find('[data-test="source-filters"]').exists()).toBe(true)
  })

  it('shows a link it knows among others it does not', async () => {
    mountPanel(twoSources([null, LINK] as never), { readonly: true })
    await items()[1].trigger('click')
    expect(wrapper.getComponent({ name: 'ReportLinkField' }).getComponent({ name: 'ElSelect' }).props('modelValue')).toBe(104)
  })
})
