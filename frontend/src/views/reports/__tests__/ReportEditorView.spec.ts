// Report designer page tests (#536; PRD US-96, US-73, US-95; 架构 §3.2, §3.6, §3.7):
// create/edit flows, row/column editing & parent-reset notice, unknown template syntax read-only
// mode, unsaved leave guard (onBeforeRouteLeave + beforeunload), 409 version conflict reload,
// in-place 403 DATASOURCE_NOT_GRANTED, 403 Forbidden view, and 422 REPORT_INVALID cell highlight.
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { flushPromises, mount, type VueWrapper } from '@vue/test-utils'
import { createPinia, setActivePinia } from 'pinia'
import { createMemoryHistory, createRouter, type Router } from 'vue-router'
import { ApiError } from '../../../api/errors'
import type { CurrentUser, Dataset, Report, ReportResult, ReportTemplateDetail } from '../../../api/types'
import { inspectTemplateCompatibility } from '../../../report/compatibility'
import { useAuthStore } from '../../../stores/auth'
import { useUiStore } from '../../../stores/ui'
import { currentUsers } from '../../../test/fixtures/users'
import { NOT_GRANTED_NOTICE } from '../../../utils/datasourceAccess'
import ReportParameterBar from '../../../report/ReportParameterBar.vue'
import VisibilityDialog from '../../../components/common/VisibilityDialog.vue'
import ReportEditorView from '../ReportEditorView.vue'

const api = vi.hoisted(() => ({
  getReport: vi.fn(),
  getReportTemplate: vi.fn(),
  createReport: vi.fn(),
  updateReport: vi.fn(),
  previewReport: vi.fn(),
}))
vi.mock('../../../api/endpoints/reports', () => api)

const datasetApi = vi.hoisted(() => ({
  listDatasets: vi.fn(),
  getDataset: vi.fn(),
  listDatasetFieldValues: vi.fn(),
}))
vi.mock('../../../api/endpoints/datasets', () => datasetApi)

const uiMock = vi.hoisted(() => ({
  confirm: vi.fn(),
  success: vi.fn(),
  warning: vi.fn(),
  handleApiError: vi.fn(),
  showErrorToast: vi.fn(),
}))
vi.mock('element-plus', async (importOriginal) => ({
  ...(await importOriginal<typeof import('element-plus')>()),
  ElMessageBox: { confirm: uiMock.confirm },
  ElMessage: { success: uiMock.success, warning: uiMock.warning },
}))
vi.mock('../../../utils/handleError', () => ({
  handleApiError: uiMock.handleApiError,
  showErrorToast: uiMock.showErrorToast,
}))

const DummyView = { template: '<div data-test="dummy-route">other</div>' }

function makeRouter(): Router {
  return createRouter({
    history: createMemoryHistory(),
    routes: [
      { path: '/', component: DummyView },
      { path: '/reports', component: DummyView },
      { path: '/reports/new', component: ReportEditorView },
      { path: '/reports/:id(\\d+)', component: DummyView },
      {
        path: '/reports/:id(\\d+)/edit',
        component: ReportEditorView,
        props: (route) => ({ reportId: Number(route.params.id) }),
      },
    ],
  })
}

function makeTemplateDetail(overrides: Partial<ReportTemplateDetail> = {}): ReportTemplateDetail {
  return {
    id: 21,
    name: '华东区订单明细',
    description: '按城市分组',
    version: 3,
    template: {
      templateVersion: 1,
      rowCount: 4,
      columnCount: 4,
      sources: [{ id: 's1', name: '订单', datasetId: 1, filters: [] }],
      cells: [
        { id: 'c-a1', row: 1, column: 1, content: { type: 'TEXT', text: '标题' } },
        {
          id: 'c-a2',
          row: 2,
          column: 1,
          expand: 'DOWN',
          content: { type: 'GROUP', sourceId: 's1', fieldId: 105, direction: 'ASC' },
        },
        {
          id: 'c-c3',
          row: 3,
          column: 3,
          leftParent: { mode: 'CELL', cellId: 'c-a2' },
          content: { type: 'AGGREGATE', sourceId: 's1', fieldId: 110, aggregation: 'SUM' },
        },
      ],
    },
    ...overrides,
  }
}

function makeSavedReport(overrides: Partial<Report> = {}): Report {
  return {
    id: 21,
    name: '华东区订单明细',
    description: '按城市分组',
    visibility: 'UNPUBLISHED',
    parameters: [],
    ownerId: 2,
    ownerName: '编辑者',
    version: 4,
    createdAt: '2026-12-20T08:00:00Z',
    updatedAt: '2026-12-25T10:00:00Z',
    ...overrides,
  }
}

let wrapper: VueWrapper
let router: Router

async function mountRoute(
  path: string,
  user: CurrentUser = currentUsers.EDITOR,
): Promise<VueWrapper> {
  const pinia = createPinia()
  setActivePinia(pinia)
  const auth = useAuthStore()
  auth.user = { ...user }
  auth.loaded = true

  router = makeRouter()
  await router.push(path)
  await router.isReady()

  wrapper = mount(
    { template: '<router-view />' },
    {
      global: { plugins: [pinia, router], stubs: { VisibilityDialog: true } },
      attachTo: document.body,
    },
  )
  await flushPromises()
  return wrapper
}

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
    { id: 104, columnName: 'region', displayName: '区域', dataType: 'STRING', role: 'DIMENSION', ordinal: 3, hidden: false },
    { id: 105, columnName: 'city', displayName: '城市', dataType: 'STRING', role: 'DIMENSION', ordinal: 4, hidden: false },
    { id: 107, columnName: 'customer_name', displayName: '客户', dataType: 'STRING', role: 'DIMENSION', ordinal: 5, hidden: false },
    { id: 110, columnName: 'amount', displayName: '金额', dataType: 'DECIMAL', role: 'MEASURE', defaultAggregation: 'SUM', ordinal: 6, hidden: false },
  ],
}

function makePreviewResult(overrides: Partial<ReportResult> = {}): ReportResult {
  return {
    rowCount: 3,
    columnCount: 5,
    styles: [{ dataType: 'STRING' }, { dataType: 'DECIMAL' }],
    cells: [
      { row: 1, column: 1, value: '华东区 2026 年 6 月订单明细', style: 0 },
      { row: 2, column: 1, value: '上海', style: 0 },
      { row: 2, column: 5, value: 29638.8, style: 1 },
      { row: 3, column: 1, value: '总计', style: 0 },
      { row: 3, column: 5, value: 103974.7, style: 1 },
    ],
    notices: [],
    generatedAt: '2026-12-25T10:30:00Z',
    ...overrides,
  }
}

beforeEach(() => {
  for (const fn of [...Object.values(api), ...Object.values(datasetApi), ...Object.values(uiMock)]) {
    fn.mockReset()
  }
  api.getReport.mockImplementation((id: number) => Promise.resolve(makeSavedReport({ id, version: 3 })))
  api.getReportTemplate.mockResolvedValue(makeTemplateDetail())
  api.createReport.mockResolvedValue(makeSavedReport({ id: 55, name: '新报表', description: '说明', version: 1 }))
  api.updateReport.mockResolvedValue(makeSavedReport({ version: 4 }))
  api.previewReport.mockResolvedValue(makePreviewResult())
  datasetApi.getDataset.mockResolvedValue(SALES_DATASET)
  datasetApi.listDatasets.mockResolvedValue({
    items: [
      {
        id: 1,
        name: 'sales_orders',
        kind: 'TABLE',
        datasourceId: 10,
        datasourceName: '示例库',
        ownerId: 2,
        ownerName: '编辑者',
        version: 1,
        createdAt: '',
        updatedAt: '',
      },
    ],
    page: 1,
    size: 100,
    total: 1,
  })
  datasetApi.listDatasetFieldValues.mockResolvedValue({ values: ['华东', '华北'], truncated: false })
  uiMock.confirm.mockResolvedValue('confirm')
})

afterEach(() => {
  wrapper?.unmount()
  document.body.innerHTML = ''
})

describe('ReportEditorView: create & edit flows (#536)', () => {
  it('creates a new report with text cells and replaces URL to /reports/:id/edit', async () => {
    await mountRoute('/reports/new')

    expect(api.getReportTemplate).not.toHaveBeenCalled()
    expect(wrapper.get('[data-test="save"]').attributes('disabled')).toBeDefined()

    await wrapper.get('input[data-test="report-name-input"]').setValue('新报表')
    await wrapper.get('input[data-test="report-description-input"]').setValue('说明')
    await wrapper.get('td[data-coord="B2"]').trigger('click')
    await wrapper.get('input[data-test="text-editor-input"]').setValue('表头')
    expect(wrapper.find('[data-test="dirty-indicator"]').exists()).toBe(true)

    await wrapper.get('[data-test="save"]').trigger('click')
    await flushPromises()

    expect(api.createReport).toHaveBeenCalledOnce()
    const payload = api.createReport.mock.calls[0][0]
    expect(payload.name).toBe('新报表')
    expect(payload.description).toBe('说明')
    expect(payload.template.cells).toEqual([
      { id: expect.stringMatching(/^[A-Za-z0-9_-]{1,64}$/), row: 2, column: 2, content: { type: 'TEXT', text: '表头' } },
    ])
    expect(uiMock.success).toHaveBeenCalledWith('已保存')
    expect(router.currentRoute.value.fullPath).toBe('/reports/55/edit')
    // Did not refetch getReportTemplate right after create
    expect(api.getReportTemplate).not.toHaveBeenCalled()
    expect(wrapper.find('[data-test="dirty-indicator"]').exists()).toBe(false)
  })

  it('keeps parent cellId aligned when inserting rows, resets to AUTO with notice when deleting parent row, and saves with version', async () => {
    await mountRoute('/reports/21/edit')

    expect(api.getReportTemplate).toHaveBeenCalledWith(21, expect.any(AbortSignal))
    expect(wrapper.get('td[data-coord="C3"] [data-test="cell-parent-badge"]').text()).toBe('← A2')

    // Insert row above row 1 -> A2 moves to A3, C3 moves to C4, parent badge updates to ← A3!
    await wrapper.get('td[data-coord="A1"]').trigger('click')
    await wrapper.get('[data-test="insert-row-above"]').trigger('click')
    expect(wrapper.get('td[data-coord="C4"] [data-test="cell-parent-badge"]').text()).toBe('← A3')

    // Now delete row 3 (which holds parent A3) -> C4 moves to C3 and its leftParent resets to AUTO with notice!
    await wrapper.get('td[data-coord="A3"]').trigger('click')
    await wrapper.get('[data-test="delete-row"]').trigger('click')
    expect(wrapper.get('[data-test="parent-reset-notice"]').text()).toContain('父格 A3 已移除')
    expect(wrapper.get('[data-test="parent-reset-notice"]').text()).toContain('C3')
    expect(wrapper.find('td[data-coord="C3"] [data-test="cell-parent-badge"]').exists()).toBe(false)

    // Save sends updated template and current version
    await wrapper.get('[data-test="save"]').trigger('click')
    await flushPromises()

    expect(api.updateReport).toHaveBeenCalledOnce()
    const [id, body] = api.updateReport.mock.calls[0]
    expect(id).toBe(21)
    expect(body.version).toBe(3)
    const c3Saved = body.template.cells.find((c: { id: string }) => c.id === 'c-c3')
    expect(c3Saved.row).toBe(3)
    expect(c3Saved.column).toBe(3)
    expect(c3Saved.leftParent).toEqual({ mode: 'AUTO' })
  })
})

describe('ReportEditorView: unknown template syntax read-only mode (架构 §3.7)', () => {
  it('enters read-only mode, disables save, and explains when templateVersion is unknown', async () => {
    const futureDetail = makeTemplateDetail({
      template: {
        ...makeTemplateDetail().template,
        templateVersion: 2 as unknown as 1,
      },
    })
    api.getReportTemplate.mockResolvedValue(futureDetail)

    await mountRoute('/reports/21/edit')

    const notice = wrapper.get('[data-test="unsupported-template-notice"]')
    expect(notice.text()).toContain('只读模式')
    expect(notice.text()).toContain('templateVersion = 2')
    expect(wrapper.get('[data-test="save"]').attributes('disabled')).toBeDefined()
    expect(wrapper.get('input[data-test="report-name-input"]').attributes('disabled')).toBeDefined()
    expect(wrapper.get('[data-test="insert-row-above"]').attributes('disabled')).toBeDefined()

    // Leaving read-only view never prompts for unsaved changes
    await router.push('/reports')
    expect(uiMock.confirm).not.toHaveBeenCalled()
    expect(router.currentRoute.value.path).toBe('/reports')
  })

  it('enters read-only mode when template contains unknown cell content.type or unrecognized fields', async () => {
    const base = makeTemplateDetail()
    api.getReportTemplate.mockResolvedValue({
      ...base,
      template: {
        ...base.template,
        conditionalFormats: [],
        cells: [
          ...base.template.cells,
          { id: 'c-f1', row: 1, column: 4, content: { type: 'PIVOT', expression: 'C3*2' } },
        ],
      } as unknown as ReportTemplateDetail['template'],
    })

    await mountRoute('/reports/21/edit')

    const notice = wrapper.get('[data-test="unsupported-template-notice"]')
    expect(notice.text()).toContain('conditionalFormats')
    expect(notice.text()).toContain('PIVOT')
    expect(wrapper.get('[data-test="save"]').attributes('disabled')).toBeDefined()
    expect(wrapper.get('td[data-coord="D1"]').text()).toContain('PIVOT')
  })
})

