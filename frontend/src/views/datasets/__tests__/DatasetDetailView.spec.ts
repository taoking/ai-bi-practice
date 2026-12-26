// Dataset detail (US-30～32, US-73, AC-01): info, field editing with version, preview tab, delete.
import { afterEach, beforeAll, beforeEach, describe, expect, it, vi } from 'vitest'
import { flushPromises, mount, type DOMWrapper, type VueWrapper } from '@vue/test-utils'
import { createPinia, setActivePinia } from 'pinia'
import { ElOption, ElSelect } from 'element-plus'
import { ApiError } from '../../../api/errors'
import type { Dataset, ErrorCode, Role } from '../../../api/types'
import { useAuthStore } from '../../../stores/auth'
import { useUiStore } from '../../../stores/ui'
import {
  ordersDataset,
  ordersPreview,
  productsDataset,
  sqlDryRunResult,
  sqlOrdersDataset,
  sqlOrdersDatasetForEditor,
} from '../../../test/fixtures/datasets'
import { sampleTables } from '../../../test/fixtures/metadata'
import { currentUsers } from '../../../test/fixtures/users'
import { NOT_GRANTED_NOTICE } from '../../../utils/datasourceAccess'
import { formatDateTime } from '../../../utils/format'
import DatasetDetailView from '../DatasetDetailView.vue'

// CodeMirror 6 measures text ranges during layout; jsdom omits Range client rect APIs.
beforeAll(() => {
  const emptyRect = () =>
    ({ top: 0, left: 0, right: 0, bottom: 0, width: 0, height: 0, x: 0, y: 0, toJSON: () => ({}) }) as DOMRect
  if (typeof Range !== 'undefined') {
    if (!Range.prototype.getBoundingClientRect) Range.prototype.getBoundingClientRect = emptyRect
    if (!Range.prototype.getClientRects) {
      Range.prototype.getClientRects = () =>
        ({ length: 0, item: () => null, [Symbol.iterator]: [][Symbol.iterator] }) as unknown as DOMRectList
    }
  }
})

const api = vi.hoisted(() => ({
  getDataset: vi.fn(),
  updateDataset: vi.fn(),
  deleteDataset: vi.fn(),
  previewDataset: vi.fn(),
  dryRunSqlDataset: vi.fn(),
  updateSqlDatasetSql: vi.fn(),
  listSourceTables: vi.fn(),
  listSourceColumns: vi.fn(),
}))
vi.mock('../../../api/endpoints/datasets', () => ({
  getDataset: api.getDataset,
  updateDataset: api.updateDataset,
  deleteDataset: api.deleteDataset,
  previewDataset: api.previewDataset,
  dryRunSqlDataset: api.dryRunSqlDataset,
  updateSqlDatasetSql: api.updateSqlDatasetSql,
}))
vi.mock('../../../api/endpoints/datasources', () => ({
  listSourceTables: api.listSourceTables,
  listSourceColumns: api.listSourceColumns,
}))

const ui = vi.hoisted(() => ({
  confirm: vi.fn(),
  alert: vi.fn(),
  success: vi.fn(),
  handleApiError: vi.fn(),
  showErrorToast: vi.fn(),
  push: vi.fn(),
}))
vi.mock('element-plus', async (importOriginal) => ({
  ...(await importOriginal<typeof import('element-plus')>()),
  ElMessageBox: { confirm: ui.confirm, alert: ui.alert },
  ElMessage: { success: ui.success },
}))
vi.mock('../../../utils/handleError', () => ({
  handleApiError: ui.handleApiError,
  showErrorToast: ui.showErrorToast,
}))
vi.mock('vue-router', async (importOriginal) => ({
  ...(await importOriginal<typeof import('vue-router')>()),
  useRouter: () => ({ push: ui.push }),
}))

const mountedWrappers: VueWrapper[] = []

async function mountView(role: Role = 'EDITOR', dataset: Dataset = productsDataset): Promise<VueWrapper> {
  api.getDataset.mockResolvedValue(dataset)
  const pinia = createPinia()
  setActivePinia(pinia)
  const auth = useAuthStore()
  auth.user = { ...currentUsers[role] }
  auth.loaded = true
  const wrapper = mount(DatasetDetailView, {
    props: { datasetId: dataset.id },
    global: { plugins: [pinia] },
    attachTo: document.body,
  })
  mountedWrappers.push(wrapper)
  await flushPromises()
  return wrapper
}

function fieldRow(w: VueWrapper, columnName: string): DOMWrapper<Element> {
  const tr = w
    .get('[data-test="fields"]')
    .findAll('.el-table__body tr')
    .find((r) => r.find('[data-test="column-name"]').text() === columnName)
  if (!tr) throw new Error(`no field ${columnName}`)
  return tr
}

/** The el-select of a row (role or aggregation), to pick a value as a user would. */
function select(w: VueWrapper, columnName: string, test: 'role-select' | 'aggregation-select') {
  const el = fieldRow(w, columnName).get(`[data-test="${test}"]`).element
  const found = w.findAllComponents(ElSelect).find((c) => c.element === el || c.element.contains(el) || el.contains(c.element))
  if (!found) throw new Error(`no ${test} for ${columnName}`)
  return found
}

