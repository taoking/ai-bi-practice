// Report list page (#535; PRD US-70, US-97, AC-01):
// pagination, search, sorting, visibility badge ("未发布" / "已发布"), role/owner actions, delete.
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { flushPromises, mount, type VueWrapper } from '@vue/test-utils'
import { createPinia, setActivePinia } from 'pinia'
import { ApiError } from '../../../api/errors'
import type { Role } from '../../../api/types'
import { useAuthStore } from '../../../stores/auth'
import { useUiStore } from '../../../stores/ui'
import {
  otherEditorReportSummary,
  publishedReportSummary,
  reportPage,
  unpublishedReportSummary,
} from '../../../test/fixtures/reports'
import { currentUsers } from '../../../test/fixtures/users'
import { NOT_GRANTED_NOTICE, REPORT_PUBLISH_NOTICE } from '../../../utils/datasourceAccess'
import { formatDateTime } from '../../../utils/format'
import ReportListView from '../ReportListView.vue'

const api = vi.hoisted(() => ({
  listReports: vi.fn(),
  deleteReport: vi.fn(),
  publishReport: vi.fn(),
  unpublishReport: vi.fn(),
}))
vi.mock('../../../api/endpoints/reports', () => api)

const ui = vi.hoisted(() => ({
  confirm: vi.fn(),
  success: vi.fn(),
  handleApiError: vi.fn(),
  showErrorToast: vi.fn(),
  push: vi.fn(),
}))
vi.mock('element-plus', async (importOriginal) => ({
  ...(await importOriginal<typeof import('element-plus')>()),
  ElMessageBox: { confirm: ui.confirm },
  ElMessage: { success: ui.success },
}))
vi.mock('../../../utils/handleError', () => ({ handleApiError: ui.handleApiError, showErrorToast: ui.showErrorToast }))
vi.mock('vue-router', async (importOriginal) => ({
  ...(await importOriginal<typeof import('vue-router')>()),
  useRouter: () => ({ push: ui.push }),
}))

let wrapper: VueWrapper

async function mountView(role: Role = 'ADMIN'): Promise<VueWrapper> {
  const pinia = createPinia()
  setActivePinia(pinia)
  const auth = useAuthStore()
  auth.user = { ...currentUsers[role] }
  auth.loaded = true
  wrapper = mount(ReportListView, { global: { plugins: [pinia] }, attachTo: document.body })
  await flushPromises()
  return wrapper
}

function row(name: string) {
  const tr = wrapper.findAll('.el-table__body tr').find((r) => r.find('[data-test="name"]').text() === name)
  if (!tr) throw new Error(`no row ${name}`)
  return tr
}

beforeEach(() => {
  for (const fn of [...Object.values(api), ...Object.values(ui)]) fn.mockReset()
  api.listReports.mockResolvedValue(reportPage)
  api.deleteReport.mockResolvedValue(undefined)
  ui.confirm.mockResolvedValue('confirm')
})

afterEach(() => {
  wrapper?.unmount()
  document.body.innerHTML = ''
})

