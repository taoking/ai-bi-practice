// Report view page (#535; PRD US-97, 架构 §3.7):
// metadata + render, unpublished badge, description, generatedAt, refresh, notices,
// in-place handling of loading / permission / template / data / limit / busy / query errors
// (never via toast), and owner/ADMIN delete (including when datasource grant was revoked).
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { flushPromises, mount, type VueWrapper } from '@vue/test-utils'
import { createPinia, setActivePinia } from 'pinia'
import { ApiError } from '../../../api/errors'
import type { CurrentUser, Report, ReportParameterSummary } from '../../../api/types'
import { useAuthStore } from '../../../stores/auth'
import {
  publishedReportDetail,
  reportResultWithNotices,
  t1ReportResult,
  unpublishedReportDetail,
} from '../../../test/fixtures/reports'
import { currentUsers } from '../../../test/fixtures/users'
import { NOT_GRANTED_NOTICE } from '../../../utils/datasourceAccess'
import { formatDateTimeSeconds } from '../../../utils/format'
import VisibilityDialog from '../../../components/common/VisibilityDialog.vue'
import ReportParameterBar from '../../../report/ReportParameterBar.vue'
import ReportView from '../ReportView.vue'

const api = vi.hoisted(() => ({
  getReport: vi.fn(),
  renderReport: vi.fn(),
  listReportParameterValues: vi.fn(),
  deleteReport: vi.fn(),
  exportReport: vi.fn(),
}))
vi.mock('../../../api/endpoints/reports', () => api)

const ui = vi.hoisted(() => ({
  confirm: vi.fn(),
  success: vi.fn(),
  handleApiError: vi.fn(),
  showErrorToast: vi.fn(),
  saveBlob: vi.fn(),
  push: vi.fn(),
}))
vi.mock('element-plus', async (importOriginal) => ({
  ...(await importOriginal<typeof import('element-plus')>()),
  ElMessageBox: { confirm: ui.confirm },
  ElMessage: { success: ui.success },
}))
vi.mock('../../../utils/handleError', () => ({ handleApiError: ui.handleApiError, showErrorToast: ui.showErrorToast }))
vi.mock('../../../utils/download', async (importOriginal) => ({
  ...(await importOriginal<typeof import('../../../utils/download')>()),
  saveBlob: ui.saveBlob,
}))
vi.mock('vue-router', async (importOriginal) => ({
  ...(await importOriginal<typeof import('vue-router')>()),
  useRouter: () => ({ push: ui.push }),
}))

let wrapper: VueWrapper

async function mountView(reportId = 21, user: CurrentUser = currentUsers.EDITOR): Promise<VueWrapper> {
  const auth = useAuthStore()
  auth.user = user
  auth.loaded = true
  wrapper = mount(ReportView, {
    props: { reportId },
    global: { stubs: { VisibilityDialog: true } },
    attachTo: document.body,
  })
  await flushPromises()
  return wrapper
}

beforeEach(() => {
  setActivePinia(createPinia())
  vi.clearAllMocks()
  api.getReport.mockResolvedValue(unpublishedReportDetail)
  api.renderReport.mockResolvedValue(t1ReportResult)
  api.deleteReport.mockResolvedValue(undefined)
  ui.confirm.mockResolvedValue('confirm')
})

afterEach(() => {
  wrapper?.unmount()
  document.body.innerHTML = ''
})

describe('ReportView: normal display, refresh and notices (US-97)', () => {
  it('displays name, unpublished badge, description, owner, generatedAt and ReportTable', async () => {
    await mountView(21, currentUsers.EDITOR)

    expect(api.getReport).toHaveBeenCalledWith(21, expect.any(AbortSignal))
    expect(api.renderReport).toHaveBeenCalledWith(21, {}, expect.any(AbortSignal))

    expect(wrapper.get('[data-test="title"]').text()).toBe(unpublishedReportDetail.name)
    expect(wrapper.get('[data-test="visibility"]').text()).toBe('未发布')
    expect(wrapper.get('[data-test="description"]').text()).toBe(unpublishedReportDetail.description)
    expect(wrapper.get('[data-test="meta-owner"]').text()).toBe('编辑者')
    expect(wrapper.get('[data-test="generated-at"]').text()).toBe(
      formatDateTimeSeconds(t1ReportResult.generatedAt),
    )
    expect(wrapper.find('[data-test="report-notices"]').exists()).toBe(false)
    expect(wrapper.find('table[data-testid="report-table"]').exists()).toBe(true)
    expect(wrapper.find('[data-test="edit"]').exists()).toBe(true)
    expect(wrapper.find('[data-test="delete"]').exists()).toBe(true)

    await wrapper.get('[data-test="edit"]').trigger('click')
    expect(ui.push).toHaveBeenLastCalledWith('/reports/21/edit')
  })

  it('VIEWER viewing a published report sees "所有人" and no edit or delete button', async () => {
    api.getReport.mockResolvedValue(publishedReportDetail)
    await mountView(22, currentUsers.VIEWER)

    expect(wrapper.get('[data-test="visibility"]').text()).toBe('所有人')
    expect(wrapper.find('[data-test="description"]').exists()).toBe(false)
    expect(wrapper.find('[data-test="edit"]').exists()).toBe(false)
    expect(wrapper.find('[data-test="delete"]').exists()).toBe(false)
  })

  it('non-owner EDITOR viewing a published report sees no edit or delete button, while ADMIN sees both', async () => {
    api.getReport.mockResolvedValue(publishedReportDetail)
    await mountView(22, currentUsers.EDITOR)
    expect(wrapper.find('[data-test="edit"]').exists()).toBe(false)
    expect(wrapper.find('[data-test="delete"]').exists()).toBe(false)

    wrapper.unmount()
    await mountView(22, currentUsers.ADMIN)
    expect(wrapper.find('[data-test="edit"]').exists()).toBe(true)
    expect(wrapper.find('[data-test="delete"]').exists()).toBe(true)
  })

  it('shows notices above the table when result.notices is non-empty', async () => {
    api.renderReport.mockResolvedValue(reportResultWithNotices)
    await mountView(21, currentUsers.ADMIN)

    const notices = wrapper.findAll('[data-test="report-notice"]')
    expect(notices).toHaveLength(2)
    expect(notices[0].text()).toContain('有 4 组数据在表里没有对应的行')
    expect(notices[1].text()).toContain('另一条补充说明')
    // As the backend words them for this user: nothing added or left out.
    expect(notices.map((n) => n.text())).toEqual(reportResultWithNotices.notices.map((n) => n.message))
  })

  it('refreshes the report result, reflects loading state, and updates generatedAt', async () => {
    await mountView(21, currentUsers.EDITOR)
    expect(api.renderReport).toHaveBeenCalledTimes(1)
    expect(wrapper.get('[data-test="report-view"]').attributes('data-render-state')).toBe('ready')

    const updated = { ...t1ReportResult, generatedAt: '2026-12-25T12:34:56Z' }
    let resolveRefresh!: (v: typeof updated) => void
    api.renderReport.mockReturnValueOnce(
      new Promise((resolve) => {
        resolveRefresh = resolve
      }),
    )

    await wrapper.get('[data-test="refresh"]').trigger('click')
    expect(wrapper.get('[data-test="report-view"]').attributes('data-render-state')).toBe('loading')
    expect(wrapper.find('[data-test="refreshing"]').exists()).toBe(true)

    resolveRefresh(updated)
    await flushPromises()

    expect(api.renderReport).toHaveBeenCalledTimes(2)
    expect(wrapper.get('[data-test="report-view"]').attributes('data-render-state')).toBe('ready')
    expect(wrapper.get('[data-test="generated-at"]').text()).toBe(
      formatDateTimeSeconds('2026-12-25T12:34:56Z'),
    )
  })

  it('shows in-place loading state while renderReport is pending', async () => {
    let resolveRender!: (v: typeof t1ReportResult) => void
    api.renderReport.mockReturnValue(
      new Promise((resolve) => {
        resolveRender = resolve
      }),
    )

    await mountView(21, currentUsers.EDITOR)
    expect(wrapper.find('[data-test="loading-result"]').exists()).toBe(true)
    expect(wrapper.get('[data-test="report-view"]').attributes('data-render-state')).toBe('loading')

    resolveRender(t1ReportResult)
    await flushPromises()

    expect(wrapper.find('[data-test="loading-result"]').exists()).toBe(false)
    expect(wrapper.get('[data-test="report-view"]').attributes('data-render-state')).toBe('ready')
  })
})

