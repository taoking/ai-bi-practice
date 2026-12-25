// Report designer page tests (#536; PRD US-96, US-73, US-95; 架构 §3.2, §3.6, §3.7):
// create/edit flows, row/column editing & parent-reset notice, unknown template syntax read-only
// mode, unsaved leave guard (onBeforeRouteLeave + beforeunload), 409 version conflict reload,
// in-place 403 DATASOURCE_NOT_GRANTED, 403 Forbidden view, and 422 REPORT_INVALID cell highlight.
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { flushPromises, mount, type VueWrapper } from '@vue/test-utils'
import { createPinia, setActivePinia } from 'pinia'
import { createMemoryHistory, createRouter, type Router } from 'vue-router'
import { ApiError } from '../../../api/errors'
import type { CurrentUser, Report, ReportTemplateDetail } from '../../../api/types'
import { useAuthStore } from '../../../stores/auth'
import { useUiStore } from '../../../stores/ui'
import { currentUsers } from '../../../test/fixtures/users'
import { NOT_GRANTED_NOTICE } from '../../../utils/datasourceAccess'
import ReportEditorView from '../ReportEditorView.vue'

const api = vi.hoisted(() => ({
  getReportTemplate: vi.fn(),
  createReport: vi.fn(),
  updateReport: vi.fn(),
}))
vi.mock('../../../api/endpoints/reports', () => api)

const uiMock = vi.hoisted(() => ({
  confirm: vi.fn(),
  success: vi.fn(),
  warning: vi.fn(),
  handleApiError: vi.fn(),
}))
vi.mock('element-plus', async (importOriginal) => ({
  ...(await importOriginal<typeof import('element-plus')>()),
  ElMessageBox: { confirm: uiMock.confirm },
  ElMessage: { success: uiMock.success, warning: uiMock.warning },
}))
vi.mock('../../../utils/handleError', () => ({ handleApiError: uiMock.handleApiError }))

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
      global: { plugins: [pinia, router] },
      attachTo: document.body,
    },
  )
  await flushPromises()
  return wrapper
}

beforeEach(() => {
  for (const fn of [...Object.values(api), ...Object.values(uiMock)]) fn.mockReset()
  api.getReportTemplate.mockResolvedValue(makeTemplateDetail())
  api.createReport.mockResolvedValue(makeSavedReport({ id: 55, name: '新报表', description: '说明', version: 1 }))
  api.updateReport.mockResolvedValue(makeSavedReport({ version: 4 }))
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
        parameters: [{ id: 'p1', name: '月份' }],
        cells: [
          ...base.template.cells,
          { id: 'c-f1', row: 1, column: 4, content: { type: 'FORMULA', expression: 'C3*2' } },
        ],
      } as unknown as ReportTemplateDetail['template'],
    })

    await mountRoute('/reports/21/edit')

    const notice = wrapper.get('[data-test="unsupported-template-notice"]')
    expect(notice.text()).toContain('parameters')
    expect(notice.text()).toContain('FORMULA')
    expect(wrapper.get('[data-test="save"]').attributes('disabled')).toBeDefined()
    expect(wrapper.get('td[data-coord="D1"]').text()).toContain('FORMULA')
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

  it('renders 403 ForbiddenView when editing another user report returns FORBIDDEN', async () => {
    api.getReportTemplate.mockRejectedValueOnce(new ApiError(403, { code: 'FORBIDDEN', message: '无权编辑' }))
    await mountRoute('/reports/21/edit')

    expect(wrapper.find('[data-test="report-editor-forbidden"]').exists()).toBe(true)
    expect(wrapper.text()).toContain('403')
    expect(uiMock.handleApiError).not.toHaveBeenCalled()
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