describe('ReportEditorView: unsaved leave guard, 409 conflict, 403 and 422', () => {
  it('guards route navigation and window beforeunload only when dirty', async () => {
    await mountRoute('/reports/21/edit')

    // Clean state: beforeunload is NOT prevented
    const cleanUnload = new Event('beforeunload', { cancelable: true })
    window.dispatchEvent(cleanUnload)
    expect(cleanUnload.defaultPrevented).toBe(false)

    // Edit title cell -> becomes dirty
    await wrapper.get('td[data-coord="A1"]').trigger('click')
    await wrapper.get('input[data-test="text-editor-input"]').setValue('新标题')

    const dirtyUnload = new Event('beforeunload', { cancelable: true })
    window.dispatchEvent(dirtyUnload)
    expect(dirtyUnload.defaultPrevented).toBe(true)

    // Route leave cancelled -> stays on /reports/21/edit
    uiMock.confirm.mockRejectedValueOnce('cancel')
    await router.push('/reports')
    expect(uiMock.confirm).toHaveBeenCalledOnce()
    expect(router.currentRoute.value.path).toBe('/reports/21/edit')

    // Route leave confirmed -> navigates to /reports
    uiMock.confirm.mockResolvedValueOnce('confirm')
    await router.push('/reports')
    expect(uiMock.confirm).toHaveBeenCalledTimes(2)
    expect(router.currentRoute.value.path).toBe('/reports')
  })

  it('handles 409 VERSION_CONFLICT on save and reloads latest template via useConflictReload (US-73)', async () => {
    await mountRoute('/reports/21/edit')

    await wrapper.get('input[data-test="report-name-input"]').setValue('本地改动名称')
    await wrapper.get('input[data-test="text-editor-input"]').setValue('本地内容')
    expect(wrapper.get('[data-test="undo"]').attributes('disabled')).toBeUndefined()
    const conflictErr = new ApiError(409, {
      code: 'VERSION_CONFLICT',
      message: '报表已被他人修改，请重新加载',
    })
    api.updateReport.mockRejectedValueOnce(conflictErr)

    await wrapper.get('[data-test="save"]').trigger('click')
    await flushPromises()
    expect(uiMock.handleApiError).toHaveBeenCalledWith(conflictErr, expect.any(Object))

    // Simulate ConflictDialog opening and clicking "重新加载（放弃我的修改）"
    const latestFromServer = makeTemplateDetail({ name: '服务端最新版本', version: 9 })
    api.getReportTemplate.mockResolvedValueOnce(latestFromServer)
    const uiStore = useUiStore()
    uiStore.openConflict(conflictErr)
    await uiStore.conflict?.reload()
    await flushPromises()

    expect(api.getReportTemplate).toHaveBeenCalledTimes(2)
    expect(wrapper.get('[data-test="undo"]').attributes('disabled')).toBeDefined()
    expect((wrapper.get('input[data-test="report-name-input"]').element as HTMLInputElement).value).toBe(
      '服务端最新版本',
    )
    expect(wrapper.find('[data-test="dirty-indicator"]').exists()).toBe(false)
  })

  it('shows NotGrantedNotice in place (without toast) on 403 DATASOURCE_NOT_GRANTED when opening or saving', async () => {
    const err = new ApiError(403, { code: 'DATASOURCE_NOT_GRANTED', message: NOT_GRANTED_NOTICE })
    api.getReportTemplate.mockRejectedValueOnce(err)

    await mountRoute('/reports/21/edit')
    expect(wrapper.find('[data-test="open-not-granted"]').exists()).toBe(true)
    expect(wrapper.text()).toContain(NOT_GRANTED_NOTICE)
    expect(uiMock.handleApiError).not.toHaveBeenCalled()

    wrapper.unmount()

    // Now test 403 DATASOURCE_NOT_GRANTED during save -> keeps draft and shows notice in place
    api.getReportTemplate.mockResolvedValueOnce(makeTemplateDetail())
    api.updateReport.mockRejectedValueOnce(err)
    await mountRoute('/reports/21/edit')
    await wrapper.get('input[data-test="report-name-input"]').setValue('保留的草稿')
    await wrapper.get('[data-test="save"]').trigger('click')
    await flushPromises()

    expect(wrapper.find('[data-test="save-not-granted"]').exists()).toBe(true)
    expect(uiMock.handleApiError).not.toHaveBeenCalled()
    expect((wrapper.get('input[data-test="report-name-input"]').element as HTMLInputElement).value).toBe('保留的草稿')
  })

  it('renders the 403 ForbiddenView for a report of somebody else that may be seen but not edited', async () => {
    api.getReportTemplate.mockRejectedValueOnce(new ApiError(403, { code: 'FORBIDDEN', message: '无权编辑' }))
    await mountRoute('/reports/21/edit')

    expect(wrapper.find('[data-test="report-editor-forbidden"]').exists()).toBe(true)
    expect(wrapper.text()).toContain('403')
    expect(wrapper.find('[data-test="not-visible"]').exists()).toBe(false)
    expect(uiMock.handleApiError).not.toHaveBeenCalled()
  })

  describe('a report the user may not see (#664)', () => {
    const refusal = (code: 'RESOURCE_NOT_VISIBLE' | 'REPORT_NOT_PUBLISHED') =>
      new ApiError(403, { code, message: '报表还没有发布', requestId: 'r-664' })
    const has = (name: string) => wrapper.find(`[data-test="${name}"]`).exists()

    it.each(['RESOURCE_NOT_VISIBLE', 'REPORT_NOT_PUBLISHED'] as const)('%s: said in place, not whether it is published, with a way back to the list', async (code) => {
      api.getReportTemplate.mockRejectedValueOnce(refusal(code))
      await mountRoute('/reports/21/edit')

      const notice = wrapper.get('[data-test="not-visible"]')
      expect(notice.text()).toContain('无权查看此报表')
      expect(notice.text()).toContain('你没有权限查看这份报表。')
      expect(notice.text()).toContain('r-664')
      expect(wrapper.text()).not.toMatch(/发布|403|返回首页/)
      expect(wrapper.get('[data-test="editor-title"]').text()).toBe('编辑报表')
      for (const name of ['report-editor-forbidden', 'load-error', 'report-design-grid', 'save', 'preview', 'open-view', 'set-visibility', 'report-name-input']) {
        expect(has(name), name).toBe(false)
      }
      expect(uiMock.handleApiError).not.toHaveBeenCalled()
      await wrapper.get('[data-test="not-visible-back"]').trigger('click')
      await flushPromises()
      expect(router.currentRoute.value.path).toBe('/reports')
    })

    it('another report opened afterwards is not affected, and a late refusal does not reach it', async () => {
      api.getReportTemplate.mockRejectedValueOnce(refusal('RESOURCE_NOT_VISIBLE'))
      await mountRoute('/reports/21/edit')
      let refuse!: (e: unknown) => void
      api.getReportTemplate.mockReturnValueOnce(new Promise((_resolve, reject) => (refuse = reject)))
      await router.push('/reports/22/edit')
      await flushPromises()
      expect(has('not-visible')).toBe(false)
      api.getReportTemplate.mockResolvedValueOnce(makeTemplateDetail({ id: 23, name: '报表23' }))
      await router.push('/reports/23/edit')
      await flushPromises()
      refuse(refusal('RESOURCE_NOT_VISIBLE'))
      await flushPromises()
      expect(has('not-visible')).toBe(false)
      expect(wrapper.get('[data-test="editor-title"]').text()).toBe('编辑报表「报表23」')
      expect(has('report-design-grid')).toBe(true)
    })

    it('refused when loading again after a conflict: nothing of the report stays, and leaving does not ask', async () => {
      await mountRoute('/reports/21/edit')
      await wrapper.get('input[data-test="report-name-input"]').setValue('改到一半')
      useUiStore().openConflict(new ApiError(409, { code: 'VERSION_CONFLICT', message: 'x' }))
      api.getReportTemplate.mockRejectedValueOnce(refusal('RESOURCE_NOT_VISIBLE'))
      await useUiStore().conflict?.reload()
      await flushPromises()
      expect(has('not-visible')).toBe(true)
      expect(wrapper.text()).not.toMatch(/改到一半|华东区订单明细/)
      expect(has('dirty-indicator')).toBe(false)
      await wrapper.get('[data-test="not-visible-back"]').trigger('click')
      await flushPromises()
      expect(uiMock.confirm).not.toHaveBeenCalled()
      expect(router.currentRoute.value.path).toBe('/reports')
    })
  })

  it('highlights errored cells by cellId on 422 REPORT_INVALID and locates cell on click', async () => {
    await mountRoute('/reports/21/edit')
    api.updateReport.mockRejectedValueOnce(
      new ApiError(422, {
        code: 'REPORT_INVALID',
        message: 'C3 的左父格方向不对',
        details: {
          problems: [
            {
              path: 'cells[2].leftParent',
              cellId: 'c-c3',
              reason: 'PARENT_DIRECTION',
              message: 'C3 的左父格必须是向下扩展的格子',
            },
          ],
        },
      }),
    )

    await wrapper.get('[data-test="save"]').trigger('click')
    await flushPromises()

    expect(wrapper.find('[data-test="save-error"]').exists()).toBe(true)
    expect(wrapper.get('td[data-coord="C3"]').classes()).toContain('report-design-grid__cell--error')
    expect(wrapper.get('[data-test="selected-coord"]').text()).toBe('A1')

    await wrapper.get('[data-test="problem-locate"]').trigger('click')
    expect(wrapper.get('[data-test="selected-coord"]').text()).toBe('C3')
  })
})

describe('ReportEditorView: concurrency, route switch, version chaining, cleanup and malformed templates', () => {
  it('locks editing controls while saving without clearing dirty indicator, and sends incremented version on subsequent saves', async () => {
    await mountRoute('/reports/21/edit')
    await wrapper.get('input[data-test="report-name-input"]').setValue('第一次修改')
    expect(wrapper.find('[data-test="dirty-indicator"]').exists()).toBe(true)

    let resolveSave!: (v: Report) => void
    api.updateReport.mockImplementationOnce(
      () =>
        new Promise<Report>((resolve) => {
          resolveSave = resolve
        }),
    )

    await wrapper.get('[data-test="save"]').trigger('click')
    // While in flight: inputs & grid controls are disabled, dirty indicator stays visible
    expect(wrapper.get('input[data-test="report-name-input"]').attributes('disabled')).toBeDefined()
    expect(wrapper.get('input[data-test="report-description-input"]').attributes('disabled')).toBeDefined()
    expect(wrapper.get('[data-test="insert-row-above"]').attributes('disabled')).toBeDefined()
    expect(wrapper.find('[data-test="dirty-indicator"]').exists()).toBe(true)

    resolveSave(makeSavedReport({ name: '第一次修改', version: 4 }))
    await flushPromises()
    expect(wrapper.get('input[data-test="report-name-input"]').attributes('disabled')).toBeUndefined()
    expect(wrapper.find('[data-test="dirty-indicator"]').exists()).toBe(false)

    // Second save sends updated version 4
    await wrapper.get('input[data-test="report-name-input"]').setValue('第二次修改')
    api.updateReport.mockResolvedValueOnce(makeSavedReport({ name: '第二次修改', version: 5 }))
    await wrapper.get('[data-test="save"]').trigger('click')
    await flushPromises()
    expect(api.updateReport).toHaveBeenLastCalledWith(21, expect.objectContaining({ name: '第二次修改', version: 4 }))
  })

  it('after creating a new report, a subsequent edit saves via updateReport with version 1', async () => {
    await mountRoute('/reports/new')
    await wrapper.get('input[data-test="report-name-input"]').setValue('新报表')
    await wrapper.get('[data-test="save"]').trigger('click')
    await flushPromises()
    expect(router.currentRoute.value.fullPath).toBe('/reports/55/edit')

    await wrapper.get('input[data-test="report-name-input"]').setValue('新报表v2')
    api.updateReport.mockResolvedValueOnce(makeSavedReport({ id: 55, name: '新报表v2', version: 2 }))
    await wrapper.get('[data-test="save"]').trigger('click')
    await flushPromises()

    expect(api.updateReport).toHaveBeenCalledWith(55, expect.objectContaining({ name: '新报表v2', version: 1 }))
  })

  it('isolates in-flight save across reportId switches so stale errors never leak or stick saving state', async () => {
    await mountRoute('/reports/21/edit')
    await wrapper.get('input[data-test="report-name-input"]').setValue('修改21')

    let rejectOldSave!: (err: unknown) => void
    api.updateReport.mockImplementationOnce(
      () =>
        new Promise<Report>((_resolve, reject) => {
          rejectOldSave = reject
        }),
    )

    await wrapper.get('[data-test="save"]').trigger('click')
    expect(wrapper.get('[data-test="save"]').attributes('disabled')).toBeDefined()

    // Switch to report 22 while save for 21 is still pending (user confirms leaving dirty 21)
    api.getReportTemplate.mockResolvedValueOnce(makeTemplateDetail({ id: 22, name: '报表22', version: 7 }))
    uiMock.confirm.mockResolvedValueOnce('confirm')
    await router.push('/reports/22/edit')
    await flushPromises()

    expect(router.currentRoute.value.path).toBe('/reports/22/edit')
    expect((wrapper.get('input[data-test="report-name-input"]').element as HTMLInputElement).value).toBe('报表22')
    // New page is NOT stuck in saving state
    expect(wrapper.get('input[data-test="report-name-input"]').attributes('disabled')).toBeUndefined()

    // Old save rejects with 403 DATASOURCE_NOT_GRANTED -> must NOT pollute report 22
    rejectOldSave(new ApiError(403, { code: 'DATASOURCE_NOT_GRANTED', message: NOT_GRANTED_NOTICE }))
    await flushPromises()
    expect(wrapper.find('[data-test="save-not-granted"]').exists()).toBe(false)
    expect(uiMock.handleApiError).not.toHaveBeenCalled()
  })

  it('guards same-route reportId switch with onBeforeRouteUpdate and aborts stale getReportTemplate requests', async () => {
    await mountRoute('/reports/21/edit')
    await wrapper.get('input[data-test="report-name-input"]').setValue('21未保存改动')

    // Cancel switching from 21 to 22 -> stays on 21
    uiMock.confirm.mockRejectedValueOnce('cancel')
    await router.push('/reports/22/edit')
    expect(uiMock.confirm).toHaveBeenCalledOnce()
    expect(router.currentRoute.value.path).toBe('/reports/21/edit')

    // Confirm switching to 22, then immediately switch to 23 while 22 is still loading
    let signal22: AbortSignal | undefined
    let resolve22!: (v: ReportTemplateDetail) => void
    api.getReportTemplate.mockImplementationOnce(
      (_id: number, signal?: AbortSignal) =>
        new Promise<ReportTemplateDetail>((resolve) => {
          signal22 = signal
          resolve22 = resolve
        }),
    )
    uiMock.confirm.mockResolvedValueOnce('confirm')
    await router.push('/reports/22/edit')
    expect(signal22?.aborted).toBe(false)

    api.getReportTemplate.mockResolvedValueOnce(makeTemplateDetail({ id: 23, name: '报表23', version: 2 }))
    await router.push('/reports/23/edit')
    await flushPromises()

    expect(signal22?.aborted).toBe(true)
    expect((wrapper.get('input[data-test="report-name-input"]').element as HTMLInputElement).value).toBe('报表23')

    // Late resolution of 22 is ignored and does not overwrite 23
    resolve22(makeTemplateDetail({ id: 22, name: '过期报表22', version: 1 }))
    await flushPromises()
    expect((wrapper.get('input[data-test="report-name-input"]').element as HTMLInputElement).value).toBe('报表23')
  })

  it('removes window beforeunload listener on unmount', async () => {
    await mountRoute('/reports/21/edit')
    await wrapper.get('input[data-test="report-name-input"]').setValue('未保存')

    const beforeUnmount = new Event('beforeunload', { cancelable: true })
    window.dispatchEvent(beforeUnmount)
    expect(beforeUnmount.defaultPrevented).toBe(true)

    wrapper.unmount()
    const afterUnmount = new Event('beforeunload', { cancelable: true })
    window.dispatchEvent(afterUnmount)
    expect(afterUnmount.defaultPrevented).toBe(false)
  })

  it('handles null or malformed template payloads safely in read-only mode without crashing', async () => {
    api.getReportTemplate.mockResolvedValueOnce({
      id: 21,
      name: '异常结构报表',
      description: null,
      version: 1,
      template: null as unknown as ReportTemplateDetail['template'],
    })

    await mountRoute('/reports/21/edit')
    expect(wrapper.find('[data-test="unsupported-template-notice"]').exists()).toBe(true)
    expect(wrapper.find('[data-test="report-design-grid"]').exists()).toBe(false)
    expect(wrapper.find('[data-test="save"]').exists()).toBe(false)
    expect(wrapper.get('input[data-test="report-name-input"]').attributes('disabled')).toBeDefined()

    wrapper.unmount()

    // Future template with missing cell content still renders safely in read-only mode
    api.getReportTemplate.mockResolvedValueOnce({
      id: 21,
      name: '缺内容格报表',
      description: null,
      version: 1,
      template: {
        templateVersion: 1,
        rowCount: 2,
        columnCount: 2,
        sources: [],
        cells: [{ id: 'c-future', row: 1, column: 1 } as unknown as ReportTemplateDetail['template']['cells'][number]],
      },
    })
    await mountRoute('/reports/21/edit')
    expect(wrapper.find('[data-test="unsupported-template-notice"]').exists()).toBe(true)
    expect(wrapper.get('td[data-coord="A1"]').text()).toContain('[不支持的格子]')
    expect(wrapper.get('[data-test="save"]').attributes('disabled')).toBeDefined()
  })
})

function findSelectByTestId(w: VueWrapper, testId: string) {
  const found = w.findAllComponents({ name: 'ElSelect' }).find((c) => c.attributes('data-test') === testId)
  if (!found) throw new Error(`ElSelect with data-test="${testId}" not found`)
  return found
}