async function setDisplayName(w: VueWrapper, columnName: string, value: string): Promise<void> {
  await fieldRow(w, columnName).get('input[data-test="display-name-input"]').setValue(value)
}

const saveButton = (w: VueWrapper) => w.get('[data-test="save"]')

beforeEach(() => {
  for (const fn of [...Object.values(api), ...Object.values(ui)]) fn.mockReset()
  api.previewDataset.mockResolvedValue(ordersPreview)
  api.dryRunSqlDataset.mockResolvedValue(sqlDryRunResult)
  api.listSourceTables.mockResolvedValue(sampleTables)
  document.body.innerHTML = ''
})

afterEach(() => {
  while (mountedWrappers.length > 0) mountedWrappers.pop()?.unmount()
})

describe('DatasetDetailView: page (US-30)', () => {
  it('shows name, datasource, source table, owner, update time and the fields', async () => {
    const w = await mountView()

    expect(api.getDataset).toHaveBeenCalledWith(productsDataset.id)
    expect(w.get('[data-test="title"]').text()).toBe('products')
    expect(w.get('[data-test="info-datasource"]').text()).toContain('示例库（只读）')
    expect(w.get('[data-test="info-datasource"]').text()).toContain('PostgreSQL')
    expect(w.get('[data-test="info-source"]').text()).toBe('sample.products')
    expect(w.get('[data-test="info-owner"]').text()).toBe('编辑者')
    expect(w.get('[data-test="info-updated"]').text()).toBe(formatDateTime(productsDataset.updatedAt))

    const names = w.findAll('[data-test="column-name"]').map((c) => c.text())
    expect(names).toEqual(productsDataset.fields.map((f) => f.columnName))
    // Column name and type are read-only text, never inputs (US-31).
    expect(fieldRow(w, 'unit_price').get('[data-test="data-type"]').text()).toBe('小数')
    expect(fieldRow(w, 'spec_json').get('[data-test="data-type"]').text()).toBe('未知类型')
  })

  it('a dataset that cannot be loaded: error shown, back to the list', async () => {
    const err = new ApiError(404, { code: 'NOT_FOUND', message: '数据集不存在', details: { resourceType: 'DATASET' } })
    api.getDataset.mockRejectedValue(err)
    const pinia = createPinia()
    setActivePinia(pinia)
    useAuthStore().user = { ...currentUsers.EDITOR }
    mount(DatasetDetailView, { props: { datasetId: 9 }, global: { plugins: [pinia] } })
    await flushPromises()
    expect(ui.handleApiError).toHaveBeenCalledWith(err)
    expect(ui.push).toHaveBeenCalledWith('/datasets')
  })

  it('left before the detail failed to load: no error, no navigation', async () => {
    let fail: (e: unknown) => void = () => undefined
    api.getDataset.mockReturnValue(new Promise((_, reject) => (fail = reject)))
    const pinia = createPinia()
    setActivePinia(pinia)
    useAuthStore().user = { ...currentUsers.EDITOR }
    const w = mount(DatasetDetailView, { props: { datasetId: 9 }, global: { plugins: [pinia] } })
    w.unmount()
    fail(new ApiError(404, { code: 'NOT_FOUND', message: '数据集不存在' }))
    await flushPromises()
    expect(ui.handleApiError).not.toHaveBeenCalled()
    expect(ui.push).not.toHaveBeenCalled()
  })
})

describe('DatasetDetailView: entries by role and owner (AC-01)', () => {
  it('the owner (EDITOR) can edit and delete', async () => {
    const w = await mountView('EDITOR', productsDataset)
    expect(w.find('[data-test="name-input"]').exists()).toBe(true)
    expect(w.findAll('[data-test="display-name-input"]')).toHaveLength(productsDataset.fields.length)
    expect(w.find('[data-test="save"]').exists()).toBe(true)
    expect(w.find('[data-test="delete"]').exists()).toBe(true)
  })

  it('an EDITOR who is not the owner sees the fields read-only, no save, no delete', async () => {
    const w = await mountView('EDITOR', ordersDataset)
    expect(w.find('[data-test="name-input"]').exists()).toBe(false)
    expect(w.find('[data-test="display-name-input"]').exists()).toBe(false)
    expect(w.find('[data-test="role-select"]').exists()).toBe(false)
    expect(w.find('[data-test="hidden-checkbox"]').exists()).toBe(false)
    expect(w.find('[data-test="save"]').exists()).toBe(false)
    expect(w.find('[data-test="delete"]').exists()).toBe(false)
    expect(fieldRow(w, 'amount').get('[data-test="display-name"]').text()).toBe('金额')
    expect(fieldRow(w, 'amount').get('[data-test="role"]').text()).toBe('度量')
    expect(fieldRow(w, 'amount').get('[data-test="aggregation"]').text()).toBe('求和')
    expect(fieldRow(w, 'payload').get('[data-test="hidden"]').text()).toBe('是')
  })

  it('ADMIN can edit and delete someone else\'s dataset', async () => {
    const w = await mountView('ADMIN', productsDataset)
    expect(w.find('[data-test="name-input"]').exists()).toBe(true)
    expect(w.find('[data-test="delete"]').exists()).toBe(true)
  })
})