describe('ReportView: in-place error handling without toasts (架构 §3.7)', () => {
  it.each([
    ['RESOURCE_NOT_VISIBLE', '你没有权限查看这份报表'],
    ['REPORT_NOT_PUBLISHED', '报表尚未发布'],
  ] as const)('shows %s from getReport in place and skips renderReport', async (code, message) => {
    api.getReport.mockRejectedValue(new ApiError(403, { code, message, requestId: 'req-np' }))
    await mountView(21, currentUsers.VIEWER)

    expect(api.renderReport).not.toHaveBeenCalled()
    expect(ui.handleApiError).not.toHaveBeenCalled()
    const box = wrapper.get('[data-test="meta-error"]')
    expect(box.attributes('data-error-kind')).toBe('not-visible')
    expect(box.text()).toContain('无权查看此报表')
    expect(box.text()).toContain('你没有权限查看这份报表。')
    expect(wrapper.text()).not.toContain('发布')
    expect(box.text()).toContain('req-np')

    await wrapper.get('[data-test="error-back"]').trigger('click')
    expect(ui.push).toHaveBeenCalledWith('/reports')
  })

  it('shows DATASOURCE_NOT_GRANTED in place via NotGrantedNotice while still letting owner delete', async () => {
    api.renderReport.mockRejectedValue(
      new ApiError(403, { code: 'DATASOURCE_NOT_GRANTED', message: '无数据源授权', requestId: 'req-ng' }),
    )
    await mountView(21, currentUsers.EDITOR)

    expect(ui.handleApiError).not.toHaveBeenCalled()
    const box = wrapper.get('[data-test="render-error"]')
    expect(box.attributes('data-error-kind')).toBe('not-granted')
    expect(box.get('[data-test="not-granted"]').text()).toContain(NOT_GRANTED_NOTICE)

    // Owner whose grant was revoked can still delete the report (openapi.yaml `getReport` & `deleteReport`)
    await wrapper.get('[data-test="delete"]').trigger('click')
    await flushPromises()
    expect(api.deleteReport).toHaveBeenCalledWith(21)
    expect(ui.push).toHaveBeenCalledWith('/reports')
  })

  it('shows REPORT_INVALID with problems list in place', async () => {
    api.renderReport.mockRejectedValue(
      new ApiError(422, {
        code: 'REPORT_INVALID',
        message: '模板存在 2 处错误',
        requestId: 'req-inv',
        details: {
          problems: [
            { path: 'cells[0]', cellId: 'c-a1', reason: 'FIELD_NOT_FOUND', message: 'A1 引用的字段已不存在' },
            { path: 'cells[1]', cellId: 'c-b1', reason: 'PARENT_REQUIRED', message: 'B1 缺少左父格' },
          ],
        },
      }),
    )
    await mountView(21, currentUsers.ADMIN)

    expect(ui.handleApiError).not.toHaveBeenCalled()
    const box = wrapper.get('[data-test="render-error"]')
    expect(box.attributes('data-error-kind')).toBe('invalid')
    expect(box.text()).toContain('模板存在 2 处错误')
    const items = box.findAll('[data-test="report-problems"] li')
    expect(items.map((li) => li.text())).toEqual(['A1 引用的字段已不存在', 'B1 缺少左父格'])
  })

  it('shows REPORT_DATA_INVALID in place', async () => {
    api.renderReport.mockRejectedValue(
      new ApiError(422, {
        code: 'REPORT_DATA_INVALID',
        message: 'C3 取的城市在同一组里有不止一个值，请改成分组或汇总',
        requestId: 'req-di',
        details: { reason: 'VALUE_NOT_UNIQUE', cellId: 'c-c3' },
      }),
    )
    await mountView(21, currentUsers.ADMIN)

    expect(ui.handleApiError).not.toHaveBeenCalled()
    const box = wrapper.get('[data-test="render-error"]')
    expect(box.attributes('data-error-kind')).toBe('data-invalid')
    expect(box.text()).toContain('C3 取的城市在同一组里有不止一个值')
  })

  it('shows REPORT_TOO_LARGE with limit detail in place', async () => {
    api.renderReport.mockRejectedValue(
      new ApiError(422, {
        code: 'REPORT_TOO_LARGE',
        message: '报表结果超过 100000 格上限',
        requestId: 'req-tl',
        details: { limit: 'RESULT_CELLS', max: 100000 },
      }),
    )
    await mountView(21, currentUsers.ADMIN)

    expect(ui.handleApiError).not.toHaveBeenCalled()
    const box = wrapper.get('[data-test="render-error"]')
    expect(box.attributes('data-error-kind')).toBe('too-large')
    expect(box.text()).toContain('报表结果超过 100000 格上限')
    expect(box.get('[data-test="limit-detail"]').text()).toBe('报表结果格子数超过上限（最多 100000 格）')
  })

  it('shows QUERY_BUSY in place with a retry button that re-calls renderReport', async () => {
    api.renderReport
      .mockRejectedValueOnce(
        new ApiError(503, { code: 'QUERY_BUSY', message: '当前同时生成的报表已达上限', requestId: 'req-busy' }),
      )
      .mockResolvedValueOnce(t1ReportResult)

    await mountView(21, currentUsers.ADMIN)
    expect(ui.handleApiError).not.toHaveBeenCalled()
    const box = wrapper.get('[data-test="render-error"]')
    expect(box.attributes('data-error-kind')).toBe('busy')
    expect(box.text()).toContain('当前同时生成的报表已达上限')

    await box.get('[data-test="retry-render"]').trigger('click')
    await flushPromises()

    expect(api.renderReport).toHaveBeenCalledTimes(2)
    expect(wrapper.find('[data-test="render-error"]').exists()).toBe(false)
    expect(wrapper.find('table[data-testid="report-table"]').exists()).toBe(true)
  })

  it('clears stale result when a refresh fails', async () => {
    await mountView(21, currentUsers.ADMIN)
    expect(wrapper.find('table[data-testid="report-table"]').exists()).toBe(true)

    api.renderReport.mockRejectedValueOnce(
      new ApiError(422, { code: 'REPORT_TOO_LARGE', message: '数据太多，请缩小参数范围' }),
    )
    await wrapper.get('[data-test="refresh"]').trigger('click')
    await flushPromises()

    expect(wrapper.find('table[data-testid="report-table"]').exists()).toBe(false)
    expect(wrapper.get('[data-test="render-error"]').attributes('data-error-kind')).toBe('too-large')
  })

  it('shows NOT_FOUND and retryable 500 from getReport in place', async () => {
    api.getReport.mockRejectedValueOnce(
      new ApiError(404, { code: 'NOT_FOUND', message: '报表不存在', requestId: 'req-404' }),
    )
    await mountView(999, currentUsers.ADMIN)
    expect(api.renderReport).not.toHaveBeenCalled()
    expect(ui.handleApiError).not.toHaveBeenCalled()
    expect(wrapper.get('[data-test="meta-error"]').attributes('data-error-kind')).toBe('not-found')
    expect(wrapper.find('[data-test="retry-meta"]').exists()).toBe(false)

    wrapper.unmount()
    api.getReport
      .mockRejectedValueOnce(new ApiError(500, { code: 'INTERNAL_ERROR', message: '服务异常', requestId: 'req-500' }))
      .mockResolvedValueOnce(unpublishedReportDetail)
    await mountView(21, currentUsers.ADMIN)
    expect(wrapper.get('[data-test="meta-error"]').attributes('data-error-kind')).toBe('general')
    await wrapper.get('[data-test="retry-meta"]').trigger('click')
    await flushPromises()
    expect(wrapper.find('[data-test="meta-error"]').exists()).toBe(false)
    expect(wrapper.get('[data-test="title"]').text()).toBe(unpublishedReportDetail.name)
  })

  it('reloads when reportId prop changes', async () => {
    await mountView(21, currentUsers.ADMIN)
    expect(api.getReport).toHaveBeenCalledWith(21, expect.any(AbortSignal))

    api.getReport.mockResolvedValueOnce(publishedReportDetail)
    api.renderReport.mockResolvedValueOnce(reportResultWithNotices)
    await wrapper.setProps({ reportId: 22 })
    await flushPromises()

    expect(api.getReport).toHaveBeenLastCalledWith(22, expect.any(AbortSignal))
    expect(api.renderReport).toHaveBeenLastCalledWith(22, {}, expect.any(AbortSignal))
    expect(wrapper.get('[data-test="title"]').text()).toBe(publishedReportDetail.name)
  })

  it('resets loadingResult when switching reportId mid-render and the new getReport fails', async () => {
    let resolveOldRender!: (v: typeof t1ReportResult) => void
    api.renderReport.mockImplementationOnce(
      () =>
        new Promise((resolve) => {
          resolveOldRender = resolve
        }),
    )

    await mountView(21, currentUsers.ADMIN)
    expect(wrapper.get('[data-test="report-view"]').attributes('data-render-state')).toBe('loading')

    api.getReport.mockRejectedValueOnce(
      new ApiError(403, { code: 'RESOURCE_NOT_VISIBLE', message: '你没有权限查看这份报表', requestId: 'req-np2' }),
    )
    await wrapper.setProps({ reportId: 22 })
    await flushPromises()

    expect(wrapper.get('[data-test="report-view"]').attributes('data-render-state')).toBe('error')
    expect(wrapper.get('[data-test="meta-error"]').attributes('data-error-kind')).toBe('not-visible')

    // Late resolution of the aborted old render must not overwrite the new error state
    resolveOldRender(t1ReportResult)
    await flushPromises()
    expect(wrapper.get('[data-test="report-view"]').attributes('data-render-state')).toBe('error')
    expect(wrapper.find('table[data-testid="report-table"]').exists()).toBe(false)
  })

  it('ignores stale getReport and renderReport responses after switching reportId mid-flight', async () => {
    // 1. Stale getReport resolves after new report has already loaded
    let resolveOldMeta!: (v: typeof unpublishedReportDetail) => void
    api.getReport
      .mockImplementationOnce(
        () =>
          new Promise((resolve) => {
            resolveOldMeta = resolve
          }),
      )
      .mockResolvedValueOnce(publishedReportDetail)
    api.renderReport.mockResolvedValueOnce(reportResultWithNotices)

    await mountView(21, currentUsers.ADMIN)
    await wrapper.setProps({ reportId: 22 })
    await flushPromises()

    expect(wrapper.get('[data-test="title"]').text()).toBe(publishedReportDetail.name)
    expect(wrapper.get('[data-test="report-view"]').attributes('data-render-state')).toBe('ready')

    resolveOldMeta(unpublishedReportDetail)
    await flushPromises()
    expect(wrapper.get('[data-test="title"]').text()).toBe(publishedReportDetail.name)
    expect(api.renderReport).toHaveBeenCalledTimes(1)

    // 2. Stale renderReport resolves/rejects after new report's renderReport completes
    wrapper.unmount()
    vi.clearAllMocks()
    let rejectOldRender!: (reason: unknown) => void
    api.getReport.mockResolvedValueOnce(unpublishedReportDetail).mockResolvedValueOnce(publishedReportDetail)
    api.renderReport
      .mockImplementationOnce(
        () =>
          new Promise((_resolve, reject) => {
            rejectOldRender = reject
          }),
      )
      .mockResolvedValueOnce(reportResultWithNotices)

    await mountView(21, currentUsers.ADMIN)
    await wrapper.setProps({ reportId: 22 })
    await flushPromises()

    expect(wrapper.get('[data-test="title"]').text()).toBe(publishedReportDetail.name)
    expect(wrapper.get('[data-test="generated-at"]').text()).toBe(
      formatDateTimeSeconds(reportResultWithNotices.generatedAt),
    )

    rejectOldRender(new ApiError(500, { code: 'INTERNAL_ERROR', message: '旧请求失败' }))
    await flushPromises()
    expect(wrapper.get('[data-test="report-view"]').attributes('data-render-state')).toBe('ready')
    expect(wrapper.find('[data-test="render-error"]').exists()).toBe(false)
    expect(wrapper.get('[data-test="title"]').text()).toBe(publishedReportDetail.name)
  })

  it('shows NOT_FOUND from renderReport in place with a back button', async () => {
    api.renderReport.mockRejectedValueOnce(
      new ApiError(404, { code: 'NOT_FOUND', message: '报表不存在或已被删除', requestId: 'req-r404' }),
    )
    await mountView(21, currentUsers.ADMIN)

    const notFoundBox = wrapper.get('[data-test="render-error"]')
    expect(notFoundBox.attributes('data-error-kind')).toBe('not-found')
    expect(notFoundBox.text()).toContain('报表不存在')
    expect(notFoundBox.text()).toContain('req-r404')
    await notFoundBox.get('[data-test="error-back"]').trigger('click')
    expect(ui.push).toHaveBeenLastCalledWith('/reports')
  })

  it.each(['RESOURCE_NOT_VISIBLE', 'REPORT_NOT_PUBLISHED'] as const)(
    '%s on a refresh: the open page becomes the one a direct link gives, without the old name, state or result',
    async (code) => {
      const err = new ApiError(403, { code, message: 'x', requestId: 'req-rnp' })
      api.getReport.mockRejectedValueOnce(err)
      await mountView(22, currentUsers.VIEWER)
      const direct = wrapper.get('[data-test="report-view"]').html()
      wrapper.unmount()

      api.getReport.mockResolvedValueOnce(publishedReportDetail)
      await mountView(22, currentUsers.VIEWER)
      expect(wrapper.get('[data-test="visibility"]').text()).toBe('所有人')
      api.renderReport.mockRejectedValueOnce(err)
      await wrapper.get('[data-test="refresh"]').trigger('click')
      await flushPromises()

      const withoutIds = (html: string) => html.replace(/id="[^"]*"/g, '')
      expect(withoutIds(wrapper.get('[data-test="report-view"]').html())).toBe(withoutIds(direct))
      expect(wrapper.text()).not.toContain(publishedReportDetail.name)
      expect(wrapper.text()).not.toContain('发布')
      expect(ui.handleApiError).not.toHaveBeenCalled()
      await wrapper.get('[data-test="error-back"]').trigger('click')
      expect(ui.push).toHaveBeenLastCalledWith('/reports')
    },
  )

  it('does not navigate or delete after unmount while delete or confirm is pending', async () => {
    // 1. Unmount while delete request is in flight
    let resolveDelete!: () => void
    api.deleteReport.mockImplementationOnce(
      () =>
        new Promise<void>((resolve) => {
          resolveDelete = resolve
        }),
    )

    await mountView(21, currentUsers.EDITOR)
    await wrapper.get('[data-test="delete"]').trigger('click')
    await flushPromises()
    expect(api.deleteReport).toHaveBeenCalledWith(21)

    wrapper.unmount()
    resolveDelete()
    await flushPromises()
    expect(ui.push).not.toHaveBeenCalled()
    expect(ui.success).not.toHaveBeenCalled()

    // 2. Unmount while confirmation dialog is open
    vi.clearAllMocks()
    let resolveConfirm!: (v: string) => void
    ui.confirm.mockImplementationOnce(
      () =>
        new Promise<string>((resolve) => {
          resolveConfirm = resolve
        }),
    )
    await mountView(21, currentUsers.EDITOR)
    await wrapper.get('[data-test="delete"]').trigger('click')
    wrapper.unmount()
    resolveConfirm('confirm')
    await flushPromises()
    expect(api.deleteReport).not.toHaveBeenCalled()
  })

  it('aborts in-flight requests on unmount', async () => {
    let capturedSignal: AbortSignal | undefined
    api.renderReport.mockImplementation((_id, _body, signal?: AbortSignal) => {
      capturedSignal = signal
      return new Promise(() => undefined)
    })

    await mountView(21, currentUsers.EDITOR)
    expect(capturedSignal?.aborted).toBe(false)

    wrapper.unmount()
    expect(capturedSignal?.aborted).toBe(true)
  })
})

