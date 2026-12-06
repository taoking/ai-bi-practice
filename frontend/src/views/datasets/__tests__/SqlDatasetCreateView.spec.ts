// New SQL dataset page (PRD US-33, US-34, US-19; ADMIN only):
// datasource → SqlWorkbench (SchemaTree + dialect + dry-run) → name / description → save + unsaved guard.
import { afterEach, beforeAll, beforeEach, describe, expect, it, vi } from 'vitest'
import { flushPromises, mount, type VueWrapper } from '@vue/test-utils'
import { createPinia, setActivePinia } from 'pinia'
import { createMemoryHistory, createRouter, RouterView, type Router } from 'vue-router'
import { ElSelect } from 'element-plus'
import { ApiError } from '../../../api/errors'
import type { Datasource, DatasourcePage } from '../../../api/types'
import { SQL_MAX_LENGTH } from '../../../components/sql'
import { useAuthStore } from '../../../stores/auth'
import { sqlDryRunResult, sqlOrdersDataset } from '../../../test/fixtures/datasets'
import { writerDatasource } from '../../../test/fixtures/datasources'
import { sampleTables, syncedDatasource } from '../../../test/fixtures/metadata'
import { currentUsers } from '../../../test/fixtures/users'
import SqlDatasetCreateView from '../SqlDatasetCreateView.vue'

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
  listDatasources: vi.fn(),
  listSourceTables: vi.fn(),
  listSourceColumns: vi.fn(),
  createSqlDataset: vi.fn(),
  dryRunSqlDataset: vi.fn(),
}))

vi.mock('../../../api/endpoints/datasources', () => ({
  listDatasources: api.listDatasources,
  listSourceTables: api.listSourceTables,
  listSourceColumns: api.listSourceColumns,
}))
vi.mock('../../../api/endpoints/datasets', () => ({
  createSqlDataset: api.createSqlDataset,
  dryRunSqlDataset: api.dryRunSqlDataset,
}))

const ui = vi.hoisted(() => ({
  confirm: vi.fn(),
  success: vi.fn(),
  handleApiError: vi.fn(),
  showErrorToast: vi.fn(),
}))
vi.mock('element-plus', async (importOriginal) => ({
  ...(await importOriginal<typeof import('element-plus')>()),
  ElMessageBox: { confirm: ui.confirm },
  ElMessage: { success: ui.success },
}))
vi.mock('../../../utils/handleError', () => ({
  handleApiError: ui.handleApiError,
  showErrorToast: ui.showErrorToast,
}))

const mysqlDatasource: Datasource = {
  ...syncedDatasource,
  id: 10,
  name: 'MySQL 示例库',
  type: 'MYSQL',
  port: 3306,
}

const page: DatasourcePage = {
  items: [syncedDatasource, mysqlDatasource, writerDatasource],
  page: 1,
  size: 100,
  total: 3,
}

const EmptyView = { render: () => null }

let activeWrapper: VueWrapper | null = null

async function mountWithRouter(): Promise<{ wrapper: VueWrapper; router: Router }> {
  const pinia = createPinia()
  setActivePinia(pinia)
  const auth = useAuthStore()
  auth.user = { ...currentUsers.ADMIN }
  auth.loaded = true

  const router = createRouter({
    history: createMemoryHistory(),
    routes: [
      { path: '/datasets/new-sql', component: SqlDatasetCreateView },
      { path: '/datasets', component: EmptyView },
      { path: '/datasets/:id', component: EmptyView },
      { path: '/datasources/:id', component: EmptyView },
    ],
  })
  await router.push('/datasets/new-sql')
  await router.isReady()

  const wrapper = mount(RouterView, {
    global: { plugins: [pinia, router] },
    attachTo: document.body,
  })
  activeWrapper = wrapper
  await flushPromises()
  return { wrapper, router }
}

async function pickDatasource(w: VueWrapper, ds: Datasource): Promise<void> {
  w.getComponent(ElSelect).vm.$emit('update:modelValue', ds.id)
  await flushPromises()
}

async function setSql(w: VueWrapper, sql: string): Promise<void> {
  w.getComponent({ name: 'SqlWorkbench' }).vm.$emit('update:modelValue', sql)
  await flushPromises()
}

const nameInput = (w: VueWrapper) => w.get('input[data-test="name-input"]')
const nameError = (w: VueWrapper) =>
  nameInput(w).element.closest('.el-form-item')?.querySelector('.el-form-item__error')?.textContent?.trim() ?? ''