describe('ReportListView (US-70, US-97)', () => {
  it('renders columns, marks UNPUBLISHED as "未发布" and ALL_USERS as "已发布"', async () => {
    await mountView('ADMIN')

    expect(api.listReports).toHaveBeenCalledWith({ page: 1, size: 20 }, expect.any(AbortSignal))
    const headers = wrapper.findAll('.el-table__header th').map((th) => th.text())
    expect(headers).toEqual(['名称', '状态', '说明', '所有者', '更新时间', '创建时间', '操作'])

    const unpublishedRow = row(unpublishedReportSummary.name)
    expect(unpublishedRow.get('[data-test="visibility"]').text()).toBe('未发布')
    expect(unpublishedRow.get('[data-test="description"]').text()).toBe(unpublishedReportSummary.description)
    expect(unpublishedRow.text()).toContain('编辑者')
    expect(unpublishedRow.text()).toContain(formatDateTime(unpublishedReportSummary.updatedAt))

    const publishedRow = row(publishedReportSummary.name)
    expect(publishedRow.get('[data-test="visibility"]').text()).toBe('已发布')
    expect(publishedRow.get('[data-test="description"]').text()).toBe('—')
  })

  it('sorts by name through the API', async () => {
    await mountView('ADMIN')
    await wrapper.findAll('.el-table__header th')[0].trigger('click')
    await flushPromises()
    expect(api.listReports).toHaveBeenLastCalledWith({ page: 1, size: 20, sort: 'name,asc' }, expect.any(AbortSignal))
  })

  it('navigates to /reports/:id when clicking name or "查看", and /reports/new or /reports/:id/edit for create/edit', async () => {
    await mountView('VIEWER')
    expect(wrapper.find('[data-test="report-create"]').exists()).toBe(false)
    await row(publishedReportSummary.name).get('[data-test="open-view"]').trigger('click')
    expect(ui.push).toHaveBeenLastCalledWith(`/reports/${publishedReportSummary.id}`)

    await row(publishedReportSummary.name).get('[data-test="view"]').trigger('click')
    expect(ui.push).toHaveBeenLastCalledWith(`/reports/${publishedReportSummary.id}`)

    wrapper.unmount()
    await mountView('EDITOR')
    await wrapper.get('[data-test="report-create"]').trigger('click')
    expect(ui.push).toHaveBeenLastCalledWith('/reports/new')

    await row(unpublishedReportSummary.name).get('[data-test="edit"]').trigger('click')
    expect(ui.push).toHaveBeenLastCalledWith(`/reports/${unpublishedReportSummary.id}/edit`)
  })

  it('enforces create, edit and delete permissions: ADMIN all, EDITOR own only, VIEWER none', async () => {
    await mountView('ADMIN')
    expect(wrapper.find('[data-test="report-create"]').exists()).toBe(true)
    expect(row(unpublishedReportSummary.name).find('[data-test="edit"]').exists()).toBe(true)
    expect(row(publishedReportSummary.name).find('[data-test="edit"]').exists()).toBe(true)
    expect(row(otherEditorReportSummary.name).find('[data-test="edit"]').exists()).toBe(true)
    expect(row(unpublishedReportSummary.name).find('[data-test="delete"]').exists()).toBe(true)
    expect(row(publishedReportSummary.name).find('[data-test="delete"]').exists()).toBe(true)
    expect(row(otherEditorReportSummary.name).find('[data-test="delete"]').exists()).toBe(true)

    wrapper.unmount()
    await mountView('EDITOR')
    expect(wrapper.find('[data-test="report-create"]').exists()).toBe(true)
    expect(row(unpublishedReportSummary.name).find('[data-test="edit"]').exists()).toBe(true)
    expect(row(publishedReportSummary.name).find('[data-test="edit"]').exists()).toBe(false)
    expect(row(otherEditorReportSummary.name).find('[data-test="edit"]').exists()).toBe(false)
    expect(row(unpublishedReportSummary.name).find('[data-test="delete"]').exists()).toBe(true)
    expect(row(publishedReportSummary.name).find('[data-test="delete"]').exists()).toBe(false)
    expect(row(otherEditorReportSummary.name).find('[data-test="delete"]').exists()).toBe(false)

    wrapper.unmount()
    await mountView('VIEWER')
    expect(wrapper.find('[data-test="report-create"]').exists()).toBe(false)
    expect(row(publishedReportSummary.name).find('[data-test="edit"]').exists()).toBe(false)
    expect(row(publishedReportSummary.name).find('[data-test="delete"]').exists()).toBe(false)
  })

  it('deletes a report after confirmation and reloads the list', async () => {
    await mountView('EDITOR')
    await row(unpublishedReportSummary.name).get('[data-test="delete"]').trigger('click')
    await flushPromises()

    expect(ui.confirm).toHaveBeenCalledOnce()
    expect(api.deleteReport).toHaveBeenCalledWith(unpublishedReportSummary.id)
    expect(ui.success).toHaveBeenCalledWith(`已删除「${unpublishedReportSummary.name}」`)
    expect(api.listReports).toHaveBeenCalledTimes(2)
  })

  it('reloads list when delete returns 404 NOT_FOUND', async () => {
    const err = new ApiError(404, { code: 'NOT_FOUND', message: '报表不存在' })
    api.deleteReport.mockRejectedValue(err)
    await mountView('ADMIN')

    await row(publishedReportSummary.name).get('[data-test="delete"]').trigger('click')
    await flushPromises()

    expect(ui.handleApiError).toHaveBeenCalledWith(err)
    expect(api.listReports).toHaveBeenCalledTimes(2)
  })

  it('does not call deleteReport when confirmation is cancelled', async () => {
    ui.confirm.mockRejectedValue('cancel')
    await mountView('ADMIN')

    await row(publishedReportSummary.name).get('[data-test="delete"]').trigger('click')
    await flushPromises()

    expect(api.deleteReport).not.toHaveBeenCalled()
  })
})

