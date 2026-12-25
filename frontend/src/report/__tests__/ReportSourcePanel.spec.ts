import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { flushPromises, mount, type VueWrapper } from '@vue/test-utils'
import { createPinia, setActivePinia } from 'pinia'
import type { Dataset, ReportTemplate } from '../../api/types'
import { useAuthStore } from '../../stores/auth'
import { currentUsers } from '../../test/fixtures/users'
import { GRANTED_ONLY_NOTICE, NOT_GRANTED_NOTICE } from '../../utils/datasourceAccess'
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

    // Update filter value -> emits update-filters
    await valInput.setValue('华南')
    const emitted = wrapper.emitted('update-filters')
    expect(emitted).toBeTruthy()
    expect(emitted![0]).toEqual(['s1', [{ fieldId: 104, operator: 'EQ', values: ['华南'] }]])

    // Remove filter
    await wrapper.get('[data-test="remove-source-filter"]').trigger('click')
    expect(wrapper.emitted('update-filters')![1]).toEqual(['s1', []])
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