beforeEach(() => {
  for (const fn of [...Object.values(api), ...Object.values(ui)]) fn.mockReset()
  api.listDatasources.mockResolvedValue(page)
  api.listSourceTables.mockResolvedValue(sampleTables)
  api.dryRunSqlDataset.mockResolvedValue(sqlDryRunResult)
  api.createSqlDataset.mockResolvedValue(sqlOrdersDataset)
  document.body.innerHTML = ''
})

afterEach(() => {
  activeWrapper?.unmount()
  activeWrapper = null
})

describe('SqlDatasetCreateView: datasource selection and workbench (US-33, US-34)', () => {
  it('loads datasources sorted by name and asks to pick one before showing workbench', async () => {
    const { wrapper } = await mountWithRouter()

    expect(api.listDatasources).toHaveBeenCalledWith({ page: 1, size: 100, sort: 'name,asc' }, expect.any(AbortSignal))
    expect(wrapper.get('[data-test="pick-datasource"]').text()).toContain('先选择一个数据源')
    expect(wrapper.find('[data-testid="sql-workbench"]').exists()).toBe(false)
    expect(wrapper.get('[data-test="readonly-tip"]').text()).toContain('只读账号')
  })

  it('supports remote datasource search and shows total notice when truncated', async () => {
    api.listDatasources.mockResolvedValue({ ...page, total: 120 })
    const { wrapper } = await mountWithRouter()

    expect(wrapper.get('[data-test="datasource-more"]').text()).toBe('只列出前 3 个，输入名称搜索')
    const remote = wrapper.getComponent(ElSelect).props('remoteMethod') as (q: string) => Promise<void>
    await remote(' MySQL ')
    expect(api.listDatasources).toHaveBeenLastCalledWith(
      { page: 1, size: 100, sort: 'name,asc', q: 'MySQL' },
      expect.any(AbortSignal),
    )
  })

  it('selecting PG / MySQL datasource loads SchemaTree and switches dialect badge', async () => {
    const { wrapper } = await mountWithRouter()

    await pickDatasource(wrapper, syncedDatasource)
    expect(api.listSourceTables).toHaveBeenCalledWith(syncedDatasource.id, {}, expect.any(AbortSignal))
    expect(wrapper.get('[data-testid="sql-dialect-badge"]').text()).toBe('PostgreSQL')
    expect(wrapper.find('[data-test="not-synced"]').exists()).toBe(false)

    await pickDatasource(wrapper, mysqlDatasource)
    expect(api.listSourceTables).toHaveBeenLastCalledWith(mysqlDatasource.id, {}, expect.any(AbortSignal))
    expect(wrapper.get('[data-testid="sql-dialect-badge"]').text()).toBe('MySQL')
  })

  it('unsynced datasource shows info alert with link to sync, while still allowing SQL authoring', async () => {
    api.listSourceTables.mockResolvedValue({ items: [], total: 0, truncated: false })
    const { wrapper, router } = await mountWithRouter()

    await pickDatasource(wrapper, writerDatasource)
    expect(wrapper.get('[data-test="not-synced"]').text()).toContain('可直接编写 SQL')
    expect(wrapper.find('[data-testid="sql-workbench"]').exists()).toBe(true)

    await wrapper.get('[data-test="go-sync"]').trigger('click')
    await flushPromises()
    expect(router.currentRoute.value.fullPath).toBe(`/datasources/${writerDatasource.id}`)
  })
})