describe('DatasetDetailView: field editing (US-31)', () => {
  it('save is off until something changes; sends name, description, every field and the version', async () => {
    const saved: Dataset = { ...productsDataset, version: 4, fields: productsDataset.fields.map((f) => (f.id === 202 ? { ...f, displayName: '商品名' } : f)) }
    api.updateDataset.mockResolvedValue(saved)
    const w = await mountView()
    expect(saveButton(w).attributes('disabled')).toBeDefined()

    await setDisplayName(w, 'product_name', '  商品名 ')
    await fieldRow(w, 'category').get('[data-test="hidden-checkbox"] input').setValue(true)
    await fieldRow(w, 'category').get('input[data-test="field-description-input"]').setValue('一级品类')
    expect(saveButton(w).attributes('disabled')).toBeUndefined()
    await saveButton(w).trigger('click')
    await flushPromises()

    expect(api.updateDataset).toHaveBeenCalledOnce()
    const [id, body] = api.updateDataset.mock.calls[0]
    expect(id).toBe(productsDataset.id)
    expect(body.name).toBe('products')
    expect(body.description).toBeNull()
    expect(body.version).toBe(3)
    expect(body.fields).toHaveLength(productsDataset.fields.length)
    expect(body.fields.find((f: { id: number }) => f.id === 202)).toEqual({
      id: 202, displayName: '商品名', role: 'DIMENSION', defaultAggregation: null, hidden: false, description: null,
    })
    expect(body.fields.find((f: { id: number }) => f.id === 203)).toMatchObject({ hidden: true, description: '一级品类' })
    expect(body.fields.find((f: { id: number }) => f.id === 204)).toMatchObject({ role: 'MEASURE', defaultAggregation: 'SUM' })

    expect(ui.success).toHaveBeenCalledWith('已保存')
    // The saved dataset (new version) is now the baseline.
    expect(saveButton(w).attributes('disabled')).toBeDefined()
  })

  it('renaming the dataset is a change too', async () => {
    api.updateDataset.mockResolvedValue({ ...productsDataset, name: '商品', version: 4 })
    const w = await mountView()
    await w.get('input[data-test="name-input"]').setValue(' 商品 ')
    await saveButton(w).trigger('click')
    await flushPromises()
    expect(api.updateDataset.mock.calls[0][1]).toMatchObject({ name: '商品', version: 3 })
    expect(w.get('[data-test="title"]').text()).toBe('商品')
  })

  it('an empty or too long display name is shown under the field and blocks saving', async () => {
    const w = await mountView()
    await setDisplayName(w, 'category', '   ')
    expect(fieldRow(w, 'category').get('[data-test="error-display-name"]').text()).toBe('请输入显示名')
    expect(saveButton(w).attributes('disabled')).toBeDefined()
    expect(w.get('[data-test="save-blocked"]').text()).toContain('先改正')

    await setDisplayName(w, 'category', 'x'.repeat(65))
    expect(fieldRow(w, 'category').get('[data-test="error-display-name"]').text()).toBe('显示名不超过 64 个字符')

    await setDisplayName(w, 'category', '品类')
    expect(fieldRow(w, 'category').find('[data-test="error-display-name"]').exists()).toBe(false)
    expect(saveButton(w).attributes('disabled')).toBeUndefined()
  })

  it('dimension → measure: only the aggregations the type allows, COUNT preselected for text', async () => {
    api.updateDataset.mockResolvedValue({ ...productsDataset, version: 4 })
    const w = await mountView()
    expect(fieldRow(w, 'category').get('[data-test="aggregation"]').text()).toBe('—')

    select(w, 'category', 'role-select').vm.$emit('update:modelValue', 'MEASURE')
    await flushPromises()
    const agg = select(w, 'category', 'aggregation-select')
    expect(agg.props('modelValue')).toBe('COUNT')
    // Options of this select only (the dropdowns of all selects are teleported to body).
    const labels = agg.findAllComponents(ElOption).map((o) => o.props('label'))
    expect(labels).toEqual(['计数', '去重计数'])
    // A number field offers all six.
    const numberAgg = select(w, 'unit_price', 'aggregation-select').findAllComponents(ElOption).map((o) => o.props('label'))
    expect(numberAgg).toEqual(['求和', '平均值', '最小值', '最大值', '计数', '去重计数'])

    await saveButton(w).trigger('click')
    await flushPromises()
    const sent = api.updateDataset.mock.calls[0][1].fields.find((f: { id: number }) => f.id === 203)
    expect(sent).toMatchObject({ role: 'MEASURE', defaultAggregation: 'COUNT' })
  })

  it('measure → dimension: the aggregation goes away and is sent as null', async () => {
    api.updateDataset.mockResolvedValue({ ...productsDataset, version: 4 })
    const w = await mountView()
    select(w, 'unit_price', 'role-select').vm.$emit('update:modelValue', 'DIMENSION')
    await flushPromises()
    expect(fieldRow(w, 'unit_price').find('[data-test="aggregation-select"]').exists()).toBe(false)
    await saveButton(w).trigger('click')
    await flushPromises()
    const sent = api.updateDataset.mock.calls[0][1].fields.find((f: { id: number }) => f.id === 204)
    expect(sent).toMatchObject({ role: 'DIMENSION', defaultAggregation: null })
  })

  it('an UNKNOWN field can only be a dimension', async () => {
    const w = await mountView()
    const role = select(w, 'spec_json', 'role-select')
    expect(role.props('disabled')).toBe(true)
  })

  it('revert drops the edits', async () => {
    const w = await mountView()
    await setDisplayName(w, 'category', '品类')
    await w.get('[data-test="revert"]').trigger('click')
    await flushPromises()
    expect((fieldRow(w, 'category').get('input[data-test="display-name-input"]').element as HTMLInputElement).value).toBe('category')
    expect(saveButton(w).attributes('disabled')).toBeDefined()
  })

  it('VALIDATION_FAILED: the backend field errors show under their fields', async () => {
    api.updateDataset.mockRejectedValue(
      new ApiError(400, {
        code: 'VALIDATION_FAILED',
        message: '参数不合法',
        requestId: 'r',
        fieldErrors: [{ field: 'fields[3].defaultAggregation', code: 'INVALID_VALUE', message: '聚合与类型不兼容' }],
      }),
    )
    const w = await mountView()
    await setDisplayName(w, 'category', '品类')
    await saveButton(w).trigger('click')
    await flushPromises()

    const [err, options] = ui.handleApiError.mock.calls[0]
    expect(err.code).toBe('VALIDATION_FAILED')
    // handleApiError is mocked: hand the errors over as it would.
    options.onFieldErrors({ 'fields[3].defaultAggregation': '聚合与类型不兼容' }, err)
    await flushPromises()
    expect(fieldRow(w, 'unit_price').get('[data-test="error-aggregation"]').text()).toBe('聚合与类型不兼容')
  })

  // PR #162 review: every path the table accepts must show; others become a toast, never nothing.
  it.each([
    ['displayName', 'error-display-name'],
    ['role', 'error-role'],
    ['defaultAggregation', 'error-aggregation'],
    ['description', 'error-field-description'],
  ])('backend error on fields[3].%s shows under that cell', async (key, test) => {
    const err = new ApiError(400, {
      code: 'VALIDATION_FAILED',
      message: '参数不合法',
      fieldErrors: [{ field: `fields[3].${key}`, code: 'INVALID_VALUE', message: `${key} 不合法` }],
    })
    api.updateDataset.mockRejectedValue(err)
    const w = await mountView()
    await setDisplayName(w, 'category', '品类')
    await saveButton(w).trigger('click')
    await flushPromises()

    ui.handleApiError.mock.calls[0][1].onFieldErrors({ [`fields[3].${key}`]: `${key} 不合法` }, err)
    await flushPromises()
    expect(fieldRow(w, 'unit_price').get(`[data-test="${test}"]`).text()).toBe(`${key} 不合法`)
    expect(ui.showErrorToast).not.toHaveBeenCalled()
  })

  it('backend error on a path the table has no place for (fields[3].hidden) becomes a toast', async () => {
    const err = new ApiError(400, { code: 'VALIDATION_FAILED', message: '参数不合法', requestId: 'r5' })
    api.updateDataset.mockRejectedValue(err)
    const w = await mountView()
    await setDisplayName(w, 'category', '品类')
    await saveButton(w).trigger('click')
    await flushPromises()

    ui.handleApiError.mock.calls[0][1].onFieldErrors({ 'fields[3].hidden': '取值不合法' }, err)
    expect(ui.showErrorToast).toHaveBeenCalledWith({ message: '取值不合法', requestId: 'r5' })
  })

  it('moved on to another dataset while saving: the old one\'s 404 is ignored', async () => {
    let fail: (e: unknown) => void = () => undefined
    api.updateDataset.mockReturnValue(new Promise((_, reject) => (fail = reject)))
    const w = await mountView()
    await setDisplayName(w, 'category', '品类')
    await saveButton(w).trigger('click')

    api.getDataset.mockResolvedValue(ordersDataset)
    await w.setProps({ datasetId: ordersDataset.id })
    await flushPromises()
    fail(new ApiError(404, { code: 'NOT_FOUND', message: '数据集不存在', details: { resourceType: 'DATASET' } }))
    await flushPromises()

    expect(ui.handleApiError).not.toHaveBeenCalled()
    expect(ui.push).not.toHaveBeenCalled()
    expect(w.get('[data-test="title"]').text()).toBe(ordersDataset.name)
  })

  it('409 VERSION_CONFLICT: goes to the conflict dialog; "重新加载" fetches the dataset and drops the edits', async () => {
    const conflict = new ApiError(409, { code: 'VERSION_CONFLICT', message: '已被修改', requestId: 'r', details: { currentVersion: 4 } })
    api.updateDataset.mockRejectedValue(conflict)
    const w = await mountView()
    await setDisplayName(w, 'category', '品类')
    await saveButton(w).trigger('click')
    await flushPromises()
    expect(ui.handleApiError).toHaveBeenCalledWith(conflict, expect.any(Object))
    // Nothing is overwritten: the edit is still there.
    expect((fieldRow(w, 'category').get('input[data-test="display-name-input"]').element as HTMLInputElement).value).toBe('品类')

    // The dialog's reload is this page's (registered with useConflictReload).
    const store = useUiStore()
    store.openConflict(conflict)
    api.getDataset.mockResolvedValue({ ...productsDataset, version: 4, name: '别人改的名字' })
    await store.conflict?.reload()
    await flushPromises()
    expect(api.getDataset).toHaveBeenCalledTimes(2)
    expect(w.get('[data-test="title"]').text()).toBe('别人改的名字')
    expect((fieldRow(w, 'category').get('input[data-test="display-name-input"]').element as HTMLInputElement).value).toBe('category')
  })

  it('save is disabled while the request runs', async () => {
    api.updateDataset.mockReturnValue(new Promise(() => undefined))
    const w = await mountView()
    await setDisplayName(w, 'category', '品类')
    await saveButton(w).trigger('click')
    await saveButton(w).trigger('click')
    expect(api.updateDataset).toHaveBeenCalledOnce()
    expect(saveButton(w).attributes('disabled')).toBeDefined()
  })
})

