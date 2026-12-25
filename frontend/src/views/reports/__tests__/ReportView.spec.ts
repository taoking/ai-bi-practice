// Report view page (#535; PRD US-97, 架构 §3.7):
// metadata + render, unpublished badge, description, generatedAt, refresh, notices,
// in-place handling of loading / permission / template / data / limit / busy / query errors
// (never via toast), and owner/ADMIN delete (including when datasource grant was revoked).
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { flushPromises, mount, type VueWrapper } from '@vue/test-utils'
import { createPinia, setActivePinia } from 'pinia'
import { ApiError } from '../../../api/errors'
import type { CurrentUser } from '../../../api/types'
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
import ReportView from '../ReportView.vue'

const api = vi.hoisted(() => ({
  getReport: vi.fn(),
  renderReport: vi.fn(),
  deleteReport: vi.fn(),
}))
vi.mock('../../../api/endpoints/reports', () => api)

const ui = vi.hoisted(() => ({
  confirm: vi.fn(),
  success: vi.fn(),
  handleApiError: vi.fn(),
  push: vi.fn(),
}))
vi.mock('element-plus', async (importOriginal) => ({
  ...(await importOriginal<typeof import('element-plus')>()),
  ElMessageBox: { confirm: ui.confirm },
  ElMessage: { success: ui.success },
}))
vi.mock('../../../utils/handleError', () => ({ handleApiError: ui.handleApiError }))
vi.mock('vue-router', async (importOriginal) => ({
  ...(await importOriginal<typeof import('vue-router')>()),
  useRouter: () => ({ push: ui.push }),
}))

let wrapper: VueWrapper

async function mountView(reportId = 21, user: CurrentUser = currentUsers.EDITOR): Promise<VueWrapper> {
  const auth = useAuthStore()
  auth.user = user
  auth.loaded = true
  wrapper = mount(ReportView, { props: { reportId }, attachTo: document.body })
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

  it('VIEWER viewing a published report sees "已发布" and no edit or delete button', async () => {
    api.getReport.mockResolvedValue(publishedReportDetail)
    await mountView(22, currentUsers.VIEWER)

    expect(wrapper.get('[data-test="visibility"]').text()).toBe('已发布')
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
  it('shows REPORT_NOT_PUBLISHED from getReport in place and skips renderReport', async () => {
    api.getReport.mockRejectedValue(
      new ApiError(403, { code: 'REPORT_NOT_PUBLISHED', message: '报表尚未发布', requestId: 'req-np' }),
    )
    await mountView(21, currentUsers.VIEWER)

    expect(api.renderReport).not.toHaveBeenCalled()
    expect(ui.handleApiError).not.toHaveBeenCalled()
    const box = wrapper.get('[data-test="meta-error"]')
    expect(box.attributes('data-error-kind')).toBe('not-published')
    expect(box.text()).toContain('报表尚未发布')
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
      new ApiError(403, { code: 'REPORT_NOT_PUBLISHED', message: '报表尚未发布', requestId: 'req-np2' }),
    )
    await wrapper.setProps({ reportId: 22 })
    await flushPromises()

    expect(wrapper.get('[data-test="report-view"]').attributes('data-render-state')).toBe('error')
    expect(wrapper.get('[data-test="meta-error"]').attributes('data-error-kind')).toBe('not-published')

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

  it('shows NOT_FOUND and REPORT_NOT_PUBLISHED from renderReport in place with back buttons', async () => {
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

    wrapper.unmount()
    ui.push.mockReset()
    api.renderReport.mockRejectedValueOnce(
      new ApiError(403, { code: 'REPORT_NOT_PUBLISHED', message: '报表已被取消发布', requestId: 'req-rnp' }),
    )
    await mountView(22, currentUsers.VIEWER)

    const notPubBox = wrapper.get('[data-test="render-error"]')
    expect(notPubBox.attributes('data-error-kind')).toBe('not-published')
    expect(notPubBox.text()).toContain('无权查看此报表')
    await notPubBox.get('[data-test="error-back"]').trigger('click')
    expect(ui.push).toHaveBeenLastCalledWith('/reports')
  })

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