describe('SqlDatasetCreateView: dry-run (US-33, US-34)', () => {
  it('dry-runs SQL and displays inferred columns and first 100 rows preview', async () => {
    const { wrapper } = await mountWithRouter()
    await pickDatasource(wrapper, syncedDatasource)
    await setSql(wrapper, sqlOrdersDataset.sql!)

    await wrapper.get('[data-testid="sql-dry-run"]').trigger('click')
    await flushPromises()

    expect(api.dryRunSqlDataset).toHaveBeenCalledWith(
      { datasourceId: syncedDatasource.id, sql: sqlOrdersDataset.sql },
      expect.any(AbortSignal),
    )
    expect(wrapper.get('[data-testid="sql-result-summary"]').text()).toContain('返回 2 行 · 3 列')
    const chips = wrapper.findAll('[data-testid="sql-inferred-column"]').map((c) => c.text())
    expect(chips).toEqual(['region文本', 'total_amount小数', 'order_count整数'])
    expect(wrapper.findAll('.el-table__body tbody tr')).toHaveLength(2)
  })

  it('renders SQL_PARSE_ERROR with line highlight and location in workbench', async () => {
    api.dryRunSqlDataset.mockRejectedValue(
      new ApiError(422, {
        code: 'SQL_PARSE_ERROR',
        message: 'SQL 语法错误',
        requestId: 'req-parse',
        details: { line: 2, column: 8 },
      }),
    )
    const { wrapper } = await mountWithRouter()
    await pickDatasource(wrapper, syncedDatasource)
    await setSql(wrapper, 'SELECT *\nFROMM sample.orders')

    await wrapper.get('[data-testid="sql-dry-run"]').trigger('click')
    await flushPromises()

    expect(wrapper.get('[data-testid="sql-error-panel"]').text()).toContain('SQL 语法错误')
    expect(wrapper.get('[data-testid="sql-error-location"]').text()).toBe('第 2 行，第 8 列')
    expect(wrapper.get('[data-testid="sql-error-panel"]').text()).toContain('req-parse')
  })

  it('switching datasource clears previous dry-run result and aborts in-flight dry-run', async () => {
    let signal: AbortSignal | undefined
    api.dryRunSqlDataset.mockImplementationOnce((_body: unknown, s?: AbortSignal) => {
      signal = s
      return new Promise(() => undefined)
    })
    const { wrapper } = await mountWithRouter()
    await pickDatasource(wrapper, syncedDatasource)
    await setSql(wrapper, 'SELECT 1 AS a')
    await wrapper.get('[data-testid="sql-dry-run"]').trigger('click')

    expect(signal?.aborted).toBe(false)
    await pickDatasource(wrapper, mysqlDatasource)
    expect(signal?.aborted).toBe(true)
    expect(wrapper.find('[data-testid="sql-result-summary"]').exists()).toBe(false)
  })
})

