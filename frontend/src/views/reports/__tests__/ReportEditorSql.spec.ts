// "查看 SQL" in the report designer (#674; PRD US-94): the template on the page with the preview parameters, what is not
// sent, and SQL datasets.
import { afterEach, beforeEach, expect, it, vi } from 'vitest'
import { flushPromises, mount, type VueWrapper } from '@vue/test-utils'
import { createPinia, setActivePinia } from 'pinia'
import { createMemoryHistory, createRouter, type Router } from 'vue-router'
import fixture from '../../../../../docs/03-设计/report-samples/dataset-fixture.json'
import { ApiError } from '../../../api/errors'
import type { CurrentUser, ReportParameter, ReportTemplate } from '../../../api/types'
import ReportParameterBar from '../../../report/ReportParameterBar.vue'
import { useAuthStore } from '../../../stores/auth'
import { reportSql } from '../../../test/fixtures/generatedSql'
import { currentUsers } from '../../../test/fixtures/users'
import ReportEditorView from '../ReportEditorView.vue'

const api = vi.hoisted(() => ({
  getReport: vi.fn(), getReportTemplate: vi.fn(), updateReport: vi.fn(), previewReport: vi.fn(), previewReportSql: vi.fn(),
}))
vi.mock('../../../api/endpoints/reports', () => api)
const datasetApi = vi.hoisted(() => ({ listDatasets: vi.fn(), getDataset: vi.fn(), listDatasetFieldValues: vi.fn() }))
vi.mock('../../../api/endpoints/datasets', () => datasetApi)
const ui = vi.hoisted(() => ({ success: vi.fn(), warning: vi.fn() }))
vi.mock('element-plus', async (importOriginal) => ({
  ...(await importOriginal<typeof import('element-plus')>()),
  ElMessage: ui,
}))

const REGION: ReportParameter = { id: 'p1', name: '区域', type: 'SINGLE_SELECT', valueType: 'STRING', required: true }

function template(patch: Partial<ReportTemplate> = {}): ReportTemplate {
  return {
    templateVersion: 1, rowCount: 2, columnCount: 2,
    sources: [{ id: 's1', name: '订单', datasetId: 1, filters: [] }],
    cells: [
      { id: 'a1', row: 1, column: 1, content: { type: 'TEXT', text: '标题' } },
      { id: 'b2', row: 2, column: 2, content: { type: 'AGGREGATE', sourceId: 's1', fieldId: 110, aggregation: 'SUM' } },
    ],
    ...patch,
  }
}

let wrapper: VueWrapper
let router: Router
async function open(opened = template(), user: CurrentUser = currentUsers.EDITOR): Promise<void> {
  api.getReportTemplate.mockResolvedValue({ id: 21, name: '月报', description: null, version: 3, template: opened })
  const pinia = createPinia()
  setActivePinia(pinia)
  Object.assign(useAuthStore(), { user: { ...user }, loaded: true })
  router = createRouter({
    history: createMemoryHistory(),
    routes: [{ path: '/reports/:id/edit', component: ReportEditorView, props: (r) => ({ reportId: Number(r.params.id) }) }],
  })
  await router.push('/reports/21/edit')
  wrapper = mount({ template: '<router-view />' }, { global: { plugins: [pinia, router] }, attachTo: document.body })
  await flushPromises()
}
const get = (name: string) => wrapper.get(`[data-test="${name}"]`)
const has = (name: string) => wrapper.find(`[data-test="${name}"]`).exists()
async function click(name: string): Promise<void> {
  await get(name).trigger('click')
  await flushPromises()
}
const sent = () => api.previewReportSql.mock.lastCall?.[0] as { template: ReportTemplate; parameters?: unknown }
const isDisabled = () => get('view-sql').attributes('disabled') !== undefined
/** Datasets by ID; the others are those of the fixture. */
function sqlDatasets(...ids: number[]): void {
  datasetApi.getDataset.mockImplementation((id: number) => {
    const [first] = fixture.datasets
    return Promise.resolve({ ...first, id, name: `数据集 ${id}`, kind: ids.includes(id) ? 'SQL' : 'TABLE' })
  })
}

beforeEach(() => {
  for (const fn of [...Object.values(api), ...Object.values(datasetApi), ...Object.values(ui)]) fn.mockReset()
  api.getReport.mockResolvedValue({ id: 21, name: '月报', visibility: 'UNPUBLISHED', ownerId: 2, version: 3 })
  api.previewReportSql.mockResolvedValue(reportSql)
  datasetApi.listDatasets.mockResolvedValue({ items: [], page: 1, size: 20, total: 0 })
  sqlDatasets()
})
afterEach(() => {
  wrapper?.unmount()
  document.body.innerHTML = ''
})