describe('ReportListView: publish and unpublish (#566)', () => {
  const click = async (name: string, action: 'publish' | 'unpublish') => {
    await row(name).get(`[data-test="${action}"]`).trigger('click')
    await flushPromises()
  }
  const has = (name: string, action: string) => row(name).find(`[data-test="${action}"]`).exists()

  it('offers the action that fits the visibility: ADMIN on all, EDITOR on own, VIEWER on none', async () => {
    await mountView('ADMIN')
    expect([has(unpublishedReportSummary.name, 'publish'), has(unpublishedReportSummary.name, 'unpublish')]).toEqual([true, false])
    expect([has(publishedReportSummary.name, 'publish'), has(publishedReportSummary.name, 'unpublish')]).toEqual([false, true])
    expect(has(otherEditorReportSummary.name, 'publish')).toBe(true)
    wrapper.unmount()

    await mountView('EDITOR')
    expect(has(unpublishedReportSummary.name, 'publish')).toBe(true)
    expect(has(publishedReportSummary.name, 'unpublish')).toBe(false)
    expect(has(otherEditorReportSummary.name, 'publish')).toBe(false)
    wrapper.unmount()

    await mountView('VIEWER')
    expect(wrapper.find('[data-test="publish"], [data-test="unpublish"]').exists()).toBe(false)
  })

  it('specific user access can be taken back but not widened', async () => {
    api.listReports.mockResolvedValue({ ...reportPage, items: [{ ...unpublishedReportSummary, visibility: 'SPECIFIC_USERS' }] })
    await mountView('ADMIN')
    expect(has(unpublishedReportSummary.name, 'publish')).toBe(false)
    expect(has(unpublishedReportSummary.name, 'unpublish')).toBe(true)
  })

  it('publishing says first who will see what, sends the version, and updates the row before the list answers', async () => {
    await mountView('EDITOR')
    api.publishReport.mockResolvedValue({ ...unpublishedReportSummary, visibility: 'ALL_USERS', version: 4, parameters: [] })
    api.listReports.mockReturnValue(new Promise(() => {}))
    await click(unpublishedReportSummary.name, 'publish')
    expect(ui.confirm.mock.calls[0][0]).toContain(REPORT_PUBLISH_NOTICE)
    expect(REPORT_PUBLISH_NOTICE).toMatch(/所有登录用户.*包括没有数据源使用授权的人/)
    expect(api.publishReport).toHaveBeenCalledExactlyOnceWith(unpublishedReportSummary.id, { version: 3 })
    expect(ui.success).toHaveBeenCalledWith(`已发布「${unpublishedReportSummary.name}」`)
    expect(api.listReports).toHaveBeenCalledTimes(2)
    expect(row(unpublishedReportSummary.name).get('[data-test="visibility"]').text()).toBe('已发布')

    api.unpublishReport.mockResolvedValue({ ...unpublishedReportSummary, version: 5, parameters: [] })
    await click(unpublishedReportSummary.name, 'unpublish')
    expect(ui.confirm.mock.calls[1][0]).toContain('只有所有者和管理员能看到')
    expect(api.unpublishReport).toHaveBeenCalledExactlyOnceWith(unpublishedReportSummary.id, { version: 4 })
  })

  it('sends nothing when the confirmation is cancelled', async () => {
    ui.confirm.mockRejectedValue('cancel')
    await mountView('ADMIN')
    await click(unpublishedReportSummary.name, 'publish')
    await click(publishedReportSummary.name, 'unpublish')
    expect(api.publishReport).not.toHaveBeenCalled()
    expect(api.unpublishReport).not.toHaveBeenCalled()
  })

  it('explains a missing datasource grant in place, naming the report', async () => {
    api.publishReport.mockRejectedValue(new ApiError(403, { code: 'DATASOURCE_NOT_GRANTED', message: 'x' }))
    await mountView('EDITOR')
    await click(unpublishedReportSummary.name, 'publish')
    const notice = wrapper.get('[data-test="publish-not-granted"]').text()
    expect(notice).toContain(NOT_GRANTED_NOTICE)
    expect(notice).toContain(unpublishedReportSummary.name)
    expect(ui.handleApiError).not.toHaveBeenCalled()
    expect(ui.success).not.toHaveBeenCalled()
    expect(row(unpublishedReportSummary.name).get('[data-test="publish"]').attributes('disabled')).toBeUndefined()
  })

  it('409 goes to the conflict dialog, whose reload reads the list again; 404 and no longer visible reload at once', async () => {
    const conflict = new ApiError(409, { code: 'VERSION_CONFLICT', message: 'x' })
    api.publishReport.mockRejectedValueOnce(conflict)
    await mountView('ADMIN')
    await click(unpublishedReportSummary.name, 'publish')
    expect(ui.handleApiError).toHaveBeenLastCalledWith(conflict)
    expect(api.listReports).toHaveBeenCalledTimes(1)
    useUiStore().openConflict(conflict)
    await useUiStore().conflict?.reload()
    expect(api.listReports).toHaveBeenCalledTimes(2)

    api.publishReport.mockRejectedValueOnce(new ApiError(404, { code: 'NOT_FOUND', message: 'x' }))
    await click(unpublishedReportSummary.name, 'publish')
    expect(api.listReports).toHaveBeenCalledTimes(3)

    api.publishReport.mockRejectedValueOnce(new ApiError(403, { code: 'RESOURCE_NOT_VISIBLE', message: 'x' }))
    await click(unpublishedReportSummary.name, 'publish')
    expect(api.listReports).toHaveBeenCalledTimes(4)
  })

  it('a failure after the page was left is still told, without the conflict dialog', async () => {
    let fail!: (e: unknown) => void
    api.unpublishReport.mockReturnValue(new Promise((_, reject) => (fail = reject)))
    await mountView('ADMIN')
    await click(publishedReportSummary.name, 'unpublish')
    expect(row(publishedReportSummary.name).get('[data-test="unpublish"]').attributes('disabled')).toBeDefined()
    wrapper.unmount()
    fail(new ApiError(409, { code: 'VERSION_CONFLICT', message: '版本冲突', requestId: 'req-1' }))
    await flushPromises()
    expect(ui.handleApiError).not.toHaveBeenCalled()
    expect(ui.showErrorToast).toHaveBeenCalledExactlyOnceWith({
      message: `「${publishedReportSummary.name}」取消发布失败：版本冲突`,
      requestId: 'req-1',
    })
  })
})