describe('ReportEditorView: source, binding, parent panels, T1 workflow & preview (#537)', () => {
  // This full 12-step UI workflow takes about 5s on CI. Give only this test extra time.
  it('builds CR-008 T1 end-to-end (source + filters + GROUP/DETAIL/VALUE/AGGREGATE + parents + text-once warning + preview + save)', { timeout: 15_000 }, async ({ signal }) => {
    const wrapper = await mountRoute('/reports/new')

    await wrapper.get('input[data-test="report-name-input"]').setValue('华东区 2026 年 6 月订单明细')

    // 1. Add source "订单" bound to sales_orders (dataset 1)
    await wrapper.get('[data-test="add-source-btn"]').trigger('click')
    await flushPromises()
    findSelectByTestId(wrapper, 'new-source-dataset-select').vm.$emit('update:modelValue', 1)
    await flushPromises()
    await wrapper.get('input[data-test="new-source-name-input"]').setValue('订单')
    await wrapper.get('[data-test="confirm-add-source"]').trigger('click')
    await flushPromises()
    expect(datasetApi.getDataset).toHaveBeenCalledWith(1, expect.any(AbortSignal))

    // 2. Add two fixed filters: order_date BETWEEN 2026-06-01..2026-06-30, region EQ 华东
    findSelectByTestId(wrapper, 'add-source-filter-select').vm.$emit('update:modelValue', 102)
    await flushPromises()
    const filterItems1 = wrapper.findAll('[data-test="source-filter-item"]')
    expect(filterItems1).toHaveLength(1)
    filterItems1[0].findComponent({ name: 'FilterControl' }).vm.$emit('operator', 'BETWEEN')
    await flushPromises()
    filterItems1[0].findComponent({ name: 'FilterControl' }).vm.$emit('values', ['2026-06-01', '2026-06-30'])
    await flushPromises()

    findSelectByTestId(wrapper, 'add-source-filter-select').vm.$emit('update:modelValue', 104)
    await flushPromises()
    const filterItems2 = wrapper.findAll('[data-test="source-filter-item"]')
    expect(filterItems2).toHaveLength(2)
    filterItems2[1].findComponent({ name: 'FilterControl' }).vm.$emit('values', ['华东'])
    await flushPromises()

    // 3. Title & headers
    await wrapper.get('td[data-coord="A1"]').trigger('click')
    await wrapper.get('input[data-test="text-editor-input"]').setValue('华东区 2026 年 6 月订单明细')
    for (const [coord, label] of [
      ['A2', '城市'],
      ['B2', '订单号'],
      ['C2', '日期'],
      ['D2', '客户'],
      ['E2', '金额'],
    ] as const) {
      await wrapper.get(`td[data-coord="${coord}"]`).trigger('click')
      await wrapper.get('input[data-test="text-editor-input"]').setValue(label)
    }

    // 4. A3 = GROUP(city) DOWN ASC
    await wrapper.get('td[data-coord="A3"]').trigger('click')
    findSelectByTestId(wrapper, 'cell-kind-select').vm.$emit('update:modelValue', 'GROUP')
    await flushPromises()
    findSelectByTestId(wrapper, 'cell-field-select').vm.$emit('update:modelValue', 105)
    await flushPromises()
    expect(wrapper.get('td[data-coord="A3"] [data-test="cell-text"]').text()).toBe('↓分组 · 城市')
    const a3CellId = wrapper.get('td[data-coord="A3"]').attributes('data-cell-id')!
    expect(a3CellId).toBeTruthy()

    // 5. B3 = DETAIL(order_id) DOWN, sorts: order_date ASC, order_id ASC
    await wrapper.get('td[data-coord="B3"]').trigger('click')
    findSelectByTestId(wrapper, 'cell-kind-select').vm.$emit('update:modelValue', 'DETAIL')
    await flushPromises()
    findSelectByTestId(wrapper, 'cell-field-select').vm.$emit('update:modelValue', 101)
    await flushPromises()
    // Default sort is order_id; change first sort to order_date (102) and add second sort order_id (101)
    const detailSortField = wrapper
      .findAllComponents({ name: 'ElSelect' })
      .find((c) => c.attributes('data-test') === 'detail-sort-field')!
    detailSortField.vm.$emit('update:modelValue', 102)
    await flushPromises()
    await wrapper.get('[data-test="add-detail-sort"]').trigger('click')
    await flushPromises()
    expect(wrapper.findAll('[data-test="detail-sort-item"]')).toHaveLength(2)
    expect(wrapper.get('td[data-coord="B3"] [data-test="cell-text"]').text()).toBe('↓明细 · 订单号')
    expect(wrapper.get('[data-test="auto-parent-info"]').text()).toContain('A3')

    // 6. C3/D3/E3 = VALUE(order_date / customer_name / amount)
    for (const [coord, fieldId, text] of [
      ['C3', 102, '取值 · 日期'],
      ['D3', 107, '取值 · 客户'],
      ['E3', 110, '取值 · 金额'],
    ] as const) {
      await wrapper.get(`td[data-coord="${coord}"]`).trigger('click')
      findSelectByTestId(wrapper, 'cell-kind-select').vm.$emit('update:modelValue', 'VALUE')
      await flushPromises()
      findSelectByTestId(wrapper, 'cell-field-select').vm.$emit('update:modelValue', fieldId)
      await flushPromises()
      expect(wrapper.get(`td[data-coord="${coord}"] [data-test="cell-text"]`).text()).toBe(text)
    }

    // 7. D4/E4 = subtotal AGGREGATE with explicit leftParent CELL -> A3
    await wrapper.get('td[data-coord="D4"]').trigger('click')
    findSelectByTestId(wrapper, 'cell-kind-select').vm.$emit('update:modelValue', 'AGGREGATE')
    await flushPromises()
    findSelectByTestId(wrapper, 'cell-field-select').vm.$emit('update:modelValue', 107)
    await flushPromises()
    findSelectByTestId(wrapper, 'aggregate-select').vm.$emit('update:modelValue', 'COUNT_DISTINCT')
    await flushPromises()
    findSelectByTestId(wrapper, 'left-parent-mode-select').vm.$emit('update:modelValue', 'CELL')
    await flushPromises()
    findSelectByTestId(wrapper, 'left-parent-cell-select').vm.$emit('update:modelValue', a3CellId)
    await flushPromises()
    expect(wrapper.get('td[data-coord="D4"] [data-test="cell-text"]').text()).toBe('去重计数 · 客户')
    expect(wrapper.get('td[data-coord="D4"] [data-test="cell-parent-badge"]').text()).toBe('← A3')

    await wrapper.get('td[data-coord="E4"]').trigger('click')
    findSelectByTestId(wrapper, 'cell-kind-select').vm.$emit('update:modelValue', 'AGGREGATE')
    await flushPromises()
    findSelectByTestId(wrapper, 'cell-field-select').vm.$emit('update:modelValue', 110)
    await flushPromises()
    findSelectByTestId(wrapper, 'left-parent-mode-select').vm.$emit('update:modelValue', 'CELL')
    await flushPromises()
    findSelectByTestId(wrapper, 'left-parent-cell-select').vm.$emit('update:modelValue', a3CellId)
    await flushPromises()
    expect(wrapper.get('td[data-coord="E4"] [data-test="cell-text"]').text()).toBe('求和 · 金额')

    // 8. B4 = TEXT "小计" -> automatically follows A3 via D4, NOT flagged as once, stays AUTO!
    await wrapper.get('td[data-coord="B4"]').trigger('click')
    await wrapper.get('input[data-test="text-editor-input"]').setValue('小计')
    await flushPromises()
    expect(wrapper.get('[data-test="auto-parent-info"]').text()).toContain('A3')
    expect(wrapper.find('[data-test="text-once-warning"]').exists()).toBe(false)

    // 9. F4 = TEXT "含税" -> inside A3's block with no anchors -> shows text-once badge & warning!
    await wrapper.get('td[data-coord="F4"]').trigger('click')
    await wrapper.get('input[data-test="text-editor-input"]').setValue('含税')
    await flushPromises()
    expect(wrapper.find('td[data-coord="F4"] [data-test="cell-once-badge"]').exists()).toBe(true)
    expect(wrapper.find('[data-test="text-once-warning"]').exists()).toBe(true)

    // 10. Row 5 totals
    await wrapper.get('td[data-coord="A5"]').trigger('click')
    await wrapper.get('input[data-test="text-editor-input"]').setValue('总计')
    await wrapper.get('td[data-coord="D5"]').trigger('click')
    findSelectByTestId(wrapper, 'cell-kind-select').vm.$emit('update:modelValue', 'AGGREGATE')
    await flushPromises()
    findSelectByTestId(wrapper, 'cell-field-select').vm.$emit('update:modelValue', 107)
    await flushPromises()
    await wrapper.get('td[data-coord="E5"]').trigger('click')
    findSelectByTestId(wrapper, 'cell-kind-select').vm.$emit('update:modelValue', 'AGGREGATE')
    await flushPromises()
    findSelectByTestId(wrapper, 'cell-field-select').vm.$emit('update:modelValue', 110)
    await flushPromises()

    // A timeout does not stop this async function. Never enqueue a preview for the next test.
    signal.throwIfAborted()

    // 11. Preview renders ReportTable and notices
    api.previewReport.mockResolvedValueOnce(
      makePreviewResult({
        notices: [{ code: 'SAMPLE_NOTICE', message: '示例提示信息' }],
      }),
    )
    await wrapper.get('[data-test="preview"]').trigger('click')
    await flushPromises()

    expect(api.previewReport).toHaveBeenCalledOnce()
    const previewTemplate = api.previewReport.mock.calls[0][0].template
    expect(inspectTemplateCompatibility(previewTemplate)).toEqual({ supported: true, reasons: [] })
    expect(previewTemplate.sources).toEqual([
      {
        id: 's1',
        name: '订单',
        datasetId: 1,
        filters: [
          { fieldId: 102, operator: 'BETWEEN', values: ['2026-06-01', '2026-06-30'] },
          { fieldId: 104, operator: 'EQ', values: ['华东'] },
        ],
      },
    ])
    // B4 leftParent was NOT rewritten to CELL; remains undefined / AUTO
    const b4 = previewTemplate.cells.find((c: { row: number; column: number }) => c.row === 4 && c.column === 2)
    expect(b4.leftParent === undefined || b4.leftParent.mode === 'AUTO').toBe(true)
    const d4 = previewTemplate.cells.find((c: { row: number; column: number }) => c.row === 4 && c.column === 4)
    expect(d4.leftParent).toEqual({ mode: 'CELL', cellId: a3CellId })

    expect(wrapper.find('[data-testid="report-table"]').exists()).toBe(true)
    expect(wrapper.get('[data-test="preview-notice"]').text()).toContain('示例提示信息')
    expect(wrapper.text()).toContain('103974.7')

    // 12. Save sends the complete template
    await wrapper.get('[data-test="save"]').trigger('click')
    await flushPromises()
    expect(api.createReport).toHaveBeenCalledOnce()
  })

  it('cancels stale preview requests, marks preview stale on edit, and handles preview errors with cell location', async () => {
    await mountRoute('/reports/21/edit')

    // Race cancellation: trigger preview #1, cancel it while pending, then trigger preview #2
    let signal1: AbortSignal | undefined
    let resolve1!: (v: ReportResult) => void
    api.previewReport.mockImplementationOnce(
      (_body: unknown, signal?: AbortSignal) =>
        new Promise<ReportResult>((resolve) => {
          signal1 = signal
          resolve1 = resolve
        }),
    )
    await wrapper.get('[data-test="preview"]').trigger('click')
    expect(signal1?.aborted).toBe(false)

    await wrapper.get('[data-test="preview-cancel"]').trigger('click')
    expect(signal1?.aborted).toBe(true)
    // Cancelling the first preview (no previous result) renders a clear empty state instead of a blank header
    expect(wrapper.find('[data-test="preview-empty"]').exists()).toBe(true)

    api.previewReport.mockResolvedValueOnce(makePreviewResult({ cells: [{ row: 1, column: 1, value: '最新结果', style: 0 }] }))
    await wrapper.get('[data-test="preview-refresh"]').trigger('click')
    await flushPromises()
    expect(wrapper.text()).toContain('最新结果')

    // Late resolution of #1 is ignored
    resolve1(makePreviewResult({ cells: [{ row: 1, column: 1, value: '过期结果', style: 0 }] }))
    await flushPromises()
    expect(wrapper.text()).toContain('最新结果')
    expect(wrapper.text()).not.toContain('过期结果')

    // Editing template while another preview is in flight aborts it and marks previous preview stale
    let signalInFlight: AbortSignal | undefined
    api.previewReport.mockImplementationOnce(
      (_body: unknown, signal?: AbortSignal) =>
        new Promise<ReportResult>(() => {
          signalInFlight = signal
        }),
    )
    await wrapper.get('[data-test="preview-refresh"]').trigger('click')
    expect(signalInFlight?.aborted).toBe(false)

    await wrapper.get('td[data-coord="A1"]').trigger('click')
    await wrapper.get('input[data-test="text-editor-input"]').setValue('改过标题')
    expect(signalInFlight?.aborted).toBe(true)
    expect(wrapper.find('[data-test="preview-stale-tag"]').exists()).toBe(true)

    // Starting refresh on a stale preview and cancelling keeps the stale warning on the old result!
    let signalRetryCancel: AbortSignal | undefined
    api.previewReport.mockImplementationOnce(
      (_body: unknown, signal?: AbortSignal) =>
        new Promise<ReportResult>(() => {
          signalRetryCancel = signal
        }),
    )
    await wrapper.get('[data-test="preview-refresh"]').trigger('click')
    expect(signalRetryCancel?.aborted).toBe(false)
    await wrapper.get('[data-test="preview-cancel"]').trigger('click')
    expect(signalRetryCancel?.aborted).toBe(true)
    expect(wrapper.find('[data-test="preview-stale-tag"]').exists()).toBe(true)
    expect(wrapper.text()).toContain('最新结果')

    // Preview 422 REPORT_INVALID with cellId + relatedCellId -> highlights both & shows reason advice
    api.previewReport.mockRejectedValueOnce(
      new ApiError(422, {
        code: 'REPORT_INVALID',
        message: 'C3 会和 A2 展开的行重叠',
        details: {
          problems: [
            {
              path: 'cells[2].leftParent',
              cellId: 'c-c3',
              relatedCellId: 'c-a2',
              reason: 'CELLS_OVERLAP',
              message: 'C3 会和 A2 展开的行重叠',
            },
          ],
        },
      }),
    )
    await wrapper.get('[data-test="preview-refresh"]').trigger('click')
    await flushPromises()

    expect(wrapper.get('td[data-coord="C3"]').classes()).toContain('report-design-grid__cell--error')
    expect(wrapper.get('td[data-coord="A2"]').classes()).toContain('report-design-grid__cell--related-error')
    expect(wrapper.get('[data-test="preview-problem-advice"]').text()).toContain('调整其中一格的左父格')

    await wrapper.get('[data-test="preview-problem-locate"]').trigger('click')
    expect(wrapper.get('[data-test="selected-coord"]').text()).toBe('C3')
    await wrapper.get('[data-test="preview-problem-locate-related"]').trigger('click')
    expect(wrapper.get('[data-test="selected-coord"]').text()).toBe('A2')

    // Preview 422 REPORT_DATA_INVALID with cellId -> highlights cell, shows VALUE_NOT_UNIQUE advice & locates
    api.previewReport.mockRejectedValueOnce(
      new ApiError(422, {
        code: 'REPORT_DATA_INVALID',
        message: 'C3 取值不唯一',
        details: { reason: 'VALUE_NOT_UNIQUE', cellId: 'c-c3' },
      }),
    )
    await wrapper.get('[data-test="preview-refresh"]').trigger('click')
    await flushPromises()
    expect(wrapper.get('[data-test="preview-data-invalid-advice"]').text()).toContain('改为「分组」或「汇总」')
    await wrapper.get('[data-test="preview-data-locate"]').trigger('click')
    expect(wrapper.get('[data-test="selected-coord"]').text()).toBe('C3')

    // Preview 422 REPORT_TOO_LARGE
    api.previewReport.mockRejectedValueOnce(
      new ApiError(422, {
        code: 'REPORT_TOO_LARGE',
        message: '结果超出上限',
        details: { limit: 'RESULT_CELLS', max: 100000 },
      }),
    )
    await wrapper.get('[data-test="preview-refresh"]').trigger('click')
    await flushPromises()
    expect(wrapper.get('[data-test="preview-limit-detail"]').text()).toContain('100000')

    // Preview 503 QUERY_BUSY -> shows in-place retry
    api.previewReport.mockRejectedValueOnce(
      new ApiError(503, { code: 'QUERY_BUSY', message: '数据源繁忙' }),
    )
    await wrapper.get('[data-test="preview-refresh"]').trigger('click')
    await flushPromises()
    expect(wrapper.find('[data-test="preview-retry"]').exists()).toBe(true)

    // Preview 403 DATASOURCE_NOT_GRANTED -> in-place NotGrantedNotice, no toast
    api.previewReport.mockRejectedValueOnce(
      new ApiError(403, { code: 'DATASOURCE_NOT_GRANTED', message: NOT_GRANTED_NOTICE }),
    )
    await wrapper.get('[data-test="preview-refresh"]').trigger('click')
    await flushPromises()
    expect(wrapper.find('[data-test="preview-not-granted"]').exists()).toBe(true)
    expect(uiMock.handleApiError).not.toHaveBeenCalled()
  })

  it('shows NotGrantedNotice in place in source panel when getDataset returns 403 DATASOURCE_NOT_GRANTED without crashing', async () => {
    datasetApi.getDataset.mockRejectedValueOnce(
      new ApiError(403, { code: 'DATASOURCE_NOT_GRANTED', message: NOT_GRANTED_NOTICE }),
    )
    await mountRoute('/reports/21/edit')

    expect(wrapper.find('[data-test="source-not-granted"]').exists()).toBe(true)
    expect(wrapper.text()).toContain(NOT_GRANTED_NOTICE)
    expect(uiMock.handleApiError).not.toHaveBeenCalled()
    // Grid still renders fallback labels safely
    expect(wrapper.get('td[data-coord="A2"] [data-test="cell-text"]').text()).toBe('↓分组 · 字段 #105')
  })

  it('removes source after confirmation, clears bound cells referencing it, and resets dependent parents', async () => {
    await mountRoute('/reports/21/edit')
    expect(wrapper.get('td[data-coord="A2"] [data-test="cell-text"]').text()).toBe('↓分组 · 城市')
    expect(wrapper.get('td[data-coord="C3"] [data-test="cell-text"]').text()).toBe('求和 · 金额')

    uiMock.confirm.mockResolvedValueOnce('confirm')
    await wrapper.get('[data-test="remove-source-btn"]').trigger('click')
    await flushPromises()

    expect(uiMock.confirm).toHaveBeenCalledOnce()
    expect(wrapper.find('[data-test="source-empty"]').exists()).toBe(true)
    expect(wrapper.get('td[data-coord="A2"] [data-test="cell-text"]').text()).toBe('')
    expect(wrapper.get('td[data-coord="C3"] [data-test="cell-text"]').text()).toBe('')
    // Text cell A1 survives
    expect(wrapper.get('td[data-coord="A1"] [data-test="cell-text"]').text()).toBe('标题')
  })

  it('does not refetch failed source dataset on unrelated edits, and retries only when user clicks retry', async () => {
    datasetApi.getDataset.mockRejectedValueOnce(
      new ApiError(500, { code: 'INTERNAL_ERROR', message: '数据集读取临时失败', requestId: 'req-ds-500' }),
    )
    await mountRoute('/reports/21/edit')

    expect(datasetApi.getDataset).toHaveBeenCalledTimes(1)
    expect(wrapper.find('[data-test="source-dataset-error"]').exists()).toBe(true)

    // Editing a cell in the grid must NOT re-trigger getDataset or clear the error notice
    await wrapper.get('td[data-coord="A1"]').trigger('click')
    await wrapper.get('input[data-test="text-editor-input"]').setValue('新标题')
    await flushPromises()
    expect(datasetApi.getDataset).toHaveBeenCalledTimes(1)
    expect(wrapper.find('[data-test="source-dataset-error"]').exists()).toBe(true)

    // Clicking "重试加载字段" explicitly retries with force=true and resolves field names
    datasetApi.getDataset.mockResolvedValueOnce(SALES_DATASET)
    await wrapper.get('[data-test="retry-source-dataset"]').trigger('click')
    await flushPromises()
    expect(datasetApi.getDataset).toHaveBeenCalledTimes(2)
    expect(wrapper.find('[data-test="source-dataset-error"]').exists()).toBe(false)
    expect(wrapper.get('td[data-coord="A2"] [data-test="cell-text"]').text()).toBe('↓分组 · 城市')
  })

  it('aborts in-flight preview when saving (locking source/cell panels & preview button) and on route switch / unmount', async () => {
    await mountRoute('/reports/21/edit')

    let previewSignal: AbortSignal | undefined
    api.previewReport.mockImplementationOnce(
      (_body: unknown, signal?: AbortSignal) =>
        new Promise<ReportResult>(() => {
          previewSignal = signal
        }),
    )
    await wrapper.get('[data-test="preview"]').trigger('click')
    expect(previewSignal?.aborted).toBe(false)

    // Clicking Save aborts the in-flight preview and disables source/cell panels + preview button
    let resolveSave!: (r: Report) => void
    api.updateReport.mockImplementationOnce(
      () =>
        new Promise<Report>((resolve) => {
          resolveSave = resolve
        }),
    )
    await wrapper.get('[data-test="save"]').trigger('click')
    expect(previewSignal?.aborted).toBe(true)
    expect(wrapper.get('[data-test="preview"]').attributes('disabled')).toBeDefined()
    expect(wrapper.get('input[data-test="source-name-input"]').attributes('disabled')).toBeDefined()
    expect(findSelectByTestId(wrapper, 'cell-kind-select').props('disabled')).toBe(true)

    resolveSave(makeSavedReport({ version: 4 }))
    await flushPromises()
    expect(wrapper.get('[data-test="preview"]').attributes('disabled')).toBeUndefined()

    // Start another preview and switch route -> in-flight preview is aborted
    let routeSwitchSignal: AbortSignal | undefined
    api.previewReport.mockImplementationOnce(
      (_body: unknown, signal?: AbortSignal) =>
        new Promise<ReportResult>(() => {
          routeSwitchSignal = signal
        }),
    )
    await wrapper.get('[data-test="preview"]').trigger('click')
    expect(routeSwitchSignal?.aborted).toBe(false)

    api.getReportTemplate.mockResolvedValueOnce(makeTemplateDetail({ id: 22, name: '另一张报表', version: 2 }))
    await router.push('/reports/22/edit')
    await flushPromises()
    expect(routeSwitchSignal?.aborted).toBe(true)

    // Start preview on 22 and unmount -> in-flight preview is aborted
    let unmountSignal: AbortSignal | undefined
    api.previewReport.mockImplementationOnce(
      (_body: unknown, signal?: AbortSignal) =>
        new Promise<ReportResult>(() => {
          unmountSignal = signal
        }),
    )
    await wrapper.get('[data-test="preview"]').trigger('click')
    expect(unmountSignal?.aborted).toBe(false)

    wrapper.unmount()
    expect(unmountSignal?.aborted).toBe(true)
  })

  it('does not refetch previous report datasets while switching reports (normal load, 403, 404) and aborts in-flight dataset loads (#551)', async () => {
    const secondDataset: Dataset = {
      ...SALES_DATASET,
      id: 2,
      name: 'inventory_items',
      fields: [
        { id: 201, columnName: 'sku', displayName: 'SKU', dataType: 'STRING', role: 'DIMENSION', ordinal: 1, hidden: false },
      ],
    }
    const report22Detail = makeTemplateDetail({
      id: 22,
      name: '库存报表',
      version: 2,
      template: {
        templateVersion: 1,
        rowCount: 3,
        columnCount: 3,
        sources: [{ id: 's1', name: '库存', datasetId: 2, filters: [] }],
        cells: [
          {
            id: 'c-sku',
            row: 1,
            column: 1,
            expand: 'DOWN',
            content: { type: 'GROUP', sourceId: 's1', fieldId: 201, direction: 'ASC' },
          },
        ],
      },
    })

    // 1. Open report 21 (uses dataset 1)
    await mountRoute('/reports/21/edit')
    expect(datasetApi.getDataset).toHaveBeenCalledTimes(1)
    expect(datasetApi.getDataset).toHaveBeenCalledWith(1, expect.any(AbortSignal))
    datasetApi.getDataset.mockClear()

    // 2. Switch to report 22 (uses dataset 2) while getReportTemplate(22) is pending
    let resolve22!: (v: ReportTemplateDetail) => void
    api.getReportTemplate.mockImplementationOnce(
      () =>
        new Promise<ReportTemplateDetail>((resolve) => {
          resolve22 = resolve
        }),
    )
    datasetApi.getDataset.mockResolvedValueOnce(secondDataset)

    await router.push('/reports/22/edit')
    await flushPromises()
    // Must NOT refetch old dataset 1 while loading report 22
    expect(datasetApi.getDataset).not.toHaveBeenCalled()

    resolve22(report22Detail)
    await flushPromises()
    expect(datasetApi.getDataset).toHaveBeenCalledTimes(1)
    expect(datasetApi.getDataset).toHaveBeenCalledWith(2, expect.any(AbortSignal))
    expect(wrapper.get('td[data-coord="A1"] [data-test="cell-text"]').text()).toBe('↓分组 · SKU')

    // 3. Switch from report 22 (dataset 2) to report 23 which returns 403 FORBIDDEN
    datasetApi.getDataset.mockClear()
    let reject23!: (err: unknown) => void
    api.getReportTemplate.mockImplementationOnce(
      () =>
        new Promise<ReportTemplateDetail>((_resolve, reject) => {
          reject23 = reject
        }),
    )
    await router.push('/reports/23/edit')
    await flushPromises()
    expect(datasetApi.getDataset).not.toHaveBeenCalled()

    reject23(new ApiError(403, { code: 'FORBIDDEN', message: '无权编辑' }))
    await flushPromises()
    expect(wrapper.find('[data-test="report-editor-forbidden"]').exists()).toBe(true)
    expect(datasetApi.getDataset).not.toHaveBeenCalled()

    // 4. Switch to report 24 (dataset 1) with an in-flight getDataset(1), then switch to report 25 (404 NOT_FOUND)
    let staleDatasetSignal: AbortSignal | undefined
    let rejectStaleDataset!: (err: unknown) => void
    api.getReportTemplate.mockResolvedValueOnce(makeTemplateDetail({ id: 24, name: '报表24', version: 1 }))
    datasetApi.getDataset.mockImplementationOnce(
      (_id: number, signal?: AbortSignal) =>
        new Promise<Dataset>((_resolve, reject) => {
          staleDatasetSignal = signal
          rejectStaleDataset = reject
        }),
    )
    await router.push('/reports/24/edit')
    await flushPromises()
    expect(datasetApi.getDataset).toHaveBeenCalledTimes(1)
    expect(datasetApi.getDataset).toHaveBeenCalledWith(1, expect.any(AbortSignal))
    expect(staleDatasetSignal?.aborted).toBe(false)
    datasetApi.getDataset.mockClear()

    let reject25!: (err: unknown) => void
    api.getReportTemplate.mockImplementationOnce(
      () =>
        new Promise<ReportTemplateDetail>((_resolve, reject) => {
          reject25 = reject
        }),
    )
    await router.push('/reports/25/edit')
    await flushPromises()
    // In-flight dataset load from report 24 is aborted immediately and no new getDataset is issued
    expect(staleDatasetSignal?.aborted).toBe(true)
    expect(datasetApi.getDataset).not.toHaveBeenCalled()

    // Late rejection from the aborted dataset request is discarded cleanly
    rejectStaleDataset(new ApiError(500, { code: 'INTERNAL_ERROR', message: '旧数据集失败' }))
    await flushPromises()

    reject25(new ApiError(404, { code: 'NOT_FOUND', message: '报表不存在' }))
    await flushPromises()
    expect(wrapper.get('[data-test="load-error"]').attributes('data-error-kind')).toBe('not-found')
    expect(datasetApi.getDataset).not.toHaveBeenCalled()
  })

  it('does not refetch old report dataset during 409 conflict reload and aborts in-flight dataset loads (#551)', async () => {
    const secondDataset: Dataset = {
      ...SALES_DATASET,
      id: 2,
      name: 'orders_v2',
      fields: [
        { id: 205, columnName: 'province', displayName: '省份', dataType: 'STRING', role: 'DIMENSION', ordinal: 1, hidden: false },
      ],
    }

    // Open report 21 (dataset 1) with getDataset(1) still in-flight to also verify abort + stale discard on 409 reload
    let staleSignal: AbortSignal | undefined
    let resolveStaleDataset!: (ds: Dataset) => void
    datasetApi.getDataset.mockImplementationOnce(
      (_id: number, signal?: AbortSignal) =>
        new Promise<Dataset>((resolve) => {
          staleSignal = signal
          resolveStaleDataset = resolve
        }),
    )

    await mountRoute('/reports/21/edit')
    expect(datasetApi.getDataset).toHaveBeenCalledTimes(1)
    expect(datasetApi.getDataset).toHaveBeenCalledWith(1, expect.any(AbortSignal))
    expect(staleSignal?.aborted).toBe(false)

    // Save hits 409 VERSION_CONFLICT
    await wrapper.get('input[data-test="report-name-input"]').setValue('本地冲突修改')
    const conflictErr = new ApiError(409, {
      code: 'VERSION_CONFLICT',
      message: '报表已被他人修改，请重新加载',
    })
    api.updateReport.mockRejectedValueOnce(conflictErr)
    await wrapper.get('[data-test="save"]').trigger('click')
    await flushPromises()

    datasetApi.getDataset.mockClear()

    // Trigger conflict reload with deferred getReportTemplate(21)
    let resolveReload!: (v: ReportTemplateDetail) => void
    api.getReportTemplate.mockImplementationOnce(
      () =>
        new Promise<ReportTemplateDetail>((resolve) => {
          resolveReload = resolve
        }),
    )
    datasetApi.getDataset.mockResolvedValueOnce(secondDataset)

    const uiStore = useUiStore()
    uiStore.openConflict(conflictErr)
    const reloadPromise = uiStore.conflict?.reload()
    await flushPromises()

    // In-flight load for old dataset 1 was aborted and NO stale getDataset(1) was issued while reloading
    expect(staleSignal?.aborted).toBe(true)
    expect(datasetApi.getDataset).not.toHaveBeenCalled()

    // Late resolution of old dataset 1 is ignored
    resolveStaleDataset(SALES_DATASET)
    await flushPromises()

    // Server's latest version switched source to dataset 2
    resolveReload(
      makeTemplateDetail({
        id: 21,
        name: '服务端最新版本',
        version: 9,
        template: {
          templateVersion: 1,
          rowCount: 3,
          columnCount: 3,
          sources: [{ id: 's1', name: '新订单', datasetId: 2, filters: [] }],
          cells: [
            {
              id: 'c-prov',
              row: 1,
              column: 1,
              expand: 'DOWN',
              content: { type: 'GROUP', sourceId: 's1', fieldId: 205, direction: 'ASC' },
            },
          ],
        },
      }),
    )
    await reloadPromise
    await flushPromises()

    expect(datasetApi.getDataset).toHaveBeenCalledTimes(1)
    expect(datasetApi.getDataset).toHaveBeenCalledWith(2, expect.any(AbortSignal))
    expect(wrapper.get('td[data-coord="A1"] [data-test="cell-text"]').text()).toBe('↓分组 · 省份')
    expect(wrapper.find('[data-test="dirty-indicator"]').exists()).toBe(false)
  })
})