describe('DatasetDetailView: preview tab (US-32)', () => {
  it('loads only when opened; display names as headers, no hidden field, truncation notice', async () => {
    const w = await mountView('EDITOR', ordersDataset)
    expect(api.previewDataset).not.toHaveBeenCalled()

    await w.get('#tab-preview').trigger('click')
    await flushPromises()

    expect(api.previewDataset).toHaveBeenCalledWith(ordersDataset.id, expect.any(AbortSignal))
    const preview = w.get('[data-testid="dataset-preview"]')
    const headers = preview.findAll('[data-testid="preview-header"]').map((h) => h.find('span').text())
    expect(headers).toEqual(['区域', '下单日期', '创建时间', '金额', '数量', '是否已付款', '备注'])
    expect(headers).not.toContain('原始报文')
    expect(preview.get('[data-testid="truncated-notice"]').text()).toBe('结果已截断，只显示前 2 行')
    expect(preview.findAll('.el-table__body tbody tr')).toHaveLength(2)
  })

  it('reloads after the fields were saved (new version)', async () => {
    api.updateDataset.mockResolvedValue({ ...productsDataset, version: 4 })
    const w = await mountView()
    await w.get('#tab-preview').trigger('click')
    await flushPromises()
    expect(api.previewDataset).toHaveBeenCalledTimes(1)

    await w.get('#tab-fields').trigger('click')
    await setDisplayName(w, 'category', '品类')
    await saveButton(w).trigger('click')
    await flushPromises()
    expect(api.previewDataset).toHaveBeenCalledTimes(2)
  })

  /** Opens the preview tab with a failing preview and returns the rendered error. */
  async function previewError(role: Role, dataset: Dataset, error: ApiError) {
    api.previewDataset.mockRejectedValue(error)
    const w = await mountView(role, dataset)
    await w.get('#tab-preview').trigger('click')
    await flushPromises()
    return w.get('[data-testid="dataset-preview-error"]')
  }

  it('table dataset, 502 QUERY_FAILED: says the source table may have changed, with the request ID', async () => {
    const error = await previewError(
      'EDITOR',
      productsDataset,
      new ApiError(502, { code: 'QUERY_FAILED', message: '执行出错', requestId: 'req-9' }),
    )
    expect(error.get('.error-notice__message').text()).toBe(
      '查询失败，来源表可能已在数据源里被删除或修改。（执行出错）',
    )
    expect(error.get('[data-testid="request-id"]').text()).toBe('req-9')
  })

  // #386: a SQL dataset has no source table; the backend message already fits the role (PRD §2.4).
  it.each<[string, Role, Dataset, number, ErrorCode, string]>([
    ['EDITOR, QUERY_FAILED', 'EDITOR', sqlOrdersDatasetForEditor, 502, 'QUERY_FAILED', 'SQL 数据集查询失败（数据库错误码 22P02），请联系管理员处理'],
    ['ADMIN, QUERY_FAILED', 'ADMIN', sqlOrdersDataset, 502, 'QUERY_FAILED', 'invalid input syntax for type integer: "abc"'],
    ['EDITOR, SQL_NOT_ALLOWED', 'EDITOR', sqlOrdersDatasetForEditor, 422, 'SQL_NOT_ALLOWED', 'SQL 数据集的查询语句没有通过安全校验，请联系管理员处理'],
  ])('SQL dataset, %s: only the backend message and the request ID', async (_, role, dataset, status, code, message) => {
    const error = await previewError(role, dataset, new ApiError(status, { code, message, requestId: 'req-10' }))
    expect(error.get('.error-notice__message').text()).toBe(message)
    expect(error.get('[data-testid="request-id"]').text()).toBe('req-10')
  })

  it('all fields hidden: says there is nothing to show', async () => {
    api.previewDataset.mockResolvedValue({ columns: [], rows: [], rowCount: 0, truncated: false, limit: 100 })
    const w = await mountView()
    await w.get('#tab-preview').trigger('click')
    await flushPromises()
    expect(w.get('[data-testid="dataset-preview-no-columns"]').text()).toContain('所有字段都已隐藏')
  })
})