it('sends the template as it is on the page, not saved, and runs no preview', async () => {
  await open()
  await wrapper.get('td[data-coord="B2"]').trigger('click')
  await click('condition-add')
  await get('condition-value').setValue('5')
  await flushPromises()
  expect(has('dirty-indicator')).toBe(true)
  await click('view-sql')

  expect(api.previewReportSql).toHaveBeenCalledTimes(1)
  expect(sent().template.cells.find((c) => c.id === 'b2')?.conditions?.[0].values).toEqual([5])
  expect(sent()).not.toHaveProperty('parameters')
  expect(document.body.querySelector('.el-dialog__title')?.textContent).toBe('查看 SQL · 月报')
  expect(document.body.querySelector('[data-test="report-sql-basis"]')?.textContent).toContain('按页面上当前的模板生成')
  expect(document.body.querySelectorAll('[data-test="view-sql-statement"]')).toHaveLength(4)
  expect(api.previewReport).not.toHaveBeenCalled()
  expect(api.updateReport).not.toHaveBeenCalled()
})

it('a condition that is not filled in is not sent, and said', async () => {
  await open()
  await wrapper.get('td[data-coord="B2"]').trigger('click')
  await click('condition-add')
  await click('view-sql')
  expect(api.previewReportSql).not.toHaveBeenCalled()
  expect(ui.warning).toHaveBeenCalledTimes(1)
})

it('a formula that cannot be read yet is not sent, and said; once it can be, it is sent as typed', async () => {
  const formula = { id: 'a2', row: 2, column: 1, content: { type: 'FORMULA', expression: '{b2} * 2' } } as const
  await open(template({ cells: [...template().cells, formula] }))
  await wrapper.get('td[data-coord="A2"]').trigger('click')
  const input = wrapper.get<HTMLTextAreaElement>('textarea[data-test="formula-input"]')
  input.element.focus()
  await flushPromises()
  await input.setValue('B2 / (')
  await click('view-sql')
  expect(api.previewReportSql).not.toHaveBeenCalled()
  expect(ui.warning.mock.calls).toEqual([['A2 的公式还没有写对，请先改好，或按 Esc 取消修改']])

  await input.setValue('B2 / 3')
  await click('view-sql')
  expect(sent().template.cells.find((c) => c.id === 'a2')?.content).toEqual({ type: 'FORMULA', expression: '{b2} / 3' })
})

it('a required preview parameter without a value opens the parameter bar first, then goes along', async () => {
  await open(template({ parameters: [REGION] }))
  await click('view-sql')
  expect(api.previewReportSql).not.toHaveBeenCalled()
  expect(ui.warning).toHaveBeenCalledWith('请按预览里参数栏的提示填写或修改后再查看 SQL')
  const bar = wrapper.getComponent(ReportParameterBar)
  expect(bar.props('errors')).toEqual({ p1: '请填写必填参数' })

  bar.vm.$emit('change', 'p1', '华东')
  await flushPromises()
  await click('view-sql')
  expect(sent().parameters).toEqual({ p1: '华东' })
  expect(api.previewReport).not.toHaveBeenCalled()
})

it('EDITOR: disabled with the reason as soon as one source is a SQL dataset, even one that no cell uses', async () => {
  sqlDatasets(2)
  const sources = [...template().sources, { id: 's2', name: '目标', datasetId: 2, filters: [] }]
  await open(template({ sources }))
  expect(isDisabled()).toBe(true)
  expect(get('view-sql-reason').text()).toBe('SQL 数据集的查询语句只有管理员能查看')
  expect(get('view-sql').attributes('aria-describedby')).toBe(get('view-sql-reason').attributes('id'))

  wrapper.unmount()
  await open(template({ sources }), currentUsers.ADMIN)
  expect(isDisabled()).toBe(false)
  expect(has('view-sql-reason')).toBe(false)
})

it('EDITOR: a SQL dataset that only offers the options of a parameter does not count', async () => {
  sqlDatasets(2)
  await open(template({ parameters: [{ ...REGION, optionSource: { datasetId: 2, fieldId: 105 } }] }))
  expect(datasetApi.getDataset).toHaveBeenCalledWith(2, expect.any(AbortSignal))
  expect(isDisabled()).toBe(false)
})

it('a refusal is shown in the dialog only', async () => {
  api.previewReportSql.mockRejectedValue(new ApiError(403, { code: 'DATASOURCE_NOT_GRANTED', message: '你没有这个数据源的使用授权' }))
  await open()
  await click('view-sql')
  expect(document.body.querySelector('[data-test="view-sql-error"]')?.textContent).toContain('你没有这个数据源的使用授权')
  expect(has('report-preview-panel')).toBe(false)
})

it('another report: closes the dialog and aborts', async () => {
  api.previewReportSql.mockReturnValue(new Promise(() => {}))
  await open()
  await click('view-sql')
  const signal = api.previewReportSql.mock.calls[0][1] as AbortSignal
  const dialog = wrapper.getComponent({ name: 'ReportSqlDialog' })
  expect(signal.aborted).toBe(false)
  expect(dialog.props('request')).not.toBeNull()

  await router.push('/reports/22/edit')
  await flushPromises()
  expect(api.getReportTemplate).toHaveBeenLastCalledWith(22, expect.any(AbortSignal))
  expect(signal.aborted).toBe(true)
  expect(dialog.props('request')).toBeNull()
})