describe('ReportEditorView: report parameters (#565)', () => {
  const PARAMETERS: ReportTemplateDetail['template']['parameters'] = [
    { id: 'p-month', name: '月份', type: 'MONTH', required: true },
    {
      id: 'p-region',
      name: '区域',
      type: 'SINGLE_SELECT',
      valueType: 'STRING',
      required: false,
      optionSource: { datasetId: 2, fieldId: 201 },
      defaultValue: { mode: 'FIXED', value: '华东' },
    },
  ]

  function parameterDetail(): ReportTemplateDetail {
    const base = makeTemplateDetail()
    return {
      ...base,
      template: {
        ...base.template,
        parameters: PARAMETERS,
        sources: [
          {
            id: 's1',
            name: '订单',
            datasetId: 1,
            filters: [
              { fieldId: 102, operator: 'BETWEEN', values: [], parameterId: 'p-month', dateOffset: { unit: 'MONTH', amount: -1 } },
              { fieldId: 104, operator: 'EQ', values: [], parameterId: 'p-region' },
            ],
          },
        ],
        cells: [
          {
            id: 'c-a1',
            row: 1,
            column: 1,
            content: {
              type: 'TEXT',
              text: '',
              parts: [{ type: 'PARAMETER', parameterId: 'p-month' }, { type: 'LITERAL', text: ' 明细' }],
            },
          },
          ...base.template.cells.slice(1),
        ],
      },
    }
  }

  beforeEach(() => {
    api.getReportTemplate.mockImplementation(() => Promise.resolve(parameterDetail()))
    datasetApi.getDataset.mockImplementation((id: number) =>
      Promise.resolve(
        id === 1
          ? SALES_DATASET
          : {
              ...SALES_DATASET,
              id: 2,
              name: 'regions',
              fields: [{ ...SALES_DATASET.fields[2], id: 201, displayName: '区域名' }],
            },
      ),
    )
  })

  const bar = () => wrapper.getComponent(ReportParameterBar)

  it('opens a template with parameters for editing and saves an unrelated edit without losing any of them', async () => {
    await mountRoute('/reports/21/edit')
    expect(wrapper.find('[data-test="unsupported-template-notice"]').exists()).toBe(false)
    expect(wrapper.find('[data-test="dirty-indicator"]').exists()).toBe(false)
    expect(wrapper.get('td[data-coord="A1"]').text()).toBe('{月份} 明细')
    // Fields of the option source are loaded too, for its name and type.
    expect(datasetApi.getDataset.mock.calls.map((c) => c[0])).toEqual([1, 2])

    await wrapper.get('input[data-test="report-name-input"]').setValue('改名')
    await wrapper.get('[data-test="save"]').trigger('click')
    await flushPromises()
    expect(api.updateReport.mock.calls[0][1].template).toEqual(parameterDetail().template)
  })

  it('does not write parameters or parts into a template that has none', async () => {
    api.getReportTemplate.mockResolvedValue(makeTemplateDetail())
    await mountRoute('/reports/21/edit')
    await wrapper.get('input[data-test="report-name-input"]').setValue('改名')
    await wrapper.get('[data-test="save"]').trigger('click')
    await flushPromises()
    expect(JSON.stringify(api.updateReport.mock.calls[0][1])).not.toMatch(/parameters|parts/)
  })

  it('a cell with parameters is not editable as plain text in the grid, only in the cell panel', async () => {
    await mountRoute('/reports/21/edit')
    await wrapper.get('td[data-coord="A1"]').trigger('click')
    expect(wrapper.find('[data-test="text-editor-input"]').exists()).toBe(false)
    await wrapper.get('td[data-coord="A1"]').trigger('dblclick')
    expect(wrapper.find('[data-test="inline-text-input"]').exists()).toBe(false)

    await wrapper.get('input[data-test="text-part-literal"]').setValue(' 订单')
    findSelectByTestId(wrapper, 'insert-text-parameter').vm.$emit('update:modelValue', 'p-region')
    await flushPromises()
    expect(wrapper.get('td[data-coord="A1"]').text()).toBe('{月份} 订单{区域}')
  })

  it('adds a parameter, uses it in a filter and removes it again with a confirmation', async () => {
    api.getReportTemplate.mockResolvedValue(makeTemplateDetail())
    await mountRoute('/reports/21/edit')
    await wrapper.get('[data-test="add-parameter"]').trigger('click')
    await wrapper.get('input[data-test="parameter-name"]').setValue('城市')
    findSelectByTestId(wrapper, 'add-source-filter-select').vm.$emit('update:modelValue', 105)
    await flushPromises()
    findSelectByTestId(wrapper, 'source-filter-parameter').vm.$emit('update:modelValue', 'p1')
    await flushPromises()
    await wrapper.get('[data-test="save"]').trigger('click')
    await flushPromises()
    const saved = api.updateReport.mock.calls[0][1].template
    expect(saved.parameters).toEqual([
      { id: 'p1', name: '城市', type: 'SINGLE_SELECT', valueType: 'STRING', required: false },
    ])
    expect(saved.sources[0].filters).toEqual([{ fieldId: 105, operator: 'EQ', parameterId: 'p1' }])

    uiMock.confirm.mockRejectedValueOnce('cancel')
    await wrapper.get('[data-test="remove-parameter"]').trigger('click')
    await flushPromises()
    expect(uiMock.confirm.mock.calls[0][0]).toContain('订单 · 城市')
    expect(wrapper.find('[data-test="parameter-editor"]').exists()).toBe(true)

    await wrapper.get('[data-test="remove-parameter"]').trigger('click')
    await flushPromises()
    expect(uiMock.warning).toHaveBeenCalledWith(expect.stringContaining('1 条引用它的筛选条件'))
    await wrapper.get('[data-test="save"]').trigger('click')
    await flushPromises()
    const after = api.updateReport.mock.calls[1][1].template
    expect(after).not.toHaveProperty('parameters')
    expect(after.sources[0].filters).toEqual([])
  })

  it('previews with the values of the bar, and asks for a missing required one before sending anything', async () => {
    await mountRoute('/reports/21/edit')
    await wrapper.get('[data-test="preview"]').trigger('click')
    await flushPromises()
    expect(api.previewReport).not.toHaveBeenCalled()
    expect(bar().get('[data-parameter-id="p-month"] [data-test="param-error"]').text()).toBe('请填写必填参数')
    expect(wrapper.get('[data-test="preview-empty"]').text()).toContain('请先填好')

    bar().vm.$emit('change', 'p-month', '2026-06')
    await flushPromises()
    expect(bar().find('[data-test="param-error"]').exists()).toBe(false)
    await bar().get('[data-test="param-query"]').trigger('click')
    await flushPromises()
    expect(api.previewReport).toHaveBeenCalledTimes(1)
    // The region was not touched: left out, so its default applies.
    expect(api.previewReport.mock.calls[0][0].parameters).toEqual({ 'p-month': '2026-06' })
    expect(bar().find('[data-test="param-stale"]').exists()).toBe(false)

    bar().vm.$emit('change', 'p-region', null)
    await flushPromises()
    expect(bar().get('[data-test="param-stale"]').text()).toContain('参数已修改')
    await bar().get('[data-test="param-query"]').trigger('click')
    await flushPromises()
    expect(api.previewReport.mock.calls[1][0].parameters).toEqual({ 'p-month': '2026-06', 'p-region': null })
  })

  it.each([
    ['Pacific/Kiritimati', '2026-07', false],
    ['Pacific/Pago_Pago', '2026-06', false],
    ['Mars/Olympus', '2026-06', true], // unknown to the browser: UTC, and a note
  ])('the preview prefills relative defaults in the server time zone %s', async (serverTimeZone, month, note) => {
    vi.useFakeTimers({ now: new Date('2026-06-30T17:00:00Z'), toFake: ['Date'] })
    try {
      const detail = parameterDetail()
      detail.template.parameters = PARAMETERS.map((p) =>
        p.id === 'p-month' ? { ...p, defaultValue: { mode: 'RELATIVE', preset: 'THIS_MONTH' } } : p,
      )
      api.getReportTemplate.mockResolvedValue(detail)
      await mountRoute('/reports/21/edit', { ...currentUsers.EDITOR, serverTimeZone })
      await wrapper.get('[data-test="preview"]').trigger('click')
      await flushPromises()
      expect(bar().props('values')).toMatchObject({ 'p-month': month })
      expect(bar().find('[data-test="param-time-zone-note"]').exists()).toBe(note)
      expect(api.previewReport.mock.calls[0][0]).not.toHaveProperty('parameters')
    } finally {
      vi.useRealTimers()
    }
  })

  it('a cancelled preview does not pass the old result off as made with the new values', async () => {
    await mountRoute('/reports/21/edit')
    await wrapper.get('[data-test="preview"]').trigger('click')
    const query = async (month: string) => {
      bar().vm.$emit('change', 'p-month', month)
      await flushPromises()
      await bar().get('[data-test="param-query"]').trigger('click')
      await flushPromises()
    }
    const stale = () => bar().find('[data-test="param-stale"]').exists()
    await query('2026-06')
    expect(stale()).toBe(false)

    let answer!: (v: unknown) => void
    api.previewReport.mockImplementationOnce(() => new Promise((resolve) => (answer = resolve)))
    await query('2026-07')
    expect(stale()).toBe(false) // under way with just these values
    await wrapper.get('[data-test="preview-cancel"]').trigger('click')
    expect(wrapper.find('table[data-testid="report-table"]').exists()).toBe(true)
    expect(stale()).toBe(true)
    answer(makePreviewResult())
    await flushPromises()
    expect(stale()).toBe(true)

    // Back to the values of the shown result: nothing to query.
    bar().vm.$emit('change', 'p-month', '2026-06')
    await flushPromises()
    expect(stale()).toBe(false)

    // Saving stops a preview as well.
    api.previewReport.mockImplementationOnce(() => new Promise(() => {}))
    await query('2026-08')
    await wrapper.get('[data-test="save"]').trigger('click')
    await flushPromises()
    expect(stale()).toBe(true)
  })

  it('neither previews nor saves a filter value or default that would be rounded', async () => {
    api.getReportTemplate.mockResolvedValue(makeTemplateDetail())
    await mountRoute('/reports/21/edit')
    findSelectByTestId(wrapper, 'add-source-filter-select').vm.$emit('update:modelValue', 110)
    await flushPromises()
    const input = () => wrapper.get('input[data-test="filter-value-input"]')
    await input().setValue('12345678901234567891.12')
    await wrapper.get('[data-test="preview"]').trigger('click')
    await wrapper.get('[data-test="save"]').trigger('click')
    await flushPromises()
    expect(uiMock.warning).toHaveBeenCalledTimes(2)
    expect(uiMock.warning.mock.calls[0][0]).toMatch(/来源「订单.*」中「.+」的筛选值“12345678901234567891\.12”超出/)
    await input().setValue('1.50')

    await wrapper.get('[data-test="add-parameter"]').trigger('click')
    findSelectByTestId(wrapper, 'parameter-value-type').vm.$emit('update:modelValue', 'DECIMAL')
    await flushPromises()
    findSelectByTestId(wrapper, 'parameter-default-mode').vm.$emit('update:modelValue', 'FIXED')
    await flushPromises()
    const fallback = wrapper.get('[data-test="parameter-editor"] input[data-test="param-text"]')
    await fallback.setValue('0.12345678901234567891')
    await wrapper.get('[data-test="save"]').trigger('click')
    await flushPromises()
    expect(uiMock.warning.mock.calls[2][0]).toContain('的默认值“0.12345678901234567891”超出')
    expect(api.updateReport).not.toHaveBeenCalled()
    expect(api.previewReport).not.toHaveBeenCalled()

    await fallback.setValue('0.5')
    await wrapper.get('[data-test="save"]').trigger('click')
    await flushPromises()
    const saved = api.updateReport.mock.calls[0][1].template
    expect(saved.sources[0].filters[0].values).toEqual([1.5])
    expect(saved.parameters[0].defaultValue).toEqual({ mode: 'FIXED', value: 0.5 })
  })

  it('candidates of the preview come from the dataset field', async () => {
    await mountRoute('/reports/21/edit')
    await wrapper.get('[data-test="preview"]').trigger('click')
    await flushPromises()
    const select = bar()
      .findAllComponents({ name: 'ElSelect' })
      .find((c) => c.attributes('data-test') === 'param-select')
    select!.vm.$emit('visible-change', true)
    await flushPromises()
    expect(datasetApi.listDatasetFieldValues).toHaveBeenCalledWith(2, 201, {}, expect.any(AbortSignal))
  })

  it('shows a 400 of the backend at the control, and forgets a value when the type of its parameter changes', async () => {
    api.previewReport.mockRejectedValueOnce(
      new ApiError(400, {
        code: 'VALIDATION_FAILED',
        message: '请求参数有误',
        fieldErrors: [{ field: 'parameters.p-month', code: 'RANGE', message: '偏移后超出年份范围' }],
      }),
    )
    await mountRoute('/reports/21/edit')
    await wrapper.get('[data-test="preview"]').trigger('click')
    bar().vm.$emit('change', 'p-month', '0001-01')
    await flushPromises()
    await bar().get('[data-test="param-query"]').trigger('click')
    await flushPromises()
    expect(bar().get('[data-parameter-id="p-month"] [data-test="param-error"]').text()).toBe('偏移后超出年份范围')
    expect(wrapper.get('[data-test="preview-error"]').attributes('data-error-kind')).toBe('parameters')

    findSelectByTestId(wrapper, 'parameter-type').vm.$emit('update:modelValue', 'DATE_RANGE')
    await flushPromises()
    expect(bar().props('values')).toMatchObject({ 'p-month': null })
    expect(bar().props('changed')).toBe(false)
  })
})