describe('DatasetDetailView: delete (US-30, US-72)', () => {
  it('asks first, deletes, goes back to the list', async () => {
    ui.confirm.mockResolvedValue('confirm')
    api.deleteDataset.mockResolvedValue(undefined)
    const w = await mountView()
    await w.get('[data-test="delete"]').trigger('click')
    await flushPromises()
    expect(ui.confirm.mock.calls[0][0]).toContain('products')
    expect(api.deleteDataset).toHaveBeenCalledWith(productsDataset.id)
    expect(ui.push).toHaveBeenCalledWith('/datasets')
  })

  it('409 RESOURCE_IN_USE: opens references dialog and stays', async () => {
    ui.confirm.mockResolvedValue('confirm')
    api.deleteDataset.mockRejectedValue(
      new ApiError(409, {
        code: 'RESOURCE_IN_USE',
        message: 'x',
        details: {
          total: 1,
          references: [{ type: 'CHART', id: 7, name: '各区域销售额', ownerId: 2, ownerName: '编辑者', accessible: true }],
        },
      }),
    )
    const w = await mountView()
    await w.get('[data-test="delete"]').trigger('click')
    await flushPromises()
    expect(useUiStore().references?.summary).toContain('被 1 个图表、仪表盘筛选器或报表引用，不能删除')
    expect(useUiStore().references?.references).toHaveLength(1)
    expect(ui.push).not.toHaveBeenCalled()
  })
})