describe('ReportView: parameters (#565)', () => {
  const MONTH: ReportParameterSummary = {
    id: 'p-month',
    name: '月份',
    type: 'MONTH',
    required: true,
    hasOptions: false,
    defaultValue: { mode: 'RELATIVE', preset: 'LAST_MONTH' },
  }
  const REGION: ReportParameterSummary = {
    id: 'p-region',
    name: '区域',
    type: 'MULTI_SELECT',
    valueType: 'STRING',
    required: false,
    hasOptions: true,
    defaultValue: { mode: 'FIXED', value: ['华东'] },
  }

  function withParameters(...parameters: ReportParameterSummary[]): Report {
    return { ...publishedReportDetail, parameters }
  }

  const bar = () => wrapper.getComponent(ReportParameterBar)

  function badParameter(field: string, message: string): ApiError {
    return new ApiError(400, {
      code: 'VALIDATION_FAILED',
      message: '请求参数有误',
      requestId: 'req-400',
      fieldErrors: [{ field, code: 'RANGE', message }],
    })
  }

  it('shows no parameter bar without parameters', async () => {
    await mountView()
    expect(wrapper.find('[data-test="report-parameter-bar"]').exists()).toBe(false)
  })

  it('shows the defaults (server time zone) and leaves them out of the request; sends changes, and null / [] for cleared ones', async () => {
    vi.useFakeTimers({ now: new Date('2026-06-30T17:00:00Z'), toFake: ['Date'] })
    try {
      api.getReport.mockResolvedValue(withParameters(MONTH, REGION))
      await mountView(22, currentUsers.VIEWER)
      expect(bar().props('values')).toEqual({ 'p-month': '2026-06', 'p-region': ['华东'] })
      expect(bar().find('[data-test="param-time-zone-note"]').exists()).toBe(false)
      expect(api.renderReport).toHaveBeenLastCalledWith(22, {}, expect.any(AbortSignal))

      bar().vm.$emit('change', 'p-region', [])
      await flushPromises()
      expect(api.renderReport).toHaveBeenCalledTimes(1)
      expect(bar().find('[data-test="param-stale"]').exists()).toBe(true)
      await bar().get('[data-test="param-query"]').trigger('click')
      await flushPromises()
      expect(api.renderReport).toHaveBeenLastCalledWith(22, { parameters: { 'p-region': [] } }, expect.any(AbortSignal))
      expect(bar().find('[data-test="param-stale"]').exists()).toBe(false)

      bar().vm.$emit('change', 'p-month', '2026-01')
      await flushPromises()
      await wrapper.get('[data-test="refresh"]').trigger('click')
      await flushPromises()
      expect(api.renderReport).toHaveBeenLastCalledWith(
        22,
        { parameters: { 'p-month': '2026-01', 'p-region': [] } },
        expect.any(AbortSignal),
      )

      await bar().get('[data-test="param-reset"]').trigger('click')
      await bar().get('[data-test="param-query"]').trigger('click')
      await flushPromises()
      expect(api.renderReport).toHaveBeenLastCalledWith(22, {}, expect.any(AbortSignal))
    } finally {
      vi.useRealTimers()
    }
  })

  it.each([
    ['Pacific/Kiritimati', '2026-06'],
    ['Pacific/Pago_Pago', '2026-05'],
  ])('counts relative defaults in the server time zone %s, not the browser zone', async (serverTimeZone, month) => {
    vi.useFakeTimers({ now: new Date('2026-06-30T17:00:00Z'), toFake: ['Date'] })
    try {
      api.getReport.mockResolvedValue(withParameters(MONTH))
      await mountView(22, { ...currentUsers.VIEWER, serverTimeZone })
      expect(bar().props('values')).toEqual({ 'p-month': month })
    } finally {
      vi.useRealTimers()
    }
  })

  it('a server time zone the browser does not know: prefills in UTC, says so, and still queries', async () => {
    vi.useFakeTimers({ now: new Date('2026-06-30T17:00:00Z'), toFake: ['Date'] })
    try {
      const user = { ...currentUsers.VIEWER, serverTimeZone: 'Mars/Olympus' }
      api.getReport.mockResolvedValue(withParameters(MONTH))
      await mountView(22, user)
      expect(bar().props('values')).toEqual({ 'p-month': '2026-05' })
      expect(bar().get('[data-test="param-time-zone-note"]').text()).toBe(
        '浏览器不认识服务器时区 Mars/Olympus，相对日期按 UTC 预填，查询和导出仍按服务器时区',
      )
      expect(api.renderReport).toHaveBeenLastCalledWith(22, {}, expect.any(AbortSignal))

      // Nothing relative, nothing to explain.
      wrapper.unmount()
      api.getReport.mockResolvedValue(withParameters(REGION))
      await mountView(22, user)
      expect(bar().find('[data-test="param-time-zone-note"]').exists()).toBe(false)
    } finally {
      vi.useRealTimers()
    }
  })

  it('waits for a required value without a default, then marks it when queried anyway', async () => {
    api.getReport.mockResolvedValue(withParameters({ ...MONTH, defaultValue: undefined }))
    await mountView(22, currentUsers.VIEWER)
    expect(api.renderReport).not.toHaveBeenCalled()
    expect(wrapper.get('[data-test="report-view"]').attributes('data-render-state')).toBe('needs-parameters')
    expect(wrapper.get('[data-test="needs-parameters"]').text()).toContain('「月份」')
    expect(bar().find('[data-test="param-error"]').exists()).toBe(false)

    await bar().get('[data-test="param-query"]').trigger('click')
    expect(api.renderReport).not.toHaveBeenCalled()
    expect(bar().get('[data-test="param-error"]').text()).toBe('请填写必填参数')

    bar().vm.$emit('change', 'p-month', '2026-06')
    await flushPromises()
    // Filled in, but not queried yet: the page says what to do next and is not "loading".
    expect(api.renderReport).not.toHaveBeenCalled()
    expect(wrapper.get('[data-test="needs-parameters"]').text()).toBe('点击「查询」查看结果。')
    expect(wrapper.get('[data-test="report-view"]').attributes('data-render-state')).toBe('needs-query')

    await bar().get('[data-test="param-query"]').trigger('click')
    await flushPromises()
    expect(wrapper.find('[data-test="needs-parameters"]').exists()).toBe(false)
    expect(api.renderReport).toHaveBeenCalledWith(22, { parameters: { 'p-month': '2026-06' } }, expect.any(AbortSignal))
    expect(wrapper.find('table[data-testid="report-table"]').exists()).toBe(true)
  })

  it('does not send a wrongly formatted value and keeps the last result', async () => {
    api.getReport.mockResolvedValue(withParameters({ ...MONTH, type: 'DATE_RANGE', required: false, defaultValue: undefined }))
    await mountView(22, currentUsers.VIEWER)
    bar().vm.$emit('change', 'p-month', ['2026-06-30', '2026-06-01'])
    await flushPromises()
    expect(bar().get('[data-test="param-error"]').text()).toBe('开始日期不能晚于结束日期')
    await bar().get('[data-test="param-query"]').trigger('click')
    expect(api.renderReport).toHaveBeenCalledTimes(1)
    expect(wrapper.find('table[data-testid="report-table"]').exists()).toBe(true)
  })

  it('does not send a DECIMAL that would be rounded', async () => {
    api.getReport.mockResolvedValue(
      withParameters({ id: 'p-min', name: '最低金额', type: 'SINGLE_SELECT', valueType: 'DECIMAL', required: false, hasOptions: false }),
    )
    await mountView(22, currentUsers.VIEWER)
    const input = bar().get('input[data-test="param-text"]')
    await input.setValue('12345678901234567891.12')
    await bar().get('[data-test="param-query"]').trigger('click')
    expect(bar().get('[data-test="param-error"]').text()).toContain('超出能准确处理的范围')
    expect(api.renderReport).toHaveBeenCalledTimes(1)
    await input.setValue('1.50')
    await bar().get('[data-test="param-query"]').trigger('click')
    await flushPromises()
    expect(api.renderReport).toHaveBeenLastCalledWith(22, { parameters: { 'p-min': 1.5 } }, expect.any(AbortSignal))
  })

  it('an aborted query leaves the old result marked as not made with the values in the bar', async () => {
    api.getReport.mockResolvedValue(withParameters(MONTH))
    await mountView(22, currentUsers.VIEWER)
    api.renderReport.mockRejectedValueOnce(new DOMException('aborted', 'AbortError'))
    bar().vm.$emit('change', 'p-month', '2026-01')
    await flushPromises()
    await bar().get('[data-test="param-query"]').trigger('click')
    await flushPromises()
    expect(wrapper.find('table[data-testid="report-table"]').exists()).toBe(true)
    expect(bar().find('[data-test="param-stale"]').exists()).toBe(true)
  })

  it('shows a 400 at the control until that value changes', async () => {
    api.getReport.mockResolvedValue(withParameters(MONTH, REGION))
    api.renderReport.mockRejectedValueOnce(badParameter('parameters.p-month', '偏移后超出年份范围'))
    await mountView(22, currentUsers.VIEWER)
    expect(wrapper.get('[data-test="render-error"]').attributes('data-error-kind')).toBe('parameters')
    expect(bar().get('[data-parameter-id="p-month"] [data-test="param-error"]').text()).toBe('偏移后超出年份范围')
    expect(wrapper.find('[data-test="reload-report"]').exists()).toBe(false)

    bar().vm.$emit('change', 'p-region', ['华北'])
    await flushPromises()
    expect(bar().find('[data-test="param-error"]').exists()).toBe(true)
    bar().vm.$emit('change', 'p-month', '2026-06')
    await flushPromises()
    expect(bar().find('[data-test="param-error"]').exists()).toBe(false)
  })

  it('offers to reload when the backend names a parameter the page does not know', async () => {
    api.getReport.mockResolvedValue(withParameters(REGION))
    api.renderReport.mockRejectedValueOnce(badParameter('parameters.p-new', '请填写必填参数“月份”'))
    await mountView(22, currentUsers.VIEWER)
    expect(wrapper.get('[data-test="render-error"]').text()).toContain('请填写必填参数“月份”')
    api.getReport.mockResolvedValue(withParameters(REGION, { ...MONTH, id: 'p-new' }))
    await wrapper.get('[data-test="reload-report"]').trigger('click')
    await flushPromises()
    expect(bar().findAll('[data-test="report-parameter"]')).toHaveLength(2)
    expect(wrapper.find('[data-test="render-error"]').exists()).toBe(false)
  })

  it('a new query replaces the one under way; its late answer is dropped', async () => {
    api.getReport.mockResolvedValue(withParameters(MONTH))
    await mountView(22, currentUsers.VIEWER)
    const answers: Array<(v: typeof t1ReportResult) => void> = []
    api.renderReport.mockImplementation(() => new Promise((resolve) => answers.push(resolve)))

    bar().vm.$emit('change', 'p-month', '2026-01')
    await flushPromises()
    await bar().get('[data-test="param-query"]').trigger('click')
    const firstSignal: AbortSignal = api.renderReport.mock.calls[1][2]
    bar().vm.$emit('change', 'p-month', '2026-02')
    await flushPromises()
    await bar().get('[data-test="param-query"]').trigger('click')
    expect(firstSignal.aborted).toBe(true)
    expect(api.renderReport.mock.calls[2][1]).toEqual({ parameters: { 'p-month': '2026-02' } })

    answers[1]({ ...t1ReportResult, generatedAt: '2026-12-26T02:00:00Z' })
    await flushPromises()
    answers[0]({ ...t1ReportResult, generatedAt: '2026-12-26T01:00:00Z' })
    await flushPromises()
    expect(wrapper.get('[data-test="generated-at"]').text()).toBe(formatDateTimeSeconds('2026-12-26T02:00:00Z'))
    expect(bar().find('[data-test="param-stale"]').exists()).toBe(false)
  })

  it('loads candidates through the report, and drops values and candidates when another report is opened', async () => {
    api.getReport.mockResolvedValue(withParameters(REGION))
    api.listReportParameterValues.mockResolvedValue({ values: ['华东', '华北'], truncated: false })
    await mountView(22, currentUsers.VIEWER)
    const select = () => bar().getComponent({ name: 'ElSelect' })
    select().vm.$emit('visible-change', true)
    await flushPromises()
    expect(api.listReportParameterValues).toHaveBeenCalledWith(22, 'p-region', {}, expect.any(AbortSignal))

    bar().vm.$emit('change', 'p-region', ['华北'])
    await wrapper.setProps({ reportId: 23 })
    await flushPromises()
    expect(api.renderReport).toHaveBeenLastCalledWith(23, {}, expect.any(AbortSignal))
    select().vm.$emit('visible-change', true)
    await flushPromises()
    expect(api.listReportParameterValues).toHaveBeenLastCalledWith(23, 'p-region', {}, expect.any(AbortSignal))
  })

  it('candidates refused because the report is not visible any more: the whole page changes', async () => {
    api.getReport.mockResolvedValue(withParameters(REGION))
    api.listReportParameterValues.mockRejectedValue(new ApiError(403, { code: 'REPORT_NOT_PUBLISHED', message: '还没有发布' }))
    await mountView(22, currentUsers.VIEWER)
    bar().getComponent({ name: 'ElSelect' }).vm.$emit('visible-change', true)
    await flushPromises()
    expect(wrapper.get('[data-test="meta-error"]').attributes('data-error-kind')).toBe('not-visible')
    expect(wrapper.find('[data-test="visibility"]').exists()).toBe(false)
    expect(document.body.textContent).not.toContain('发布')
  })

  it('hides the bar when the user cannot get a result at all', async () => {
    api.getReport.mockResolvedValue(withParameters(REGION))
    api.renderReport.mockRejectedValue(new ApiError(403, { code: 'DATASOURCE_NOT_GRANTED', message: '没有授权' }))
    await mountView(22, currentUsers.EDITOR)
    expect(wrapper.find('[data-test="report-parameter-bar"]').exists()).toBe(false)
  })
})