describe('ReportEditorView: visibility (#566, #643)', () => {
  const button = (test: string) => wrapper.get(`[data-test="${test}"]`)
  const disabled = (test: string) => button(test).attributes('disabled') !== undefined
  const has = (test: string) => wrapper.find(`[data-test="${test}"]`).exists()
  const rename = (name: string) => wrapper.get('input[data-test="report-name-input"]').setValue(name)
  const dialog = () => wrapper.findComponent(VisibilityDialog)
  async function click(test: string): Promise<void> {
    await button(test).trigger('click')
    await flushPromises()
  }
  async function change(visibility: string, version: number, previousVersion = version - 1, users: unknown[] = []): Promise<void> {
    await click('set-visibility')
    dialog().vm.$emit('saved', { settings: { visibility, users, version }, previousVersion })
    await flushPromises()
  }

  it('unsaved changes have to be saved before publishing; the saved version is what is published', async () => {
    await mountRoute('/reports/21/edit')
    expect(button('editor-visibility').text()).toBe('未发布')
    expect(disabled('set-visibility')).toBe(false)
    expect(has('publish-needs-save')).toBe(false)

    await rename('新名称')
    expect(disabled('set-visibility')).toBe(true)
    expect(button('publish-needs-save').text()).toContain('保存后才能发布')
    await click('set-visibility')
    expect(dialog().exists()).toBe(false)

    api.updateReport.mockResolvedValueOnce(makeSavedReport({ name: '新名称', version: 4 }))
    await click('save')
    await change('SPECIFIC_USERS', 5, 4, [{}])
    expect(dialog().exists()).toBe(false)
    expect(button('editor-visibility').text()).toBe('指定 1 人')

    // The change raised the version: the next save must not conflict with it.
    await rename('再改')
    await click('save')
    expect(api.updateReport).toHaveBeenLastCalledWith(21, expect.objectContaining({ version: 5 }))
  })

  it('a published report can be changed with unsaved changes on the page, and keeps them', async () => {
    api.getReport.mockResolvedValue(makeSavedReport({ visibility: 'ALL_USERS', version: 3 }))
    await mountRoute('/reports/21/edit')
    await rename('草稿名')
    await click('set-visibility')
    expect(dialog().props()).toMatchObject({ kind: 'REPORT', resource: { id: 21, name: '华东区订单明细', ownerId: 2 } })
    await change('UNPUBLISHED', 4)
    expect(wrapper.get<HTMLInputElement>('input[data-test="report-name-input"]').element.value).toBe('草稿名')
    expect(has('dirty-indicator')).toBe(true)
    expect(button('editor-visibility').text()).toBe('未发布')
    await click('save')
    expect(api.updateReport).toHaveBeenLastCalledWith(21, expect.objectContaining({ version: 4 }))
  })

  it('somebody saved the report before the change: the next save conflicts instead of overwriting that', async () => {
    await mountRoute('/reports/21/edit')
    await change('ALL_USERS', 9)
    expect(button('editor-visibility').text()).toBe('所有人')
    await rename('我的')
    await click('save')
    expect(api.updateReport).toHaveBeenLastCalledWith(21, expect.objectContaining({ version: 3 }))
  })

  it('a new report can be published once it is saved', async () => {
    await mountRoute('/reports/new')
    expect(has('set-visibility')).toBe(false)
    await rename('新报表')
    expect(has('set-visibility')).toBe(false)
    await click('save')
    expect(disabled('set-visibility')).toBe(false)
    expect(api.getReport).not.toHaveBeenCalled()
    await click('set-visibility')
    expect(dialog().props('resource')).toMatchObject({ id: 55 })
  })

  it('cannot be opened while a save is under way', async () => {
    await mountRoute('/reports/21/edit')
    api.updateReport.mockReturnValue(new Promise(() => {}))
    await click('save')
    expect(disabled('set-visibility')).toBe(true)
  })

  it('refused: said without the publication state, and the draft stays', async () => {
    api.getReport.mockResolvedValue(makeSavedReport({ visibility: 'ALL_USERS' }))
    await mountRoute('/reports/21/edit')
    await rename('草稿名')
    await click('set-visibility')
    dialog().vm.$emit('refused', new ApiError(403, { code: 'REPORT_NOT_PUBLISHED', message: '还没有发布' }))
    await flushPromises()
    expect(dialog().exists()).toBe(false)
    expect(uiMock.handleApiError.mock.calls[0][0].message).toBe('你没有权限查看这份报表。')
    expect(has('dirty-indicator')).toBe(true)
  })

  it('a save refused with the old code is said without the publication state, and the draft stays', async () => {
    await mountRoute('/reports/21/edit')
    await rename('草稿名')
    api.updateReport.mockRejectedValueOnce(new ApiError(403, { code: 'REPORT_NOT_PUBLISHED', message: '报表还没有发布' }))
    await click('save')
    expect(uiMock.handleApiError).toHaveBeenCalledOnce()
    const said = uiMock.handleApiError.mock.calls[0][0].message
    expect(said).toBe('你没有权限查看这份报表。')
    expect(said).not.toContain('发布')
    expect(has('dirty-indicator')).toBe(true)
  })

  it('switching to another report closes the dialog', async () => {
    await mountRoute('/reports/21/edit')
    await click('set-visibility')
    api.getReportTemplate.mockResolvedValueOnce(makeTemplateDetail({ id: 22, name: '报表22', version: 7 }))
    await router.push('/reports/22/edit')
    await flushPromises()
    expect(dialog().exists()).toBe(false)
    expect(button('editor-visibility').text()).toBe('未发布')
  })

  it('without the visibility there is no button, but a retry; a late answer does not undo a newer one', async () => {
    api.getReport.mockRejectedValueOnce(new ApiError(500, { code: 'INTERNAL_ERROR', message: 'x' }))
    await mountRoute('/reports/21/edit')
    expect(has('set-visibility')).toBe(false)
    expect(has('publication-error')).toBe(true)
    let late!: (r: Report) => void
    api.getReport.mockReturnValueOnce(new Promise((resolve) => (late = resolve)))
    await click('publication-retry')
    expect(has('publication-error')).toBe(false)
    api.updateReport.mockResolvedValueOnce(makeSavedReport({ visibility: 'ALL_USERS' }))
    await click('save')
    expect(button('editor-visibility').text()).toBe('所有人')
    late(makeSavedReport({ visibility: 'UNPUBLISHED' }))
    await flushPromises()
    expect(button('editor-visibility').text()).toBe('所有人')
  })
})