describe('DatasetDetailView: SQL dataset permissions & editing (US-33, US-34, AC-01)', () => {
  it('TABLE dataset does not show SQL tab even for ADMIN', async () => {
    const w = await mountView('ADMIN', ordersDataset)
    expect(w.find('#tab-sql').exists()).toBe(false)
    expect(w.find('[data-test="sql-tab-panel"]').exists()).toBe(false)
  })

  it('EDITOR opening a SQL dataset sees only fields and preview tabs, NEVER SQL tab or SQL text (US-33)', async () => {
    const w = await mountView('EDITOR', sqlOrdersDatasetForEditor)

    expect(w.get('[data-test="info-source"]').text()).toBe('SQL')
    expect(w.find('#tab-fields').exists()).toBe(true)
    expect(w.find('#tab-preview').exists()).toBe(true)
    expect(w.find('#tab-sql').exists()).toBe(false)
    expect(w.find('[data-test="sql-tab-panel"]').exists()).toBe(false)
    expect(w.find('[data-testid="sql-workbench"]').exists()).toBe(false)
    expect(w.text()).not.toContain('SELECT region')
    expect(w.html()).not.toContain('GROUP BY region')

    // Preview tab still works for EDITOR (US-32).
    await w.get('#tab-preview').trigger('click')
    await flushPromises()
    expect(api.previewDataset).toHaveBeenCalledWith(sqlOrdersDatasetForEditor.id, expect.any(AbortSignal))
  })

  it('defense in depth: even if response carries sql text, EDITOR never sees SQL tab or SQL text', async () => {
    const w = await mountView('EDITOR', sqlOrdersDataset)

    expect(w.find('#tab-sql').exists()).toBe(false)
    expect(w.find('[data-test="sql-tab-panel"]').exists()).toBe(false)
    expect(w.html()).not.toContain(sqlOrdersDataset.sql!)
  })

  it('ADMIN opening a SQL dataset sees SQL tab, can dry-run and save SQL with version (US-33, US-34)', async () => {
    const newSql = 'SELECT region, SUM(amount) AS total_amount FROM sample.orders GROUP BY region'
    const updated: Dataset = {
      ...sqlOrdersDataset,
      sql: newSql,
      version: 3,
      fields: sqlOrdersDataset.fields.slice(0, 2),
    }
    api.updateSqlDatasetSql.mockResolvedValue(updated)

    const w = await mountView('ADMIN', sqlOrdersDataset)
    expect(w.find('#tab-sql').exists()).toBe(true)
    // Lazy tab: SchemaTree is not fetched until SQL tab is opened.
    expect(api.listSourceTables).not.toHaveBeenCalled()

    await w.get('#tab-sql').trigger('click')
    await flushPromises()

    expect(api.listSourceTables).toHaveBeenCalledWith(sqlOrdersDataset.datasourceId, {}, expect.any(AbortSignal))
    expect(w.get('[data-testid="sql-dialect-badge"]').text()).toBe('PostgreSQL')
    // Save button disabled until SQL changes.
    expect(w.get('[data-test="sql-save"]').attributes('disabled')).toBeDefined()

    // Dry-run works inside SQL tab.
    await w.get('[data-testid="sql-dry-run"]').trigger('click')
    await flushPromises()
    expect(api.dryRunSqlDataset).toHaveBeenCalledWith(
      { datasourceId: sqlOrdersDataset.datasourceId, sql: sqlOrdersDataset.sql },
      expect.any(AbortSignal),
    )
    expect(w.get('[data-testid="sql-result-summary"]').text()).toContain('返回 2 行 · 3 列')

    // Edit SQL and save with optimistic lock version.
    w.getComponent({ name: 'SqlWorkbench' }).vm.$emit('update:modelValue', newSql)
    await flushPromises()
    expect(w.get('[data-test="sql-save"]').attributes('disabled')).toBeUndefined()

    await w.get('[data-test="sql-save"]').trigger('click')
    await flushPromises()

    expect(api.updateSqlDatasetSql).toHaveBeenCalledWith(sqlOrdersDataset.id, {
      sql: newSql,
      version: sqlOrdersDataset.version,
    })
    expect(ui.success).toHaveBeenCalledWith('已保存 SQL')
    // Dirty flag resets and fields list updates to re-inferred columns.
    expect(w.get('[data-test="sql-save"]').attributes('disabled')).toBeDefined()
    expect(w.findAll('[data-test="column-name"]').map((c) => c.text())).toEqual(['region', 'total_amount'])
  })

  it('422 DATASET_FIELD_IN_USE on saveSql opens shared references dialog with affected fields and references', async () => {
    const err = new ApiError(422, {
      code: 'DATASET_FIELD_IN_USE',
      message: '字段正在被引用',
      requestId: 'req-in-use',
      details: {
        fields: [{ fieldId: 302, columnName: 'total_amount' }],
        references: [
          { type: 'CHART', id: 7, name: '各区域销售额', ownerId: 2, ownerName: '编辑者', accessible: true },
          { type: 'DASHBOARD', id: 4, name: '经营看板', ownerId: 1, ownerName: '管理员', accessible: true },
        ],
        total: 2,
      },
    })
    api.updateSqlDatasetSql.mockRejectedValue(err)

    const w = await mountView('ADMIN', sqlOrdersDataset)
    await w.get('#tab-sql').trigger('click')
    await flushPromises()

    const edited = 'SELECT region FROM sample.orders'
    w.getComponent({ name: 'SqlWorkbench' }).vm.$emit('update:modelValue', edited)
    await flushPromises()
    await w.get('[data-test="sql-save"]').trigger('click')
    await flushPromises()

    const refState = useUiStore().references
    expect(refState).not.toBeNull()
    expect(refState?.fields).toEqual([{ fieldId: 302, columnName: 'total_amount' }])
    expect(refState?.references).toHaveLength(2)
    expect(refState?.total).toBe(2)
    expect(ui.handleApiError).not.toHaveBeenCalled()
    // User edits are preserved after the blocked save.
    expect(w.getComponent({ name: 'SqlWorkbench' }).props('modelValue')).toBe(edited)
  })

  it('409 VERSION_CONFLICT on saveSql opens conflict dialog; reload refreshes latest SQL and drops edits', async () => {
    const conflict = new ApiError(409, {
      code: 'VERSION_CONFLICT',
      message: '已被他人修改',
      requestId: 'req-conflict',
      details: { currentVersion: 3 },
    })
    api.updateSqlDatasetSql.mockRejectedValue(conflict)

    const w = await mountView('ADMIN', sqlOrdersDataset)
    await w.get('#tab-sql').trigger('click')
    await flushPromises()

    const edited = 'SELECT region FROM sample.orders'
    w.getComponent({ name: 'SqlWorkbench' }).vm.$emit('update:modelValue', edited)
    await flushPromises()
    await w.get('[data-test="sql-save"]').trigger('click')
    await flushPromises()

    expect(ui.handleApiError).toHaveBeenCalledWith(conflict)
    // Staying on page preserves the user's SQL edits.
    expect(w.getComponent({ name: 'SqlWorkbench' }).props('modelValue')).toBe(edited)

    // Clicking "重新加载" reloads the dataset from the server.
    const store = useUiStore()
    store.openConflict(conflict)
    const serverLatest: Dataset = {
      ...sqlOrdersDataset,
      version: 3,
      sql: 'SELECT region, COUNT(*) AS order_count FROM sample.orders GROUP BY region',
    }
    api.getDataset.mockResolvedValue(serverLatest)
    await store.conflict?.reload()
    await flushPromises()

    expect(api.getDataset).toHaveBeenCalledTimes(2)
    expect(w.getComponent({ name: 'SqlWorkbench' }).props('modelValue')).toBe(serverLatest.sql)
    expect(w.get('[data-test="sql-save"]').attributes('disabled')).toBeDefined()
  })

  it('SQL_PARSE_ERROR / SQL_NOT_ALLOWED / VALIDATION_FAILED (sql) render inline in SqlWorkbench', async () => {
    api.updateSqlDatasetSql.mockRejectedValue(
      new ApiError(422, {
        code: 'SQL_PARSE_ERROR',
        message: 'SQL 语法错误',
        requestId: 'req-p',
        details: { line: 1, column: 15 },
      }),
    )

    const w = await mountView('ADMIN', sqlOrdersDataset)
    await w.get('#tab-sql').trigger('click')
    await flushPromises()

    w.getComponent({ name: 'SqlWorkbench' }).vm.$emit('update:modelValue', 'SELECT FROM sample.orders')
    await flushPromises()
    await w.get('[data-test="sql-save"]').trigger('click')
    await flushPromises()

    expect(w.get('[data-testid="sql-error-panel"]').text()).toContain('SQL 语法错误')
    expect(w.get('[data-testid="sql-error-location"]').text()).toBe('第 1 行，第 15 列')

    // Revert restores the saved SQL and clears error.
    await w.get('[data-test="sql-revert"]').trigger('click')
    await flushPromises()
    expect(w.getComponent({ name: 'SqlWorkbench' }).props('modelValue')).toBe(sqlOrdersDataset.sql)
    expect(w.find('[data-testid="sql-error-panel"]').exists()).toBe(false)
    expect(w.get('[data-test="sql-save"]').attributes('disabled')).toBeDefined()
  })

  it('prevents window beforeunload while SQL has unsaved edits', async () => {
    const w = await mountView('ADMIN', sqlOrdersDataset)
    await w.get('#tab-sql').trigger('click')
    await flushPromises()

    const cleanEvent = new Event('beforeunload', { cancelable: true })
    window.dispatchEvent(cleanEvent)
    expect(cleanEvent.defaultPrevented).toBe(false)

    w.getComponent({ name: 'SqlWorkbench' }).vm.$emit('update:modelValue', 'SELECT region FROM sample.orders')
    await flushPromises()

    const dirtyEvent = new Event('beforeunload', { cancelable: true })
    window.dispatchEvent(dirtyEvent)
    expect(dirtyEvent.defaultPrevented).toBe(true)
    w.unmount()
  })
})

