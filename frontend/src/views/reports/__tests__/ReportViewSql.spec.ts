// "查看 SQL" on the report view page (#674; PRD US-94): who is offered it, what is sent, and a report that is withdrawn.
import { afterEach, beforeEach, expect, it, vi } from 'vitest'
import { flushPromises, mount, type VueWrapper } from '@vue/test-utils'
import { createPinia, setActivePinia } from 'pinia'
import { ApiError } from '../../../api/errors'
import type { CurrentUser, Report, ReportParameterSummary } from '../../../api/types'
import ReportParameterBar from '../../../report/ReportParameterBar.vue'
import { useAuthStore } from '../../../stores/auth'
import { reportSql } from '../../../test/fixtures/generatedSql'
import { publishedReportDetail, t1ReportResult, unpublishedReportDetail } from '../../../test/fixtures/reports'
import { currentUsers } from '../../../test/fixtures/users'
import ReportView from '../ReportView.vue'

const api = vi.hoisted(() => ({ getReport: vi.fn(), renderReport: vi.fn(), getReportSql: vi.fn() }))
vi.mock('../../../api/endpoints/reports', () => api)
const ui = vi.hoisted(() => ({ warning: vi.fn() }))
vi.mock('element-plus', async (importOriginal) => ({
  ...(await importOriginal<typeof import('element-plus')>()),
  ElMessage: { warning: ui.warning },
}))
vi.mock('vue-router', async (importOriginal) => ({
  ...(await importOriginal<typeof import('vue-router')>()),
  useRouter: () => ({ push: vi.fn() }),
}))

const REGION: ReportParameterSummary = {
  id: 'p-region', name: '区域', type: 'SINGLE_SELECT', valueType: 'STRING', required: true, hasOptions: false,
  defaultValue: { mode: 'FIXED', value: '华东' },
}
const YEAR: ReportParameterSummary = {
  id: 'p-year', name: '年份', type: 'SINGLE_SELECT', valueType: 'INTEGER', required: false, hasOptions: false,
}

let wrapper: VueWrapper
async function open(report: Report = unpublishedReportDetail, user: CurrentUser = currentUsers.EDITOR): Promise<void> {
  Object.assign(useAuthStore(), { user, loaded: true })
  api.getReport.mockResolvedValue(report)
  wrapper = mount(ReportView, { props: { reportId: report.id }, attachTo: document.body })
  await flushPromises()
}
const button = () => wrapper.find('[data-test="view-sql"]')
const inDialog = (name: string) => document.body.querySelector(`[data-test="${name}"]`)?.textContent?.trim()
async function click(): Promise<void> {
  await button().trigger('click')
  await flushPromises()
}

beforeEach(() => {
  setActivePinia(createPinia())
  for (const fn of [...Object.values(api), ui.warning]) fn.mockReset()
  api.renderReport.mockResolvedValue(t1ReportResult)
  api.getReportSql.mockResolvedValue(reportSql)
})
afterEach(() => {
  wrapper?.unmount()
  document.body.innerHTML = ''
})

it.each<[string, Report, CurrentUser, boolean]>([
  ['the owner', unpublishedReportDetail, currentUsers.EDITOR, true],
  ['ADMIN, of the report of somebody else', unpublishedReportDetail, currentUsers.ADMIN, true],
  ['another EDITOR', publishedReportDetail, currentUsers.EDITOR, false],
  ['a VIEWER', publishedReportDetail, currentUsers.VIEWER, false],
  ['a VIEWER who owns it from earlier times', { ...publishedReportDetail, ownerId: currentUsers.VIEWER.id }, currentUsers.VIEWER, false],
])('%s', async (_who, report, user, offered) => {
  await open(report, user)
  expect(button().exists()).toBe(offered)
})

it('is not offered to an owner who cannot get a result without a datasource grant', async () => {
  api.renderReport.mockRejectedValue(new ApiError(403, { code: 'DATASOURCE_NOT_GRANTED', message: '没有授权' }))
  await open()
  expect(button().exists()).toBe(false)
})

it('asks for the SQL with the values in the bar, queried or not, leaving out what was not changed', async () => {
  await open({ ...unpublishedReportDetail, parameters: [REGION, YEAR] })
  await click()
  expect(api.getReportSql).toHaveBeenLastCalledWith(21, {}, expect.any(AbortSignal))
  expect(document.body.querySelector('.el-dialog__title')?.textContent).toBe(`查看 SQL · ${unpublishedReportDetail.name}`)
  expect(inDialog('report-sql-basis')).toMatch(/^按已保存的报表和参数栏当前的值生成/)
  expect(inDialog('view-sql-statement-title')).toBe('语句 1：汇总')

  document.body.querySelector<HTMLElement>('[data-test="view-sql-close"]')!.click()
  wrapper.getComponent(ReportParameterBar).vm.$emit('change', 'p-region', '华北')
  await flushPromises()
  await click()
  expect(api.getReportSql).toHaveBeenLastCalledWith(21, { parameters: { 'p-region': '华北' } }, expect.any(AbortSignal))
  expect(api.renderReport).toHaveBeenCalledTimes(1)
})

it('sends nothing while a required value is missing, and marks it', async () => {
  await open({ ...unpublishedReportDetail, parameters: [REGION] })
  const bar = wrapper.getComponent(ReportParameterBar)
  bar.vm.$emit('change', 'p-region', null)
  await flushPromises()
  await click()
  expect(api.getReportSql).not.toHaveBeenCalled()
  expect(ui.warning).toHaveBeenCalledWith('请按参数栏里的提示填写或修改后再查看 SQL')
  expect(bar.props('errors')).toEqual({ 'p-region': '请填写必填参数' })
})

it('a refused query keeps its marks in the bar', async () => {
  const message = '参数“年份”必须是整数'
  api.renderReport.mockRejectedValue(
    new ApiError(400, { code: 'VALIDATION_FAILED', message: '有误', fieldErrors: [{ field: 'parameters.p-year', code: 'RANGE', message }] }),
  )
  await open({ ...unpublishedReportDetail, parameters: [YEAR] })
  await click()
  expect(wrapper.getComponent(ReportParameterBar).props('errors')).toEqual({ 'p-year': message })
})

it('a refusal is shown in the dialog; the result stays', async () => {
  api.getReportSql.mockRejectedValue(new ApiError(403, { code: 'FORBIDDEN', message: 'SQL 数据集的查询语句只有管理员能查看' }))
  await open()
  await click()
  expect(inDialog('view-sql-error')).toContain('SQL 数据集的查询语句只有管理员能查看')
  expect(wrapper.find('[data-testid="report-table"]').exists()).toBe(true)
})

it('not visible any more: the dialog closes and the whole page changes', async () => {
  api.getReportSql.mockRejectedValue(new ApiError(403, { code: 'RESOURCE_NOT_VISIBLE', message: 'x' }))
  await open()
  await click()
  expect(wrapper.get('[data-test="meta-error"]').attributes('data-error-kind')).toBe('not-visible')
  expect(wrapper.getComponent({ name: 'ReportSqlDialog' }).props('request')).toBeNull()
})

it('another report: closes the dialog and aborts', async () => {
  api.getReportSql.mockReturnValue(new Promise(() => {}))
  await open()
  await click()
  const signal = api.getReportSql.mock.calls[0][2] as AbortSignal
  await wrapper.setProps({ reportId: 22 })
  await flushPromises()
  expect(signal.aborted).toBe(true)
  expect(wrapper.getComponent({ name: 'ReportSqlDialog' }).props('request')).toBeNull()
})