describe('ReportEditorView: crosstabs, merged cells and formats (#567)', () => {
  const samples = import.meta.glob<{ template: ReportTemplateDetail['template'] }>(
    '../../../../../docs/03-设计/report-samples/valid/*.json',
    { eager: true, import: 'default' },
  )
  const sample = (name: string) =>
    structuredClone(Object.entries(samples).find(([path]) => path.endsWith(`/${name}.json`))![1].template)
  /** As stored: cells in order. */
  const inOrder = (t: ReportTemplateDetail['template']) => ({
    ...t,
    cells: [...t.cells].sort((a, b) => a.row - b.row || a.column - b.column),
  })
  async function openSample(name: string): Promise<void> {
    api.getReportTemplate.mockResolvedValue(makeTemplateDetail({ template: sample(name) }))
    await mountRoute('/reports/21/edit')
  }
  const td = (coord: string) => wrapper.get(`td[data-coord="${coord}"]`)
  async function click(test: string): Promise<void> {
    await wrapper.get(`[data-test="${test}"]`).trigger('click')
    await flushPromises()
  }
  async function selectRange(from: string, to: string): Promise<void> {
    await td(from).trigger('click')
    await td(to).trigger('click', { shiftKey: true })
  }
  async function saved(): Promise<ReportTemplateDetail['template']> {
    await click('save')
    return api.updateReport.mock.calls.at(-1)![1].template
  }

  it('changes only the selected appearance property, including on merged cells, and locates rejected styles', async () => {
    await openSample('style-fonts-fill-borders')
    await selectRange('A1', 'C1')
    const panel = wrapper.get('[data-test="range-style"]')
    expect(panel.text()).toContain('多个值')
    const input = panel.get('input[aria-label="底色"]')
    await input.setValue('red')
    expect(panel.get('[role="alert"]').text()).toContain('#RRGGBB')
    expect(wrapper.find('[data-test="dirty-indicator"]').exists()).toBe(false)
    await input.setValue('#aabbcc')
    await flushPromises()
    expect(panel.text()).toContain('A1:C1')
    api.updateReport.mockRejectedValueOnce(new ApiError(422, {
      code: 'REPORT_INVALID', message: '样式不合法',
      details: { problems: [{ reason: 'INVALID_STRUCTURE', path: 'cells[1].style.backgroundColor', cellId: 'c-c1', message: '底色不合法' }] },
    }))
    const cells = (await saved()).cells
    expect(cells[0].style).toMatchObject({ backgroundColor: '#AABBCC', bold: true, italic: true })
    expect(cells[1].style).toMatchObject({ backgroundColor: '#AABBCC', borders: { left: { style: 'MEDIUM' } } })
    expect(cells[1].style).not.toHaveProperty('bold')
    expect(wrapper.get('[data-test="save-problem-advice"]').text()).toContain('#RRGGBB')
    await click('problem-locate')
    expect(wrapper.get('[data-test="selected-coord"]').text()).toBe('C1')
  })

  it('keeps unknown styles read-only and never applies untrusted colors', async () => {
    const detail = makeTemplateDetail()
    detail.template.cells[0].style = { color: 'url(bad)', borders: { left: { style: 'DOUBLE' } } } as never
    api.getReportTemplate.mockResolvedValueOnce(detail)
    await mountRoute('/reports/21/edit')
    expect(wrapper.find('[data-test="unsupported-template-notice"]').exists()).toBe(true)
    expect(wrapper.get('[data-test="range-style"] button').attributes('disabled')).toBeDefined()
    expect(wrapper.get('[data-test="save"]').attributes('disabled')).toBeDefined()
    expect(td('A1').attributes('style') ?? '').not.toContain('bad')
  })

  it.each(['style-fonts-fill-borders', 'style-crosstab-every-copy', 't2-crosstab', 't2-with-text-and-submetrics', 't2-below-category-block', 'manual-merge-and-styles', 't1-with-parameter'])(
    'opens %s for editing and saves an unrelated edit without losing anything',
    async (name) => {
      await openSample(name)
      expect(wrapper.find('[data-test="unsupported-template-notice"]').exists()).toBe(false)
      expect(wrapper.find('[data-test="dirty-indicator"]').exists()).toBe(false)
      await wrapper.get('input[data-test="report-name-input"]').setValue('改名')
      expect(await saved()).toEqual(inOrder(sample(name)))
    },
  )

  it('builds T2 from an empty report', async () => {
    await mountRoute('/reports/new')
    await wrapper.get('input[data-test="report-name-input"]').setValue('交叉表')
    await click('add-source-btn')
    findSelectByTestId(wrapper, 'new-source-dataset-select').vm.$emit('update:modelValue', 1)
    await flushPromises()
    await click('confirm-add-source')
    const setCell = async (coord: string, kind: string, fieldId?: number): Promise<void> => {
      await td(coord).trigger('click')
      findSelectByTestId(wrapper, 'cell-kind-select').vm.$emit('update:modelValue', kind)
      await flushPromises()
      if (fieldId === undefined) return
      findSelectByTestId(wrapper, 'cell-field-select').vm.$emit('update:modelValue', fieldId)
      await flushPromises()
    }
    await td('A1').trigger('click')
    await wrapper.get('input[data-test="text-editor-input"]').setValue('各区域分季度销售额')
    await setCell('C2', 'GROUP', 102)
    findSelectByTestId(wrapper, 'cell-expand-select').vm.$emit('update:modelValue', 'RIGHT')
    findSelectByTestId(wrapper, 'group-time-grain-select').vm.$emit('update:modelValue', 'QUARTER')
    await setCell('A3', 'GROUP', 104)
    await setCell('B3', 'GROUP', 105)
    await setCell('C3', 'AGGREGATE', 110)
    expect(wrapper.get('[data-test="inspector-parent"]').text()).toContain('B3')
    expect(wrapper.get('[data-test="inspector-up-parent"]').text()).toContain('C2')
    findSelectByTestId(wrapper, 'number-format-select').vm.$emit('update:modelValue', 'DECIMAL')
    await flushPromises()

    await selectRange('A1', 'D1')
    await click('merge-cells')
    expect(uiMock.confirm).not.toHaveBeenCalled()
    expect(td('A1').attributes('colspan')).toBe('4')
    await td('A2').trigger('click')
    wrapper.findAllComponents({ name: 'ElInputNumber' }).find((c) => c.attributes('data-test') === 'column-width-input')!.vm.$emit('change', 140)
    await click('save')

    const { template } = api.createReport.mock.calls[0][0]
    const source = { sourceId: 's1' }
    expect(template.columnWidths).toEqual([{ column: 1, width: 140 }])
    expect(template.cells.map((c: object) => ({ ...c, id: undefined }))).toEqual([
      { row: 1, column: 1, columnSpan: 4, content: { type: 'TEXT', text: '各区域分季度销售额' } },
      { row: 2, column: 3, expand: 'RIGHT', content: { type: 'GROUP', ...source, fieldId: 102, timeGrain: 'QUARTER', direction: 'ASC' } },
      { row: 3, column: 1, expand: 'DOWN', content: { type: 'GROUP', ...source, fieldId: 104, direction: 'ASC' } },
      { row: 3, column: 2, expand: 'DOWN', content: { type: 'GROUP', ...source, fieldId: 105, direction: 'ASC' } },
      { row: 3, column: 3, style: { numberFormat: { type: 'DECIMAL' } }, content: { type: 'AGGREGATE', ...source, fieldId: 110, aggregation: 'SUM' } },
    ])
  })

  it('asks before merging away contents, resets the parents that go and splits again', async () => {
    await mountRoute('/reports/21/edit') // A1 text, A2 group, C3 sum following A2
    await selectRange('A1', 'B2')
    uiMock.confirm.mockRejectedValueOnce('cancel')
    await click('merge-cells')
    expect(uiMock.confirm.mock.calls[0][0]).toContain('将清空 A2')
    expect(wrapper.find('[data-test="dirty-indicator"]').exists()).toBe(false)

    uiMock.confirm.mockResolvedValueOnce('confirm')
    await click('merge-cells')
    expect(td('A1').attributes()).toMatchObject({ rowspan: '2', colspan: '2' })
    expect(wrapper.get('[data-test="parent-reset-notice"]').text()).toContain('父格 A2 已移除，格子 C3 的左父格')
    const merged = await saved()
    expect(merged.cells).toMatchObject([
      { id: 'c-a1', rowSpan: 2, columnSpan: 2 },
      { id: 'c-c3', leftParent: { mode: 'AUTO' } },
    ])

    await click('split-cells')
    expect((await saved()).cells[0]).toEqual({ id: 'c-a1', row: 1, column: 1, content: { type: 'TEXT', text: '标题' } })
  })

  it('clears a selected range, asking first when more than one cell has contents', async () => {
    await mountRoute('/reports/21/edit') // A1 text, A2 group, C3 sum following A2
    await selectRange('B1', 'A2')
    const cancelled = uiMock.confirm.mockRejectedValueOnce('cancel')
    await click('clear-cell')
    expect(cancelled.mock.calls[0][0]).toBe('将清空 A1:B2 里 A1、A2 的内容。确定清空吗？')
    expect(wrapper.find('[data-test="dirty-indicator"]').exists()).toBe(false)

    uiMock.confirm.mockResolvedValueOnce('confirm')
    await wrapper.get('[data-test="grid-table-container"]').trigger('keydown', { key: 'Delete' })
    await flushPromises()
    expect(uiMock.confirm).toHaveBeenCalledTimes(2)
    expect(wrapper.get('[data-test="parent-reset-notice"]').text()).toContain('父格 A2 已移除，格子 C3 的左父格')
    expect(wrapper.get('[data-test="selected-coord"]').text()).toBe('A1:B2')
    expect((await saved()).cells).toMatchObject([{ id: 'c-c3', leftParent: { mode: 'AUTO' } }])
  })

  it('does not ask for a single cell, nor for a range with one cell that has contents', async () => {
    await mountRoute('/reports/21/edit')
    await td('A2').trigger('click')
    await click('clear-cell')
    await selectRange('A1', 'B2')
    await click('clear-cell')
    expect(uiMock.confirm).not.toHaveBeenCalled()
    expect((await saved()).cells.map((c) => c.id)).toEqual(['c-c3'])
  })

  it('keeps the range when its columns get a width', async () => {
    await mountRoute('/reports/21/edit')
    await selectRange('A2', 'B3')
    wrapper.findAllComponents({ name: 'ElInputNumber' }).find((c) => c.attributes('data-test') === 'column-width-input')!.vm.$emit('change', 140)
    await flushPromises()
    expect(wrapper.get('[data-test="selected-coord"]').text()).toBe('A2:B3')
    expect((await saved()).columnWidths).toEqual([{ column: 1, width: 140 }, { column: 2, width: 140 }])
  })

  it('does not merge into a template that changed while asking', async () => {
    await mountRoute('/reports/21/edit')
    await selectRange('A1', 'B2')
    let confirm!: (v: string) => void
    uiMock.confirm.mockReturnValueOnce(new Promise((resolve) => (confirm = resolve)))
    await click('merge-cells')
    await router.push('/reports/22/edit')
    await flushPromises()
    confirm('confirm')
    await flushPromises()
    expect(td('A1').attributes('colspan')).toBeUndefined()
    expect(wrapper.find('[data-test="dirty-indicator"]').exists()).toBe(false)
  })

  it('marks a cell in a block of the other direction and says where to move it', async () => {
    await openSample('t2-crosstab')
    api.updateReport.mockRejectedValueOnce(
      new ApiError(422, {
        code: 'REPORT_INVALID',
        message: 'C5 向下扩展，不能放在 C2 向右展开的列里，请移到这些列以外',
        details: {
          problems: [
            { path: 'cells[12]', cellId: 'c-c5', relatedCellId: 'c-c2', reason: 'CROSS_PARENT', message: 'C5 向下扩展，不能放在 C2 向右展开的列里，请移到这些列以外' },
          ],
        },
      }),
    )
    await td('C5').trigger('click')
    findSelectByTestId(wrapper, 'cell-kind-select').vm.$emit('update:modelValue', 'GROUP')
    await click('save')
    expect(td('C5').classes()).toContain('report-design-grid__cell--error')
    expect(td('C2').classes()).toContain('report-design-grid__cell--related-error')
    expect(wrapper.get('[data-test="save-problem-advice"]').text()).toContain('C2 向右展开的块占 C 列，请把 C5 移到 C 列以外')
  })
})