describe('DatasetDetailView: no usage grant for the datasource (US-95)', () => {
  const refused = new ApiError(403, { code: 'DATASOURCE_NOT_GRANTED', message: '你没有这个数据源的使用授权，请联系管理员' })
  const notice = (w: VueWrapper) => w.find('[data-test="not-granted"]')

  function expectNoToastNorJump(): void {
    expect(ui.handleApiError).not.toHaveBeenCalled()
    expect(ui.push).not.toHaveBeenCalled()
  }

  it('stays on the page and says why; another dataset opens as usual', async () => {
    api.getDataset.mockRejectedValue(refused)
    const pinia = createPinia()
    setActivePinia(pinia)
    useAuthStore().user = { ...currentUsers.EDITOR }
    const w = mount(DatasetDetailView, { props: { datasetId: 9 }, global: { plugins: [pinia] } })
    mountedWrappers.push(w)
    await flushPromises()
    expect(notice(w).text()).toContain(NOT_GRANTED_NOTICE)
    expect(w.find('[data-test="loading"]').exists()).toBe(false)
    expectNoToastNorJump()

    api.getDataset.mockResolvedValue(productsDataset)
    await w.setProps({ datasetId: productsDataset.id })
    await flushPromises()
    expect(notice(w).exists()).toBe(false)
    expect(w.get('[data-test="title"]').text()).toBe(productsDataset.name)
  })

  it('revoked before saving: keeps the edits and says so', async () => {
    const w = await mountView()
    await w.get('input[data-test="name-input"]').setValue('改过的名称')
    api.updateDataset.mockRejectedValue(refused)
    await saveButton(w).trigger('click')
    await flushPromises()
    expect(notice(w).text()).toContain(NOT_GRANTED_NOTICE)
    expect((w.get('input[data-test="name-input"]').element as HTMLInputElement).value).toBe('改过的名称')
    expect(saveButton(w).attributes('disabled')).toBeUndefined()
    expectNoToastNorJump()
    await w.get('[data-test="revert"]').trigger('click')
    expect(notice(w).exists()).toBe(false)
  })

  it('revoked before deleting: says so and stays', async () => {
    ui.confirm.mockResolvedValue('confirm')
    api.deleteDataset.mockRejectedValue(refused)
    const w = await mountView()
    await w.get('[data-test="delete"]').trigger('click')
    await flushPromises()
    expect(notice(w).text()).toContain(NOT_GRANTED_NOTICE)
    expect(w.find('[data-test="fields"]').exists()).toBe(true)
    expectNoToastNorJump()
  })

  it('revoked before the preview: the tab says so', async () => {
    api.previewDataset.mockRejectedValue(refused)
    const w = await mountView()
    await w.get('#tab-preview').trigger('click')
    await flushPromises()
    expect(w.get('[data-testid="dataset-preview-error"]').text()).toContain('你没有这个数据源的使用授权')
    expectNoToastNorJump()
  })
})