describe('ReportView: visibility (#643, US-98)', () => {
  const button = () => wrapper.find('[data-test="set-visibility"]')
  const dialog = () => wrapper.findComponent(VisibilityDialog)
  const label = () => wrapper.get('[data-test="visibility"]').text()
  const saved = (visibility: string, users: unknown[], version: number) =>
    ({ settings: { visibility, users, version }, previousVersion: version - 1 })

  it.each<[string, Report, CurrentUser, boolean]>([
    ['owner', unpublishedReportDetail, currentUsers.EDITOR, true],
    ['ADMIN', publishedReportDetail, currentUsers.ADMIN, true],
    ['other EDITOR', publishedReportDetail, currentUsers.EDITOR, false],
    ['VIEWER', publishedReportDetail, currentUsers.VIEWER, false],
    ['VIEWER who used to own it', { ...publishedReportDetail, ownerId: currentUsers.VIEWER.id }, currentUsers.VIEWER, false],
  ])('%s', async (_, detail, user, offered) => {
    api.getReport.mockResolvedValue(detail)
    await mountView(detail.id, user)
    expect(button().exists()).toBe(offered)
  })

  it('a saved change shows at once; the result stays', async () => {
    await mountView()
    await button().trigger('click')
    expect(dialog().props()).toMatchObject({ kind: 'REPORT', resource: { id: 21, ownerId: 2 } })
    dialog().vm.$emit('saved', saved('ALL_USERS', [], 4))
    await flushPromises()
    expect(dialog().exists()).toBe(false)
    expect(label()).toBe('所有人')
    await button().trigger('click')
    dialog().vm.$emit('saved', saved('SPECIFIC_USERS', [{}, {}], 5))
    await flushPromises()
    expect(label()).toBe('指定 2 人')
    expect(api.renderReport).toHaveBeenCalledTimes(1)
    expect(api.getReport).toHaveBeenCalledTimes(1)
    expect(wrapper.find('table[data-testid="report-table"]').exists()).toBe(true)
  })

  it.each(['RESOURCE_NOT_VISIBLE', 'REPORT_NOT_PUBLISHED'] as const)('refused with %s: the whole page changes', async (code) => {
    await mountView()
    await button().trigger('click')
    dialog().vm.$emit('refused', new ApiError(403, { code, message: '还没有发布' }))
    await flushPromises()
    expect(dialog().exists()).toBe(false)
    expect(wrapper.get('[data-test="meta-error"]').attributes('data-error-kind')).toBe('not-visible')
    expect(ui.handleApiError).not.toHaveBeenCalled()
  })

  it('refused for another reason: said, and the report is read again', async () => {
    const err = new ApiError(404, { code: 'NOT_FOUND', message: 'x' })
    await mountView()
    await button().trigger('click')
    api.getReport.mockRejectedValue(err)
    dialog().vm.$emit('refused', err)
    await flushPromises()
    expect(ui.handleApiError).toHaveBeenCalledWith(err)
    expect(wrapper.get('[data-test="meta-error"]').attributes('data-error-kind')).toBe('not-found')
  })

  it('closes the dialog when another report is opened', async () => {
    await mountView()
    await button().trigger('click')
    api.getReport.mockResolvedValue({ ...unpublishedReportDetail, id: 24, name: '另一张' })
    await wrapper.setProps({ reportId: 24 })
    await flushPromises()
    expect(dialog().exists()).toBe(false)
  })

  it('delete refused because it is not visible any more: the whole page changes', async () => {
    api.deleteReport.mockRejectedValue(new ApiError(403, { code: 'RESOURCE_NOT_VISIBLE', message: 'x' }))
    await mountView()
    await wrapper.get('[data-test="delete"]').trigger('click')
    await flushPromises()
    expect(wrapper.get('[data-test="meta-error"]').attributes('data-error-kind')).toBe('not-visible')
    expect(ui.handleApiError).not.toHaveBeenCalled()
    expect(ui.push).not.toHaveBeenCalled()
  })

  it.each([[403, 'RESOURCE_NOT_VISIBLE'], [403, 'REPORT_NOT_PUBLISHED'], [404, 'NOT_FOUND']] as const)(
    'a late %i %s to a delete leaves the report opened meanwhile alone',
    async (status, code) => {
      let fail!: (e: Error) => void
      api.deleteReport.mockReturnValueOnce(new Promise((_, reject) => { fail = reject }))
      await mountView()
      await wrapper.get('[data-test="delete"]').trigger('click')
      await flushPromises()
      expect(api.deleteReport).toHaveBeenCalledWith(21)
      api.getReport.mockResolvedValue({ ...unpublishedReportDetail, id: 24, name: '另一张' })
      await wrapper.setProps({ reportId: 24 })
      await flushPromises()
      fail(new ApiError(status, { code, message: 'x' }))
      await flushPromises()
      expect(ui.handleApiError).toHaveBeenCalledOnce()
      expect(wrapper.find('[data-test="meta-error"]').exists()).toBe(false)
      expect(wrapper.get('[data-test="title"]').text()).toBe('另一张')
      expect(wrapper.find('table[data-testid="report-table"]').exists()).toBe(true)
      expect(ui.push).not.toHaveBeenCalled()
    },
  )
})

