// Report list page (#535; PRD US-70, US-97, AC-01):
// pagination, search, sorting, who can see each report, role/owner actions, delete.
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { flushPromises, mount, type VueWrapper } from '@vue/test-utils'
import { createPinia, setActivePinia } from 'pinia'
import { ApiError } from '../../../api/errors'
import type { ReportSummary, Role } from '../../../api/types'
import VisibilityDialog from '../../../components/common/VisibilityDialog.vue'
import { useAuthStore } from '../../../stores/auth'
import {
  otherEditorReportSummary,
  publishedReportSummary,
  reportPage,
  unpublishedReportSummary,
} from '../../../test/fixtures/reports'
import { currentUsers } from '../../../test/fixtures/users'
import { formatDateTime } from '../../../utils/format'
import ReportListView from '../ReportListView.vue'

const api = vi.hoisted(() => ({
  listReports: vi.fn(),
  deleteReport: vi.fn(),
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
  wrapper = mount(ReportListView, {
    global: { plugins: [pinia], stubs: { VisibilityDialog: true } },
    attachTo: document.body,
  })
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
  it('renders columns, marks UNPUBLISHED as "未发布" and ALL_USERS as "所有人"', async () => {
    await mountView('ADMIN')

    expect(api.listReports).toHaveBeenCalledWith({ page: 1, size: 20 }, expect.any(AbortSignal))
    const headers = wrapper.findAll('.el-table__header th').map((th) => th.text())
    expect(headers).toEqual(['名称', '可见范围', '说明', '所有者', '更新时间', '创建时间', '操作'])

    const unpublishedRow = row(unpublishedReportSummary.name)
    expect(unpublishedRow.get('[data-test="visibility"]').text()).toBe('未发布')
    expect(unpublishedRow.get('[data-test="description"]').text()).toBe(unpublishedReportSummary.description)
    expect(unpublishedRow.text()).toContain('编辑者')
    expect(unpublishedRow.text()).toContain(formatDateTime(unpublishedReportSummary.updatedAt))

    const publishedRow = row(publishedReportSummary.name)
    expect(publishedRow.get('[data-test="visibility"]').text()).toBe('所有人')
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

  it.each(['RESOURCE_NOT_VISIBLE', 'REPORT_NOT_PUBLISHED'] as const)(
    'delete refused with %s: says only that it is not visible, and reads the list again', async (code) => {
      api.deleteReport.mockRejectedValue(new ApiError(403, { code, message: '报表还没有发布', requestId: 'r-9' }))
      await mountView('ADMIN')
      await row(publishedReportSummary.name).get('[data-test="delete"]').trigger('click')
      await flushPromises()
      expect(ui.handleApiError.mock.calls[0][0]).toMatchObject({
        code: 'RESOURCE_NOT_VISIBLE', message: '你没有权限查看这份报表。', requestId: 'r-9',
      })
      expect(api.listReports).toHaveBeenCalledTimes(2)
    },
  )

  it('does not call deleteReport when confirmation is cancelled', async () => {
    ui.confirm.mockRejectedValue('cancel')
    await mountView('ADMIN')

    await row(publishedReportSummary.name).get('[data-test="delete"]').trigger('click')
    await flushPromises()

    expect(api.deleteReport).not.toHaveBeenCalled()
  })
})

describe('ReportListView: visibility (#643, US-98)', () => {
  const has = (name: string) => row(name).find('[data-test="set-visibility"]').exists()
  const label = (name: string) => row(name).get('[data-test="visibility"]').text()
  const dialog = () => wrapper.findComponent(VisibilityDialog)
  const own = unpublishedReportSummary.name
  async function openDialog(name = own): Promise<void> {
    await row(name).get('[data-test="set-visibility"]').trigger('click')
  }

  it('ADMIN can set it on all, EDITOR on own, VIEWER on none', async () => {
    await mountView('ADMIN')
    expect([own, publishedReportSummary.name, otherEditorReportSummary.name].map(has)).toEqual([true, true, true])
    wrapper.unmount()
    await mountView('EDITOR')
    expect([own, publishedReportSummary.name, otherEditorReportSummary.name].map(has)).toEqual([true, false, false])
    wrapper.unmount()
    await mountView('VIEWER')
    expect(wrapper.find('[data-test="set-visibility"]').exists()).toBe(false)
  })

  it('shows a number of people only when the backend sent one', async () => {
    const items: ReportSummary[] = [
      { ...unpublishedReportSummary, visibility: 'SPECIFIC_USERS', visibleUserCount: 2 },
      { ...publishedReportSummary, visibility: 'SPECIFIC_USERS', visibleUserCount: 0 },
      { ...otherEditorReportSummary, visibility: 'SPECIFIC_USERS' },
    ]
    api.listReports.mockResolvedValue({ ...reportPage, items })
    await mountView('ADMIN')
    expect(items.map((r) => label(r.name))).toEqual(['指定 2 人', '仅自己', '指定可见'])
  })

  it('a saved change is in the row before the list answers', async () => {
    await mountView('EDITOR')
    await openDialog()
    expect(dialog().props()).toMatchObject({ kind: 'REPORT', resource: { id: 21, name: own, ownerId: 2 } })
    api.listReports.mockReturnValue(new Promise(() => {}))
    dialog().vm.$emit('saved', { settings: { visibility: 'SPECIFIC_USERS', users: [], version: 4 }, previousVersion: 3 })
    await flushPromises()
    expect(dialog().exists()).toBe(false)
    expect(label(own)).toBe('仅自己')
    expect(api.listReports).toHaveBeenCalledTimes(2)
  })

  it('refused: closes, says why without the publication state, and reads the list again', async () => {
    await mountView('ADMIN')
    await openDialog()
    dialog().vm.$emit('refused', new ApiError(403, { code: 'REPORT_NOT_PUBLISHED', message: '还没有发布' }))
    await flushPromises()
    expect(dialog().exists()).toBe(false)
    expect(ui.handleApiError.mock.calls[0][0].message).toBe('你没有权限查看这份报表。')
    expect(api.listReports).toHaveBeenCalledTimes(2)
  })
})