describe('ReportEditorView: several sources and links (#592)', () => {
  const samples = import.meta.glob<{ template: ReportTemplateDetail['template'] }>(
    '../../../../../docs/03-设计/report-samples/valid/*.json',
    { eager: true, import: 'default' },
  )
  const sample = (name: string) =>
    structuredClone(Object.entries(samples).find(([path]) => path.endsWith(`/${name}.json`))![1].template)
  const td = (coord: string) => wrapper.get(`td[data-coord="${coord}"]`)
  async function openSample(name: string): Promise<void> {
    api.getReportTemplate.mockResolvedValue(makeTemplateDetail({ template: sample(name) }))
    await mountRoute('/reports/21/edit')
  }
  async function click(test: string): Promise<void> {
    await wrapper.get(`[data-test="${test}"]`).trigger('click')
    await flushPromises()
  }
  async function choose(test: string, value: unknown): Promise<void> {
    findSelectByTestId(wrapper, test).vm.$emit('update:modelValue', value)
    await flushPromises()
  }
  async function saved(): Promise<ReportTemplateDetail['template']> {
    await click('save')
    return api.updateReport.mock.calls.at(-1)![1].template
  }
  const isDirty = () => wrapper.find('[data-test="dirty-indicator"]').exists()

  it.each(['links-two-levels-unmatched', 'links-side-by-side-blocks', 'links-cross-datasource', 'links-null-group'])(
    'opens %s for editing and saves an unrelated edit without losing a link',
    async (name) => {
      await openSample(name)
      expect(wrapper.find('[data-test="unsupported-template-notice"]').exists()).toBe(false)
      expect(isDirty()).toBe(false)
      await wrapper.get('input[data-test="report-name-input"]').setValue('改名')
      const { sources } = await saved()
      expect(sources).toEqual(sample(name).sources)
      expect(sources.some((s) => s.links)).toBe(true)
    },
  )

  it('the links of a template that is read-only are shown but cannot be changed', async () => {
    const template = { ...sample('t3-multi-source'), conditionalFormats: [] }
    api.getReportTemplate.mockResolvedValue(makeTemplateDetail({ template }))
    await mountRoute('/reports/21/edit')
    expect(wrapper.find('[data-test="unsupported-template-notice"]').exists()).toBe(true)
    expect(wrapper.get('[data-test="save"]').attributes('disabled')).toBeDefined()
    expect(wrapper.get('[data-test="add-source-btn"]').attributes('disabled')).toBeDefined()
    await wrapper.findAll('[data-test="source-item"]')[1].trigger('click')
    expect(findSelectByTestId(wrapper, 'source-link-field').props('disabled')).toBe(true)
  })

  it('does not write links into a report with one source', async () => {
    await mountRoute('/reports/21/edit')
    await td('A1').trigger('click')
    await wrapper.get('input[data-test="text-editor-input"]').setValue('新标题')
    expect((await saved()).sources).toEqual([{ id: 's1', name: '订单', datasetId: 1, filters: [] }])
  })

  it('adds a second source, puts a cell of it next to a group and links it', async () => {
    await mountRoute('/reports/21/edit') // A2 groups by 城市
    await click('add-source-btn')
    await choose('new-source-dataset-select', 1)
    await wrapper.get('input[data-test="new-source-name-input"]').setValue('上月')
    await click('confirm-add-source')

    await td('D2').trigger('click')
    await choose('cell-kind-select', 'AGGREGATE')
    expect(wrapper.find('[data-test="cell-links"]').exists()).toBe(false)
    await choose('cell-source-select', 's2')
    expect(td('D2').get('[data-test="cell-text"]').text()).toBe('求和 · 金额')
    expect(td('D2').get('[data-test="cell-source-badge"]').text()).toBe('上月')
    expect(wrapper.get('[data-test="bound-cell-summary"]').text()).toBe('求和 · 金额（上月）')
    const cellLinks = () => wrapper.get('[data-test="cell-links"]')
    expect(cellLinks().get('[data-test="source-link-error"]').text()).toContain('D2 会跟着 A2 重复')
    expect(wrapper.findAll('[data-test="source-item-warning"]')).toHaveLength(1)

    cellLinks().getComponent({ name: 'ElSelect' }).vm.$emit('update:modelValue', 105)
    await flushPromises()
    expect(cellLinks().find('[data-test="source-link-error"]').exists()).toBe(false)
    expect(wrapper.find('[data-test="source-item-warning"]').exists()).toBe(false)
    expect(wrapper.get('[data-test="selected-coord"]').text()).toBe('D2')
    const template = await saved()
    expect(template.sources[1]).toEqual({ id: 's2', name: '上月', datasetId: 1, filters: [], links: [{ fieldId: 105, cellId: 'c-a2' }] })
  })

  it.each([
    ['clearing it', async () => click('clear-cell')],
    ['deleting its row', async () => click('delete-row')],
    ['turning it into another cell', async () => choose('cell-kind-select', 'TEXT')],
    ['giving it to the linked source', async () => choose('cell-source-select', 'prev')],
  ])('asks before the links to a group go: %s', async (_, change) => {
    await openSample('links-two-levels-unmatched')
    await td('A2').trigger('click')
    uiMock.confirm.mockRejectedValueOnce('cancel')
    await change()
    expect(uiMock.confirm.mock.calls[0][0]).toContain('这样改会同时删掉「上月」对上 A2 的关联')
    expect(isDirty()).toBe(false)

    await change()
    expect(uiMock.confirm).toHaveBeenCalledTimes(2)
    const links = (await saved()).sources[1].links ?? []
    expect(links.map((l) => l.cellId)).not.toContain('c-a2')
  })

  it('names them in the question that comes anyway, and asks only once', async () => {
    await openSample('links-two-levels-unmatched')
    await td('A2').trigger('click')
    await td('B2').trigger('click', { shiftKey: true })
    await click('clear-cell')
    expect(uiMock.confirm).toHaveBeenCalledOnce()
    expect(uiMock.confirm.mock.calls[0][0]).toBe('将清空 A2:B2 里 A2、B2 的内容，并删掉「上月」对上 A2 的关联；「上月」对上 B2 的关联。确定清空吗？')
    expect((await saved()).sources[1]).not.toHaveProperty('links')
    wrapper.unmount()

    uiMock.confirm.mockClear()
    await openSample('links-two-levels-unmatched')
    await td('A2').trigger('click')
    await td('B2').trigger('click', { shiftKey: true })
    await click('merge-cells')
    expect(uiMock.confirm).toHaveBeenCalledOnce()
    expect(uiMock.confirm.mock.calls[0][0]).toContain('将清空 B2，并删掉「上月」对上 B2 的关联。')
    expect((await saved()).sources[1].links).toEqual([{ fieldId: 105, cellId: 'c-a2' }])
  })

  it('removes a source with its cells and all links to and from it after one question', async () => {
    await openSample('links-two-levels-unmatched')
    await click('remove-source-btn') // 本月, which has the groups
    expect(uiMock.confirm).toHaveBeenCalledOnce()
    const template = await saved()
    expect(template.sources).toHaveLength(1)
    expect(template.sources[0]).not.toHaveProperty('links')
    expect(template.cells.filter((c) => c.content.type !== 'TEXT').map((c) => c.id)).toEqual(['c-d2', 'c-d3'])
  })

  it('shows the notices of the backend in the preview as they are: all of them, in order, as text', async () => {
    const messages = [
      '来源‘上月’有 4 组‘城市、品类’在表里没有对应的行：成都 / 存储、杭州 / 配件、空 / 服务、空 / 配件。合计格包含它们，按行相加的公式不包含。',
      'A3 有几组只差大小写或首尾空格：East、east。来源‘订单’的数据只对上了其中一部分，可能都算在了一组上，请统一写法。',
      '<b>以后才有的提示</b>',
    ]
    api.previewReport.mockResolvedValue(
      makePreviewResult({
        notices: ['UNMATCHED_GROUPS', 'SIMILAR_GROUPS', 'SOMETHING_NEW'].map((code, i) => ({ code, message: messages[i] })),
      }),
    )
    await openSample('links-two-levels-unmatched')
    await click('preview')
    expect(wrapper.findAll('[data-test="preview-notice"]').map((n) => n.text())).toEqual(messages)
    expect(wrapper.find('[data-test="preview-notices"] b').exists()).toBe(false)
  })

  // 1 订单 as above; 2 has other fields.
  const REGIONS: Dataset = {
    ...SALES_DATASET,
    id: 2,
    name: 'regions',
    fields: [
      { id: 201, columnName: 'code', displayName: '编码', dataType: 'STRING', role: 'DIMENSION', ordinal: 1, hidden: false },
      { id: 202, columnName: 'region', displayName: '区域', dataType: 'STRING', role: 'DIMENSION', ordinal: 2, hidden: false },
      { id: 203, columnName: 'target', displayName: '目标', dataType: 'DECIMAL', role: 'MEASURE', defaultAggregation: 'AVG', ordinal: 3, hidden: false },
    ],
  }
  /** 本月 and 上月 with links to A2 城市 and B2 品类, and 区域表 of dataset 2. */
  async function openWithRegions(readRegions: () => Promise<Dataset>, patch?: (t: ReportTemplateDetail['template']) => void): Promise<void> {
    datasetApi.getDataset.mockImplementation((id: number) => (id === 2 ? readRegions() : Promise.resolve(SALES_DATASET)))
    const template = sample('links-two-levels-unmatched')
    template.sources.push({ id: 'r', name: '区域表', datasetId: 2, filters: [] })
    patch?.(template)
    api.getReportTemplate.mockResolvedValue(makeTemplateDetail({ template }))
    await mountRoute('/reports/21/edit')
  }
  const groupByMonth = (t: ReportTemplateDetail['template']) => {
    t.cells.find((c) => c.id === 'c-a2')!.content = { type: 'GROUP', sourceId: 'cur', fieldId: 102, timeGrain: 'MONTH', direction: 'DESC' }
  }

  it('leaves a cell alone while the fields of the other source are loading, and lets it go there afterwards', async () => {
    let answer: (ds: Dataset) => void = () => {}
    await openWithRegions(() => new Promise((resolve) => (answer = resolve)), groupByMonth)
    await td('A2').trigger('click')
    expect(wrapper.get('[data-test="cell-source-blocked"]').text()).toContain('正在加载「区域表」的字段')
    await choose('cell-source-select', 'r')
    expect(uiMock.warning).toHaveBeenCalledWith('「区域表」现在没有可以选的字段，暂时不能改成这个来源')
    expect(uiMock.confirm).not.toHaveBeenCalled()
    expect(isDirty()).toBe(false)
    expect(findSelectByTestId(wrapper, 'cell-source-select').props('modelValue')).toBe('cur')
    expect(findSelectByTestId(wrapper, 'group-time-grain-select').props('modelValue')).toBe('MONTH')

    answer(REGIONS)
    await flushPromises()
    expect(wrapper.find('[data-test="cell-source-blocked"]').exists()).toBe(false)
    await choose('cell-source-select', 'r')
    const template = await saved()
    expect(template.cells.find((c) => c.id === 'c-a2')!.content).toEqual({ type: 'GROUP', sourceId: 'r', fieldId: 201, direction: 'DESC' })
  })

  it('leaves a cell alone when the other source is not granted', async () => {
    await openWithRegions(
      () => Promise.reject(new ApiError(403, { code: 'DATASOURCE_NOT_GRANTED', message: '没有数据源使用授权' })),
      groupByMonth,
    )
    await td('A2').trigger('click')
    expect(wrapper.get('[data-test="cell-source-blocked"]').text()).toContain('没有「区域表」的数据源使用授权')
    await choose('cell-source-select', 'r')
    expect(uiMock.warning).toHaveBeenCalledOnce()
    expect(isDirty()).toBe(false)
    expect(findSelectByTestId(wrapper, 'group-time-grain-select').props('modelValue')).toBe('MONTH')
  })

  it('starts a total with a measure of the other dataset, not with its first field', async () => {
    await openWithRegions(() => Promise.resolve(REGIONS))
    await td('C3').trigger('click')
    await choose('cell-source-select', 'r')
    expect(td('C3').get('[data-test="cell-text"]').text()).toBe('平均 · 目标')
    const template = await saved()
    expect(template.cells.find((c) => c.id === 'c-c3')!.content).toEqual({ type: 'AGGREGATE', sourceId: 'r', fieldId: 203, aggregation: 'AVG' })
  })

  const reviewTexts = () => wrapper.findAll('[data-test="link-review-item"]').map((i) => i.text())

  it('keeps the links to a group that gets another field, and asks to check them without a question', async () => {
    await openWithRegions(() => Promise.resolve(REGIONS))
    await td('A2').trigger('click')
    await choose('cell-field-select', 104)
    expect(reviewTexts()).toEqual(['A2 现在按「区域」分组，请确认「上月」用「城市」对上是否还合适。'])
    await choose('cell-field-select', 105) // back again
    expect(reviewTexts()).toEqual([])

    await choose('cell-source-select', 'r')
    expect(reviewTexts()).toEqual(['A2 现在按「编码」分组，请确认「上月」用「城市」对上是否还合适。'])
    await choose('cell-field-select', 202)
    expect(reviewTexts()).toEqual(['A2 现在按「区域」分组，请确认「上月」用「城市」对上是否还合适。'])
    expect(uiMock.confirm).not.toHaveBeenCalled()
    expect((await saved()).sources[1].links).toEqual(sample('links-two-levels-unmatched').sources[1].links)
  })

  it('stops asking once the link is changed or the notice is closed', async () => {
    await openWithRegions(() => Promise.resolve(REGIONS))
    await td('A2').trigger('click')
    await choose('cell-field-select', 101)
    expect(reviewTexts()).toHaveLength(1)
    await choose('source-link-field', 101)
    expect(reviewTexts()).toEqual([])

    await choose('cell-field-select', 104)
    expect(reviewTexts()).toEqual(['A2 现在按「区域」分组，请确认「上月」用「订单号」对上是否还合适。'])
    await wrapper.get('[data-test="link-review-notice"] .el-alert__close-btn').trigger('click')
    await flushPromises()
    expect(wrapper.find('[data-test="link-review-notice"]').exists()).toBe(false)
    await choose('group-direction-select', 'DESC') // nothing to do with it
    expect(wrapper.find('[data-test="link-review-notice"]').exists()).toBe(false)
  })

  /** The notes next to the fields of the links, as `source/cell: text`, in a panel. */
  const notesIn = (panel: string) =>
    wrapper
      .get(panel)
      .findAll('[data-test="source-link"]')
      .filter((f) => f.find('[data-test="source-link-review"]').exists())
      .map((f) => `${f.attributes('data-link-source')}/${f.attributes('data-link-cell')}: ${f.get('[data-test="source-link-review"]').text()}`)
  const CELL_PANEL = '[data-test="cell-inspector"]'
  const SOURCE_LINKS = '[data-test="source-links"]'
  async function openWithReview(): Promise<void> {
    await openWithRegions(() => Promise.resolve(REGIONS))
    await wrapper.findAll('[data-test="source-item"]')[1].trigger('click') // 上月, the one with the links
    await td('A2').trigger('click')
    await choose('cell-field-select', 104)
    expect(reviewTexts()).toHaveLength(1)
  }

  it('asks at the field of the link too, in both panels, as long as the notice above is there', async () => {
    const note = ['prev/c-a2: A2 换了字段，请确认用「城市」对上是否还合适。']
    await openWithReview()
    expect(notesIn(CELL_PANEL)).toEqual(note)
    expect(notesIn(SOURCE_LINKS)).toEqual(note) // and nothing at B2, whose field is the same
    await td('B2').trigger('click')
    expect(notesIn(CELL_PANEL)).toEqual([])

    await wrapper.get('[data-test="link-review-notice"] .el-alert__close-btn').trigger('click')
    await flushPromises()
    expect(notesIn(SOURCE_LINKS)).toEqual([])
    await td('A2').trigger('click')
    expect(notesIn(CELL_PANEL)).toEqual([])

    await choose('cell-field-select', 105) // another change after the notice was closed
    expect(notesIn(CELL_PANEL)).toHaveLength(1)
    await choose('cell-field-select', 104) // back again
    expect(reviewTexts()).toEqual([])
    expect(notesIn(CELL_PANEL)).toEqual([])
    expect(notesIn(SOURCE_LINKS)).toEqual([])
  })

  it('stops asking after a reload because of a conflict', async () => {
    await openWithReview()
    const conflict = new ApiError(409, { code: 'VERSION_CONFLICT', message: 'x' })
    api.updateReport.mockRejectedValueOnce(conflict)
    await wrapper.get('[data-test="save"]').trigger('click')
    await flushPromises()
    expect(reviewTexts()).toHaveLength(1)

    // The latest version groups by 区域 too: only the reset of the page takes the notice away.
    const latest = sample('links-two-levels-unmatched')
    latest.cells.find((c) => c.id === 'c-a2')!.content = { type: 'GROUP', sourceId: 'cur', fieldId: 104 }
    api.getReportTemplate.mockResolvedValueOnce(makeTemplateDetail({ template: latest, version: 9 }))
    const ui = useUiStore()
    ui.openConflict(conflict)
    await ui.conflict?.reload()
    await flushPromises()
    await td('A2').trigger('click')
    expect(findSelectByTestId(wrapper, 'cell-field-select').props('modelValue')).toBe(104)
    expect(reviewTexts()).toEqual([])
    expect(wrapper.find('[data-test="source-link-review"]').exists()).toBe(false)
  })

  it('stops asking in another report', async () => {
    await openWithReview()
    // With the same IDs, as a copy of the report has.
    const other = sample('links-two-levels-unmatched')
    other.cells.find((c) => c.id === 'c-a2')!.content = { type: 'GROUP', sourceId: 'cur', fieldId: 104 }
    api.getReportTemplate.mockResolvedValueOnce(makeTemplateDetail({ id: 22, name: '另一张', template: other }))
    uiMock.confirm.mockResolvedValueOnce(true)
    await router.push('/reports/22/edit')
    await flushPromises()
    expect((wrapper.get('input[data-test="report-name-input"]').element as HTMLInputElement).value).toBe('另一张')
    await td('A2').trigger('click')
    expect(wrapper.find('[data-test="source-link"]').exists()).toBe(true)
    expect(reviewTexts()).toEqual([])
    expect(wrapper.find('[data-test="source-link-review"]').exists()).toBe(false)
  })

  it.each([{}, 'x', [null]])('opens links it does not know read-only, with the sources and the grid: %j', async (links) => {
    const template = sample('links-two-levels-unmatched')
    template.sources[1].links = links as never
    api.getReportTemplate.mockResolvedValue(makeTemplateDetail({ template }))
    await mountRoute('/reports/21/edit')
    expect(wrapper.get('[data-test="unsupported-reason"]').text()).toContain('来源关联')
    expect(wrapper.findAll('[data-test="source-item"]')).toHaveLength(2)
    for (const coord of ['A2', 'D2']) {
      await td(coord).trigger('click')
      expect(wrapper.find('[data-test="cell-links"]').exists()).toBe(true)
    }
    expect(wrapper.get('[data-test="save"]').attributes('disabled')).toBeDefined()
  })
})