describe('ReportView: Excel export (#566)', () => {
  const MIN: ReportParameterSummary = {
    id: 'p-min',
    name: '最低金额',
    type: 'SINGLE_SELECT',
    valueType: 'DECIMAL',
    required: true,
    hasOptions: true,
    defaultValue: { mode: 'FIXED', value: 10 },
  }
  const withMin = { ...publishedReportDetail, parameters: [MIN] }
  const blob = new Blob(['x'])
  const bar = () => wrapper.getComponent(ReportParameterBar)
  const exportButton = () => wrapper.get('[data-test="export"]')
  const error = () => wrapper.find('[data-test="export-error"]')
  const apiError = (status: number, code: ApiError['code'], extra: Partial<ApiError> = {}) =>
    new ApiError(status, { code, message: `msg ${code}`, requestId: 'req-x', ...extra } as ConstructorParameters<typeof ApiError>[1])

  async function clickExport(): Promise<void> {
    await exportButton().trigger('click')
    await flushPromises()
  }
  async function setMin(value: ReportParameterSummary['defaultValue'] | number | string | null): Promise<void> {
    bar().vm.$emit('change', 'p-min', value as number)
    await flushPromises()
  }

  beforeEach(() => {
    api.getReport.mockResolvedValue(withMin)
    api.exportReport.mockResolvedValue({ blob, filename: '后端给的名.xlsx' })
  })

  it('a VIEWER exports with the values in the bar, not those of the shown result, and is told so', async () => {
    await mountView(22, currentUsers.VIEWER)
    expect(wrapper.find('[data-test="export-differs"]').exists()).toBe(false)
    await clickExport()
    expect(api.exportReport).toHaveBeenLastCalledWith(22, {}, expect.any(AbortSignal))
    expect(ui.saveBlob).toHaveBeenLastCalledWith(blob, '后端给的名.xlsx')

    await setMin(20)
    expect(wrapper.get('[data-test="export-differs"]').text()).toContain('将按当前参数导出')
    await clickExport()
    expect(api.exportReport).toHaveBeenLastCalledWith(22, { parameters: { 'p-min': 20 } }, expect.any(AbortSignal))
    expect(api.renderReport).toHaveBeenCalledTimes(1)
    expect(wrapper.find('table[data-testid="report-table"]').exists()).toBe(true)

    await bar().get('[data-test="param-query"]').trigger('click')
    await flushPromises()
    expect(wrapper.find('[data-test="export-differs"]').exists()).toBe(false)
  })

  it('names the file after the report when the header gave no name', async () => {
    api.getReport.mockResolvedValue({ ...withMin, name: '6/7 月: 汇总' })
    api.exportReport.mockResolvedValue({ blob, filename: undefined })
    await mountView(22, currentUsers.VIEWER)
    await clickExport()
    expect(ui.saveBlob).toHaveBeenCalledWith(blob, '6 7 月  汇总.xlsx')
  })

  it.each([
    ['missing', null, '请填写必填参数'],
    ['not a number', 'abc', '不是数字'],
    ['a candidate that may have been rounded', 9007199254740992, '可能已被舍入'],
  ])('sends nothing while a value is %s', async (_, value, message) => {
    await mountView(22, currentUsers.VIEWER)
    await setMin(value)
    await clickExport()
    expect(api.exportReport).not.toHaveBeenCalled()
    expect(bar().get('[data-test="param-error"]').text()).toContain(message)
    expect(error().attributes('data-error-kind')).toBe('parameters')
    await setMin(5)
    expect(error().exists()).toBe(false)
  })

  it('sends a typed 1e20 as a number', async () => {
    await mountView(22, currentUsers.VIEWER)
    bar().getComponent({ name: 'ElSelect' }).vm.$emit('update:modelValue', '1e20')
    await flushPromises()
    await clickExport()
    expect(api.exportReport.mock.calls[0][1]).toEqual({ parameters: { 'p-min': 1e20 } })
  })

  it('takes one click at a time', async () => {
    let done!: (v: unknown) => void
    api.exportReport.mockReturnValueOnce(new Promise((resolve) => (done = resolve)))
    await mountView(22, currentUsers.VIEWER)
    await clickExport()
    expect(exportButton().attributes('disabled')).toBeDefined()
    expect(exportButton().text()).toContain('正在导出')
    await clickExport()
    expect(api.exportReport).toHaveBeenCalledTimes(1)
    done({ blob, filename: 'a.xlsx' })
    await flushPromises()
    expect(exportButton().attributes('disabled')).toBeUndefined()
    expect(ui.saveBlob).toHaveBeenCalledTimes(1)
  })

  it.each(['switch', 'unmount', 'losing access on a refresh'])('%s aborts the export; a file that still arrives is not saved', async (how) => {
    let done!: (v: unknown) => void
    api.exportReport.mockReturnValueOnce(new Promise((resolve) => (done = resolve)))
    await mountView(22, currentUsers.VIEWER)
    await clickExport()
    const signal: AbortSignal = api.exportReport.mock.calls[0][2]
    if (how === 'switch') await wrapper.setProps({ reportId: 24 })
    else if (how === 'unmount') wrapper.unmount()
    else {
      api.renderReport.mockRejectedValueOnce(apiError(403, 'RESOURCE_NOT_VISIBLE'))
      await wrapper.get('[data-test="refresh"]').trigger('click')
      await flushPromises()
      expect(wrapper.find('[data-test="meta-error"]').exists()).toBe(true)
    }
    await flushPromises()
    expect(signal.aborted).toBe(true)
    done({ blob, filename: 'a.xlsx' })
    await flushPromises()
    expect(ui.saveBlob).not.toHaveBeenCalled()
    if (how === 'switch') expect(exportButton().attributes('disabled')).toBeUndefined()
  })

  it('503 busy: in place with a retry, the result stays', async () => {
    api.exportReport.mockRejectedValueOnce(apiError(503, 'QUERY_BUSY'))
    await mountView(22, currentUsers.VIEWER)
    await clickExport()
    expect(error().attributes('data-error-kind')).toBe('busy')
    expect(error().text()).toContain('msg QUERY_BUSY')
    expect(error().text()).toContain('req-x')
    expect(wrapper.find('table[data-testid="report-table"]').exists()).toBe(true)
    expect(ui.handleApiError).not.toHaveBeenCalled()
    await wrapper.get('[data-test="export-retry"]').trigger('click')
    await flushPromises()
    expect(error().exists()).toBe(false)
    expect(ui.saveBlob).toHaveBeenCalledOnce()
  })

  it.each(['refresh', 'param-query'])('%s clears the error of the last export', async (trigger) => {
    api.exportReport.mockRejectedValueOnce(apiError(503, 'QUERY_BUSY'))
    await mountView(22, currentUsers.VIEWER)
    await clickExport()
    expect(error().exists()).toBe(true)
    await wrapper.get(`[data-test="${trigger}"]`).trigger('click')
    await flushPromises()
    expect(api.renderReport).toHaveBeenCalledTimes(2)
    expect(error().exists()).toBe(false)
  })

  it('422 too large: says which limit, no retry', async () => {
    api.exportReport.mockRejectedValue(
      apiError(422, 'REPORT_TOO_LARGE', { details: { limit: 'CELL_TEXT_LENGTH', max: 32767, row: 3, column: 2 } } as Partial<ApiError>),
    )
    await mountView(22, currentUsers.ADMIN)
    await clickExport()
    expect(error().attributes('data-error-kind')).toBe('too-large')
    expect(wrapper.get('[data-test="export-limit-detail"]').text()).toContain('32767')
    expect(wrapper.find('[data-test="export-retry"]').exists()).toBe(false)
  })

  it.each([
    ['REPORT_NOT_PUBLISHED', '报表还没有发布'],
    ['RESOURCE_NOT_VISIBLE', '你没有权限查看这份报表'],
  ] as const)('403 %s: the whole page changes, like after a refresh', async (code, message) => {
    api.exportReport.mockRejectedValue(new ApiError(403, { code, message, requestId: 'req-x' }))
    await mountView(22, currentUsers.EDITOR)
    await clickExport()
    const refused = wrapper.get('[data-test="meta-error"]')
    expect(refused.attributes('data-error-kind')).toBe('not-visible')
    expect(refused.text()).toContain('你没有权限查看这份报表。')
    expect(refused.text()).toContain('req-x')
    expect(refused.find('[data-test="error-back"]').exists()).toBe(true)
    expect(wrapper.text()).not.toContain('发布')
    for (const gone of ['title', 'visibility', 'export', 'export-error', 'report-body']) {
      expect(wrapper.find(`[data-test="${gone}"]`).exists(), gone).toBe(false)
    }
  })

  it('403 without a datasource grant: in place, the result stays', async () => {
    api.exportReport.mockRejectedValue(apiError(403, 'DATASOURCE_NOT_GRANTED'))
    await mountView(22, currentUsers.EDITOR)
    await clickExport()
    expect(error().attributes('data-error-kind')).toBe('not-granted')
    expect(error().text()).toContain(NOT_GRANTED_NOTICE)
    expect(wrapper.find('table[data-testid="report-table"]').exists()).toBe(true)
  })

  it('422 invalid template: lists the problems', async () => {
    const problems = ['A1 不对', 'B2 不对'].map((message, i) => ({ path: `cells[${i}]`, reason: 'FIELD_NOT_FOUND', message }))
    api.exportReport.mockRejectedValue(apiError(422, 'REPORT_INVALID', { details: { problems } } as Partial<ApiError>))
    await mountView(22, currentUsers.ADMIN)
    await clickExport()
    expect(wrapper.get('[data-test="export-problems"]').text()).toContain('B2 不对')
  })

  it('400 on a value is shown at the control; on a parameter the page does not know, with a reload', async () => {
    const bad = (field: string) =>
      apiError(400, 'VALIDATION_FAILED', { fieldErrors: [{ field, code: 'RANGE', message: '超出范围' }] } as Partial<ApiError>)
    api.exportReport.mockRejectedValueOnce(bad('parameters.p-min')).mockRejectedValueOnce(bad('parameters.p-new'))
    await mountView(22, currentUsers.VIEWER)
    await clickExport()
    expect(bar().get('[data-test="param-error"]').text()).toBe('超出范围')
    expect(error().text()).toContain('超出范围')

    await clickExport()
    await wrapper.get('[data-test="export-reload"]').trigger('click')
    await flushPromises()
    expect(api.getReport).toHaveBeenCalledTimes(2)
    expect(error().exists()).toBe(false)
  })

  it('400 on a value that was changed meanwhile: names the parameter and leaves the control alone', async () => {
    let fail!: (e: unknown) => void
    api.exportReport.mockReturnValueOnce(new Promise((_, reject) => (fail = reject)))
    await mountView(22, currentUsers.VIEWER)
    await clickExport()
    await setMin(20)
    fail(
      apiError(400, 'VALIDATION_FAILED', {
        fieldErrors: [{ field: 'parameters.p-min', code: 'RANGE', message: '超出范围' }],
      } as Partial<ApiError>),
    )
    await flushPromises()
    expect(error().text()).toContain('导出时用的「最低金额」（超出范围）不符合要求，之后参数已修改，请重新导出')
    expect(error().text()).toContain('req-x')
    expect(bar().find('[data-test="param-error"]').exists()).toBe(false)
    expect(wrapper.find('[data-test="export-reload"]').exists()).toBe(false)
  })

  it('401 shows nothing here: http.ts already goes to the login page', async () => {
    api.exportReport.mockRejectedValue(apiError(401, 'UNAUTHENTICATED'))
    await mountView(22, currentUsers.VIEWER)
    await clickExport()
    expect(error().exists()).toBe(false)
  })

  it('is not offered to somebody who cannot get a result', async () => {
    api.renderReport.mockRejectedValueOnce(apiError(403, 'DATASOURCE_NOT_GRANTED'))
    await mountView(22, currentUsers.EDITOR)
    expect(wrapper.find('[data-test="export"]').exists()).toBe(false)
  })
})