describe('SqlDatasetCreateView: save and error handling (US-33)', () => {
  it('saves SQL dataset with name, description and sql, then redirects to detail without leave prompt', async () => {
    const { wrapper, router } = await mountWithRouter()
    await pickDatasource(wrapper, syncedDatasource)
    await setSql(wrapper, sqlOrdersDataset.sql!)
    await nameInput(wrapper).setValue('  各区域订单汇总 ')
    await wrapper.get('input[data-test="description-input"]').setValue(' 按区域统计 ')

    await wrapper.get('[data-test="form"]').trigger('submit')
    await flushPromises()

    expect(api.createSqlDataset).toHaveBeenCalledWith({
      name: '各区域订单汇总',
      description: '按区域统计',
      datasourceId: syncedDatasource.id,
      sql: sqlOrdersDataset.sql,
    })
    expect(ui.success).toHaveBeenCalledWith(`已新建 SQL 数据集「${sqlOrdersDataset.name}」`)
    expect(ui.confirm).not.toHaveBeenCalled()
    expect(router.currentRoute.value.fullPath).toBe(`/datasets/${sqlOrdersDataset.id}`)
  })

  it('omits description when blank and blocks save when name is empty or SQL is blank / too long', async () => {
    const { wrapper } = await mountWithRouter()
    await pickDatasource(wrapper, syncedDatasource)

    // Blank SQL disables save button.
    expect(wrapper.get('[data-test="save"]').attributes('disabled')).toBeDefined()

    // Over-length SQL disables save button.
    await setSql(wrapper, 'a'.repeat(SQL_MAX_LENGTH + 1))
    expect(wrapper.get('[data-test="save"]').attributes('disabled')).toBeDefined()

    // Valid SQL + empty name fails form validation without calling API.
    await setSql(wrapper, 'SELECT 1 AS a')
    expect(wrapper.get('[data-test="save"]').attributes('disabled')).toBeUndefined()
    await nameInput(wrapper).setValue('   ')
    await wrapper.get('[data-test="form"]').trigger('submit')
    await flushPromises()
    expect(api.createSqlDataset).not.toHaveBeenCalled()
    await vi.waitFor(() => expect(nameError(wrapper)).toBe('请输入名称'))

    // Providing name with empty description omits `description`.
    await nameInput(wrapper).setValue('新数据集')
    await wrapper.get('[data-test="form"]').trigger('submit')
    await flushPromises()
    expect(api.createSqlDataset.mock.calls[0][0]).not.toHaveProperty('description')
  })

  it('400 VALIDATION_FAILED with field=sql (COLUMN_NAME_INVALID) renders inline in workbench without toast', async () => {
    api.createSqlDataset.mockRejectedValue(
      new ApiError(400, {
        code: 'VALIDATION_FAILED',
        message: '参数不合法',
        requestId: 'req-col',
        fieldErrors: [
          { field: 'sql', code: 'COLUMN_NAME_INVALID', message: '存在重复或空列名，请使用 AS 指定别名' },
          { field: 'name', code: 'SIZE', message: '名称不合法' },
        ],
      }),
    )
    const { wrapper } = await mountWithRouter()
    await pickDatasource(wrapper, syncedDatasource)
    await setSql(wrapper, 'SELECT 1, 2')
    await nameInput(wrapper).setValue('重复列测试')

    await wrapper.get('[data-test="form"]').trigger('submit')
    await flushPromises()

    expect(wrapper.get('[data-testid="sql-error-panel"]').text()).toContain('存在重复或空列名，请使用 AS 指定别名')
    await vi.waitFor(() => expect(nameError(wrapper)).toBe('名称不合法'))
    expect(ui.showErrorToast).not.toHaveBeenCalled()
  })

  it('422 SQL_NOT_ALLOWED on save shows structured explanation in workbench', async () => {
    api.createSqlDataset.mockRejectedValue(
      new ApiError(422, {
        code: 'SQL_NOT_ALLOWED',
        message: '不允许执行该 SQL',
        requestId: 'req-deny',
        details: { reason: 'FUNCTION_NOT_ALLOWED', function: 'pg_sleep', line: 1, column: 8 },
      }),
    )
    const { wrapper } = await mountWithRouter()
    await pickDatasource(wrapper, syncedDatasource)
    await setSql(wrapper, 'SELECT pg_sleep(5)')
    await nameInput(wrapper).setValue('非法函数')

    await wrapper.get('[data-test="form"]').trigger('submit')
    await flushPromises()

    expect(wrapper.get('[data-testid="sql-error-detail"]').text()).toContain('pg_sleep')
    expect(wrapper.get('[data-testid="sql-error-location"]').text()).toBe('第 1 行，第 8 列')
  })

  it('404 DATASOURCE on save warns, clears selection and reloads datasources', async () => {
    api.createSqlDataset.mockRejectedValue(
      new ApiError(404, {
        code: 'NOT_FOUND',
        message: '数据源不存在',
        requestId: 'req-ds-gone',
        details: { resourceType: 'DATASOURCE' },
      }),
    )
    const { wrapper } = await mountWithRouter()
    await pickDatasource(wrapper, syncedDatasource)
    await setSql(wrapper, 'SELECT 1 AS a')
    await nameInput(wrapper).setValue('测试')

    await wrapper.get('[data-test="form"]').trigger('submit')
    await flushPromises()

    expect(ui.showErrorToast).toHaveBeenCalledWith({
      message: '这个数据源已被删除，请重新选择。',
      requestId: 'req-ds-gone',
    })
    expect(api.listDatasources).toHaveBeenCalledTimes(2)
    expect(wrapper.find('[data-test="pick-datasource"]').exists()).toBe(true)
  })
})

describe('SqlDatasetCreateView: unsaved leave guard (US-34)', () => {
  it('prompts "有未保存的修改" when leaving with unsaved SQL edits; cancelling stays, confirming leaves', async () => {
    const { wrapper, router } = await mountWithRouter()
    await pickDatasource(wrapper, syncedDatasource)
    await setSql(wrapper, 'SELECT region FROM sample.orders')

    // User declines leaving → stays on /datasets/new-sql.
    ui.confirm.mockRejectedValueOnce('cancel')
    await router.push('/datasets')
    await flushPromises()
    expect(ui.confirm).toHaveBeenCalledWith(
      expect.stringContaining('有未保存的修改'),
      expect.any(String),
      expect.any(Object),
    )
    expect(router.currentRoute.value.fullPath).toBe('/datasets/new-sql')

    // Browser beforeunload is prevented while dirty.
    const unload = new Event('beforeunload', { cancelable: true })
    window.dispatchEvent(unload)
    expect(unload.defaultPrevented).toBe(true)

    // User confirms leaving → navigates away.
    ui.confirm.mockResolvedValueOnce('confirm')
    await router.push('/datasets')
    await flushPromises()
    expect(router.currentRoute.value.fullPath).toBe('/datasets')
  })
})