describe('ReportEditorView: page settings (#611)', () => {
  const choosePaper = (value: string) => findSelectByTestId(wrapper, 'page-paper').vm.$emit('change', value)
  const withPage = (page: unknown): ReportTemplateDetail => {
    const detail = makeTemplateDetail()
    return { ...detail, template: { ...detail.template, page: page as never } }
  }
  const savedPage = () => api.updateReport.mock.calls.at(-1)![1].template.page

  it('saves what was set, keeps the selection, and nothing when it is the default again', async () => {
    await mountRoute('/reports/21/edit')
    await wrapper.get('td[data-coord="C3"]').trigger('click')
    choosePaper('A3')
    await flushPromises()
    expect(wrapper.find('[data-test="dirty-indicator"]').exists()).toBe(true)
    await wrapper.get('[data-test="save"]').trigger('click')
    await flushPromises()
    expect(savedPage()).toEqual({ paper: 'A3' })
    expect(wrapper.find('[data-test="dirty-indicator"]').exists()).toBe(false)

    await wrapper.get('[data-test="page-reset"]').trigger('click')
    await wrapper.get('[data-test="save"]').trigger('click')
    await flushPromises()
    expect(api.updateReport).toHaveBeenCalledTimes(2)
    expect(savedPage()).toBeUndefined()
  })

  it('header rows go along with rows, and back to automatic when they are deleted, which is said', async () => {
    api.getReportTemplate.mockResolvedValue(withPage({ headerRows: { mode: 'ROWS', from: 1, to: 1 } }))
    await mountRoute('/reports/21/edit')
    await wrapper.get('[data-test="insert-row-above"]').trigger('click')
    await wrapper.get('[data-test="save"]').trigger('click')
    await flushPromises()
    expect(savedPage()).toEqual({ headerRows: { mode: 'ROWS', from: 2, to: 2 } })

    await wrapper.get('td[data-coord="A2"]').trigger('click')
    await wrapper.get('[data-test="delete-row"]').trigger('click')
    await flushPromises()
    expect(uiMock.warning).toHaveBeenCalledWith(expect.stringContaining('已改回自动'))
    expect(wrapper.find('[data-test="page-header-auto"]').exists()).toBe(true)
  })

  it('a row inserted between 10 header rows makes 11, which is said at once and in the panel', async () => {
    const detail = withPage({ headerRows: { mode: 'ROWS', from: 1, to: 10 } })
    detail.template = { ...detail.template, rowCount: 12, cells: detail.template.cells.slice(0, 1) }
    api.getReportTemplate.mockResolvedValue(detail)
    await mountRoute('/reports/21/edit')
    await wrapper.get('td[data-coord="A5"]').trigger('click')
    await wrapper.get('[data-test="insert-row-above"]').trigger('click')
    await flushPromises()
    expect(uiMock.warning).toHaveBeenCalledTimes(1)
    expect(uiMock.warning).toHaveBeenCalledWith(expect.stringMatching(/超过了 10 行.*「页面设置」/))
    expect(wrapper.get('[data-test="page-header-problem"]').text()).toContain('现在是 11 行')
    await wrapper.get('[data-test="save"]').trigger('click')
    await flushPromises()
    expect(savedPage()).toEqual({ headerRows: { mode: 'ROWS', from: 1, to: 11 } })
  })

  it.each([null, 'A4', { paper: 'B5', margins: 'wide', headerRows: 3 }])('opens page settings it does not know read-only: %j', async (page) => {
    api.getReportTemplate.mockResolvedValue(withPage(page))
    await mountRoute('/reports/21/edit')
    expect(wrapper.find('[data-test="unsupported-template-notice"]').exists()).toBe(true)
    expect(wrapper.find('[data-test="page-panel"]').exists()).toBe(true)
    expect(findSelectByTestId(wrapper, 'page-paper').props('disabled')).toBe(true)
    expect(wrapper.get('[data-test="save"]').attributes('disabled')).toBeDefined()
  })

  it('shows what the backend says about the header rows, with the cell', async () => {
    api.updateReport.mockRejectedValue(
      new ApiError(422, {
        code: 'REPORT_INVALID',
        message: '报表模板有错误',
        details: { problems: [{ reason: 'HEADER_ROWS_INVALID', path: 'page.headerRows', cellId: 'c-a2', message: '第 2 行不能用' }] },
      } as never),
    )
    await mountRoute('/reports/21/edit')
    choosePaper('A5')
    await flushPromises()
    await wrapper.get('[data-test="save"]').trigger('click')
    await flushPromises()
    expect(wrapper.get('[data-test="save-problem-reason"]').text()).toBe('重复的表头行不能用')
    expect(wrapper.get('[data-test="problem-locate"]').text()).toContain('A2')
  })
})

describe('template history and clipboard (#613)', () => {
  const grid = () => wrapper.get('[data-test="grid-table-container"]')
  const cell = (place: string) => wrapper.get(`td[data-coord="${place}"]`)
  const dirty = () => wrapper.find('[data-test="dirty-indicator"]').exists()

  function clipboard() {
    const data = new Map<string, string>()
    const clipboardData = { setData: data.set.bind(data), getData: data.get.bind(data) }
    return { data, clipboardData }
  }

  it('groups typing until blur, respects native undo, invalidates previews and keeps history across save', async () => {
    await mountRoute('/reports/21/edit')
    const input = wrapper.get<HTMLInputElement>('input[data-test="text-editor-input"]')
    input.element.focus()
    await input.setValue('a')
    await input.setValue('ab')
    const key = new KeyboardEvent('keydown', { key: 'z', ctrlKey: true, bubbles: true, cancelable: true })
    input.element.dispatchEvent(key)
    expect(key.defaultPrevented).toBe(false)
    input.element.blur()
    await wrapper.get('[data-test="preview"]').trigger('click')
    await flushPromises()
    await grid().trigger('keydown', { key: 'z', metaKey: true })
    expect(cell('A1').text()).toBe('标题')
    expect(dirty()).toBe(false)
    expect(wrapper.find('[data-test="preview-stale-tag"]').exists()).toBe(true)
    await grid().trigger('keydown', { key: 'Z', shiftKey: true, metaKey: true })
    expect(cell('A1').text()).toBe('ab')
    await wrapper.get('[data-test="save"]').trigger('click')
    await flushPromises()
    expect(dirty()).toBe(false)
    await wrapper.get('[data-test="undo"]').trigger('click')
    expect(dirty()).toBe(true)
    await grid().trigger('keydown', { key: 'y', ctrlKey: true })
    expect(dirty()).toBe(false)
    expect(cell('A1').text()).toBe('ab')
  })

  it('requires a matching token, pastes from the top left, restores both corners and resets on route change', async () => {
    await mountRoute('/reports/21/edit')
    const { data, clipboardData } = clipboard()
    await cell('B1').trigger('click', { shiftKey: true })
    await grid().trigger('copy', { clipboardData })
    expect(data.get('text/plain')).toBe('标题\t')
    expect(data.get('application/x-aibi-report-cells')).toMatch(/^[0-9a-f]{32}$/)
    await cell('D4').trigger('click')
    await cell('B4').trigger('click', { shiftKey: true })
    await grid().trigger('paste', { clipboardData: clipboard().clipboardData })
    expect(uiMock.warning).toHaveBeenCalledWith('只能粘贴在这份报表里复制的格子')
    expect(dirty()).toBe(false)
    await grid().trigger('paste', { clipboardData })
    expect(cell('B4').text()).toBe('标题')
    expect(wrapper.get('[data-test="selected-coord"]').text()).toBe('B4:C4')
    await wrapper.get('[data-test="undo"]').trigger('click')
    expect(wrapper.get('[data-test="selected-coord"]').text()).toBe('B4:D4')
    expect(dirty()).toBe(false)
    api.getReportTemplate.mockResolvedValue(makeTemplateDetail({ id: 22 }))
    await router.push('/reports/22/edit')
    await flushPromises()
    expect(wrapper.get('[data-test="redo"]').attributes('disabled')).toBeDefined()
    await grid().trigger('paste', { clipboardData })
    expect(uiMock.warning).toHaveBeenCalledTimes(2)
  })

  it.each(['undo', 'redo'])('refuses a copied formula when %s restores another cell with the same ID', async (direction) => {
    const detail = makeTemplateDetail()
    detail.template.cells = [
      { id: 'c-1', row: 1, column: 1, content: { type: 'FORMULA', expression: '11' } },
      { id: 'c-2', row: 1, column: 3, content: { type: 'FORMULA', expression: '{c-1}*2' } },
    ]
    api.getReportTemplate.mockResolvedValue(detail)
    await mountRoute('/reports/21/edit')
    await cell('C1').trigger('click', { shiftKey: true })
    await grid().trigger('keydown', { key: 'Delete' })
    await flushPromises()
    for (const [place, expression] of [['B1', '22'], ['C1', 'B1*2']]) {
      await cell(place).trigger('click')
      findSelectByTestId(wrapper, 'cell-kind-select').vm.$emit('update:modelValue', 'FORMULA')
      await flushPromises()
      const input = wrapper.get('textarea[data-test="formula-input"]')
      await input.setValue(expression)
      await input.trigger('keydown', { key: 'Enter' })
      await flushPromises()
    }
    expect(cell('C1').text()).toContain('=B1*2')
    const travel = async (action: string) => {
      // Clear, create and edit B1, create and edit C1.
      for (let i = 0; i < 5; i++) await wrapper.get(`[data-test="${action}"]`).trigger('click')
    }
    if (direction === 'redo') await travel('undo')
    await cell('C1').trigger('click')
    const { clipboardData } = clipboard()
    await grid().trigger('copy', { clipboardData })
    await travel(direction)
    expect(cell('C1').text()).toContain(direction === 'undo' ? '=A1*2' : '=B1*2')
    await cell('D1').trigger('click')
    uiMock.confirm.mockClear()
    await grid().trigger('paste', { clipboardData })
    await flushPromises()
    expect(uiMock.warning).toHaveBeenCalledWith('复制的格子引用的内容已被替换，请重新复制')
    expect(uiMock.confirm).not.toHaveBeenCalled()
    expect(cell('D1').text()).toBe('')
  })

  it('asks once about overwrite, lost links, formula references and parent resets, then honours cancellation', async () => {
    const detail = makeTemplateDetail()
    detail.template.sources.push({ id: 's2', name: '上月', datasetId: 1, filters: [], links: [{ cellId: 'c-a2', fieldId: 105 }] })
    detail.template.cells.push({ id: 'f', row: 4, column: 4, content: { type: 'FORMULA', expression: '{c-a2}' } })
    api.getReportTemplate.mockResolvedValue(detail)
    await mountRoute('/reports/21/edit')
    const { clipboardData } = clipboard()
    await grid().trigger('copy', { clipboardData })
    await cell('A2').trigger('click')
    uiMock.confirm.mockRejectedValueOnce('cancel')
    await grid().trigger('paste', { clipboardData })
    await flushPromises()
    expect(uiMock.confirm).toHaveBeenCalledTimes(1)
    const message = uiMock.confirm.mock.calls[0][0]
    for (const text of ['覆盖 A2', '上月', '引用失效', 'C3 的左父格']) expect(message).toContain(text)
    expect(dirty()).toBe(false)
    await grid().trigger('paste', { clipboardData })
    await flushPromises()
    expect(cell('A2').text()).toBe('标题')
    await wrapper.get('[data-test="undo"]').trigger('click')
    expect(dirty()).toBe(false)
  })
})

describe('report wizards', () => {
  function dialog<T extends HTMLElement = HTMLButtonElement>(selector: string) {
    const element = document.body.querySelector<T>(`[role=dialog] ${selector}`)
    if (!element) throw new Error(selector)
    return element
  }

  it('cancels an overwrite without history, then inserts and undoes the whole range in one step', async () => {
    await mountRoute('/reports/21/edit')
    await wrapper.get('[data-test="wizard-cross"]').trigger('click')
    await flushPromises()
    uiMock.confirm.mockRejectedValueOnce('cancel')
    dialog('[data-test="wizard-insert"]').click()
    await flushPromises()
    expect(uiMock.confirm.mock.calls[0][0]).toContain('覆盖 A1:C3 内的 3 个格子')
    expect(wrapper.get('[data-test="undo"]').attributes('disabled')).toBeDefined()
    expect(wrapper.get('[data-test="selected-coord"]').text()).toBe('A1')
    expect(wrapper.get('td[data-coord="A1"]').text()).toBe('标题')
    dialog('[data-test="wizard-insert"]').click()
    await flushPromises()
    expect(wrapper.get('[data-test="selected-coord"]').text()).toBe('A1:C3')
    expect(wrapper.get('td[data-coord="C1"]').text()).toBe('合计')
    await wrapper.get('[data-test="undo"]').trigger('click')
    expect(wrapper.get('td[data-coord="A1"]').text()).toBe('标题')
    expect(wrapper.get('[data-test="selected-coord"]').text()).toBe('A1')
    expect(wrapper.find('[data-test="dirty-indicator"]').exists()).toBe(false)
    await wrapper.get('[data-test="redo"]').trigger('click')
    expect(wrapper.get('td[data-coord="C1"]').text()).toBe('合计')
  })

  it('locks totals for shares and removes the count share when switching back to details', async () => {
    await mountRoute('/reports/21/edit')
    await wrapper.get('[data-test="wizard-group"]').trigger('click')
    await flushPromises()
    const detail = dialog<HTMLInputElement>('input[type="checkbox"]')
    detail.click()
    await flushPromises()
    const aggregation = dialog<HTMLSelectElement>('[aria-label="汇总2"]')
    aggregation.value = 'COUNT'
    aggregation.dispatchEvent(new Event('change'))
    await flushPromises()
    const share = dialog<HTMLInputElement>('[aria-label="占比2"]')
    const total = dialog<HTMLInputElement>('section:last-child label:nth-child(2) input')
    total.click()
    await flushPromises()
    expect(total.checked).toBe(false)
    share.click()
    await flushPromises()
    expect(total.checked).toBe(true)
    expect(total.disabled).toBe(true)
    detail.click()
    await flushPromises()
    expect(share.checked).toBe(false)
    expect(share.disabled).toBe(true)
    expect(total.disabled).toBe(false)
    expect(dialog('.wizard').textContent).toContain('带明细时计数列不能计算占比')
  })
})