describe('ReportView: printing (#611, US-97)', () => {
  const printButton = () => wrapper.get('[data-test="print"]')
  const canPrint = () => printButton().attributes('disabled') === undefined
  const sheetText = () => document.querySelector('[data-test="print-sheet"]')!.textContent
  /** What Ctrl+P puts on paper. */
  function textOnPaper(): string {
    window.dispatchEvent(new Event('beforeprint'))
    const text = sheetText()
    window.dispatchEvent(new Event('afterprint'))
    return text
  }

  let printed: string[]
  beforeEach(() => {
    printed = []
    vi.stubGlobal('print', () => printed.push(sheetText()))
  })
  afterEach(() => vi.unstubAllGlobals())

  it('a VIEWER prints the name, the fetch time, the notices as on the page and the table, nothing else', async () => {
    api.getReport.mockResolvedValue({ ...publishedReportDetail, description: '只在页面上' })
    api.renderReport.mockResolvedValue(reportResultWithNotices)
    await mountView(22, currentUsers.VIEWER)
    await printButton().trigger('click')
    expect(printed).toHaveLength(1)
    expect(printed[0]).toContain(publishedReportDetail.name)
    expect(printed[0]).toContain(formatDateTimeSeconds(reportResultWithNotices.generatedAt))
    const onPage = wrapper.findAll('[data-test="report-notice"]').map((n) => n.text())
    const onPaper = [...document.querySelectorAll('[data-test="print-notice"]')].map((n) => n.textContent!.trim())
    expect(onPaper).toEqual(onPage)
    expect(printed[0]).not.toContain('只在页面上')
    expect(printed[0]).not.toContain('导出 Excel')
  })

  it('cannot print before there is a result, while it is refreshed, or after an error; Ctrl+P says so', async () => {
    let finish!: (r: typeof t1ReportResult) => void
    const pending = () => new Promise((resolve) => (finish = resolve))
    api.renderReport.mockReturnValueOnce(pending())
    await mountView(21)
    expect(canPrint()).toBe(false)
    expect(textOnPaper()).toContain('没有可以打印的结果')

    finish(t1ReportResult)
    await flushPromises()
    expect(canPrint()).toBe(true)
    expect(textOnPaper()).toContain('总计')

    api.renderReport.mockReturnValueOnce(pending())
    await wrapper.get('[data-test="refresh"]').trigger('click')
    expect(wrapper.find('table[data-testid="report-table"]').exists()).toBe(true)
    expect(canPrint()).toBe(false)
    expect(textOnPaper()).not.toContain('总计')

    finish(t1ReportResult)
    await flushPromises()
    api.renderReport.mockRejectedValueOnce(new ApiError(503, { code: 'QUERY_BUSY', message: '忙' }))
    await wrapper.get('[data-test="refresh"]').trigger('click')
    await flushPromises()
    expect(canPrint()).toBe(false)
    expect(textOnPaper()).toContain('没有可以打印的结果')
    expect(printed).toEqual([])
  })

  it('says so for a report that could not be loaded too', async () => {
    api.getReport.mockRejectedValue(new ApiError(404, { code: 'NOT_FOUND', message: '没有' }))
    await mountView(21)
    expect(textOnPaper().trim()).toBe('没有可以打印的结果')
  })

  it('after a parameter was changed, prints the shown result with its own fetch time', async () => {
    const month: ReportParameterSummary = { id: 'p-month', name: '月份', type: 'MONTH', required: false, hasOptions: false }
    api.getReport.mockResolvedValue({ ...publishedReportDetail, parameters: [month] })
    await mountView(22, currentUsers.VIEWER)
    wrapper.getComponent(ReportParameterBar).vm.$emit('change', 'p-month', '2026-05')
    await flushPromises()
    expect(wrapper.get('[data-test="export-differs"]').text()).toContain('「打印」打印的是下面的结果')
    await printButton().trigger('click')
    expect(api.renderReport).toHaveBeenCalledTimes(1)
    expect(printed[0]).toContain(formatDateTimeSeconds(t1ReportResult.generatedAt))
  })
})
