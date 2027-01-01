// "上传表样" in the report designer (#678): asking, replacing the canvas as one step, notices, refusals, and answers that
// come late or not at all.
import { afterEach, beforeEach, expect, it, vi } from 'vitest'
import { flushPromises, mount, type VueWrapper } from '@vue/test-utils'
import { createPinia, setActivePinia } from 'pinia'
import { createMemoryHistory, createRouter, type Router } from 'vue-router'
import fixture from '../../../../../docs/03-设计/report-samples/dataset-fixture.json'
import { ApiError } from '../../../api/errors'
import type { ReportTemplate, ReportTemplateImport } from '../../../api/types'
import ReportDesignGrid from '../../../report/ReportDesignGrid.vue'
import { MAX_IMPORT_BYTES } from '../../../report/templateImport'
import { useAuthStore } from '../../../stores/auth'
import { currentUsers } from '../../../test/fixtures/users'
import ReportEditorView from '../ReportEditorView.vue'

const api = vi.hoisted(() => ({
  getReport: vi.fn(), getReportTemplate: vi.fn(), updateReport: vi.fn(), previewReport: vi.fn(), importReportTemplate: vi.fn(),
}))
vi.mock('../../../api/endpoints/reports', () => api)
const datasetApi = vi.hoisted(() => ({ listDatasets: vi.fn(), getDataset: vi.fn(), listDatasetFieldValues: vi.fn() }))
vi.mock('../../../api/endpoints/datasets', () => datasetApi)
const ui = vi.hoisted(() => ({ success: vi.fn(), warning: vi.fn(), error: vi.fn() }))
vi.mock('element-plus', async (importOriginal) => ({
  ...(await importOriginal<typeof import('element-plus')>()),
  ElMessage: ui,
}))

const HTML = '<img src=x onerror=alert(1)><b>合计</b>'
const SOURCES = [
  { id: 's1', name: '本月', datasetId: 1, filters: [{ fieldId: 105, operator: 'EQ' as const, values: ['华东'] }] },
  { id: 's2', name: '上月', datasetId: 1, filters: [] },
]

/** Row 5 given as the header, two sources linked to each other's groups. */
function designed(): ReportTemplate {
  return {
    templateVersion: 1, rowCount: 8, columnCount: 2,
    sources: [
      { ...SOURCES[0], links: [{ cellId: 'b7', fieldId: 105 }] },
      { ...SOURCES[1], links: [{ cellId: 'a6', fieldId: 105 }] },
    ],
    cells: [
      { id: 'a5', row: 5, column: 1, content: { type: 'TEXT', text: '区域' } },
      { id: 'a6', row: 6, column: 1, expand: 'DOWN', content: { type: 'GROUP', sourceId: 's1', fieldId: 105 } },
      { id: 'b7', row: 7, column: 2, expand: 'DOWN', content: { type: 'GROUP', sourceId: 's2', fieldId: 105 } },
    ],
    page: { headerRows: { mode: 'ROWS', from: 5, to: 5 } },
  }
}
const empty = (): ReportTemplate => ({ templateVersion: 1, rowCount: 8, columnCount: 6, sources: SOURCES, cells: [] })

function form(patch: Partial<ReportTemplateImport> = {}): ReportTemplateImport {
  return {
    rowCount: 3, columnCount: 2, columnWidths: [],
    cells: [
      { id: 'n1', row: 1, column: 1, columnSpan: 2, content: { type: 'TEXT', text: '月报' } },
      { id: 'n2', row: 3, column: 1, content: { type: 'TEXT', text: HTML } },
    ],
    notices: [],
    ...patch,
  }
}

let wrapper: VueWrapper
let router: Router
async function open(template = designed()): Promise<void> {
  api.getReportTemplate.mockResolvedValue({ id: 21, name: '月报', description: null, version: 3, template })
  const pinia = createPinia()
  setActivePinia(pinia)
  Object.assign(useAuthStore(), { user: { ...currentUsers.EDITOR }, loaded: true })
  router = createRouter({
    history: createMemoryHistory(),
    routes: [
      { path: '/reports', component: { template: '<p />' } },
      { path: '/reports/:id/edit', component: ReportEditorView, props: (r) => ({ reportId: Number(r.params.id) }) },
    ],
  })
  await router.push('/reports/21/edit')
  wrapper = mount({ template: '<router-view />' }, { global: { plugins: [pinia, router] }, attachTo: document.body })
  await flushPromises()
}
const has = (name: string) => wrapper.find(`[data-test="${name}"]`).exists()
async function click(name: string): Promise<void> {
  await wrapper.get(`[data-test="${name}"]`).trigger('click')
  await flushPromises()
}
/** In the dialog, which is at the end of the body. */
const inDialog = (name: string) => document.body.querySelector<HTMLElement>(`.el-dialog [data-test="${name}"]`)
async function clickInDialog(name: string): Promise<void> {
  inDialog(name)!.click()
  await flushPromises()
}
async function choose(file = new File(['PK'], '表样.xlsx')): Promise<void> {
  const input = inDialog('upload-file') as HTMLInputElement
  Object.defineProperty(input, 'files', { value: [file], configurable: true })
  input.dispatchEvent(new Event('change'))
  await flushPromises()
}
async function upload(file?: File): Promise<void> {
  await click('upload-template')
  await choose(file)
}
const grid = () => wrapper.getComponent(ReportDesignGrid)
const canvas = () => grid().props('template')
const lossesShown = () => [...document.body.querySelectorAll('[data-test="upload-losses"] li')].map((li) => li.textContent?.trim())
const notices = () => wrapper.findAll('[data-test="import-notice"]').map((li) => li.text())
function pending() {
  let resolve!: (value: ReportTemplateImport) => void
  api.importReportTemplate.mockReturnValueOnce(new Promise((r) => { resolve = r }))
  return (value: ReportTemplateImport) => resolve(value)
}
const signal = (call = 0) => api.importReportTemplate.mock.calls[call][1] as AbortSignal

beforeEach(() => {
  for (const fn of [...Object.values(api), ...Object.values(datasetApi), ...Object.values(ui)]) fn.mockReset()
  api.getReport.mockResolvedValue({ id: 21, name: '月报', visibility: 'UNPUBLISHED', ownerId: 2, version: 3 })
  api.importReportTemplate.mockResolvedValue(form())
  datasetApi.listDatasets.mockResolvedValue({ items: [], page: 1, size: 20, total: 0 })
  datasetApi.getDataset.mockImplementation((id: number) => Promise.resolve({ ...fixture.datasets[0], id, kind: 'TABLE' }))
})
afterEach(() => {
  wrapper?.unmount()
  document.body.innerHTML = ''
})

it('asks with what is lost, then replaces the canvas; what is saved has no reference to the old one', async () => {
  await open()
  await upload()
  expect(canvas()).toEqual(designed())
  expect(inDialog('upload-question')?.textContent).toContain('「表样.xlsx」（3 行 × 2 列）')
  expect(lossesShown()).toEqual([
    '全部 3 个格子，连同文字、合并和样式', '2 个格子的字段绑定', '2 条来源关联', '指定的重复表头行（第 5 行），恢复为自动',
  ])
  expect(document.activeElement).toBe(inDialog('upload-confirm'))

  await clickInDialog('upload-confirm')
  expect(inDialog('upload-question')).toBeNull()
  expect(has('import-notices')).toBe(false)
  expect(ui.success).toHaveBeenCalledWith('已用表样替换画布（3 行 × 2 列），可以撤销')
  expect(has('dirty-indicator')).toBe(true)

  api.updateReport.mockImplementation((id: number, body: object) => Promise.resolve({ id, ...body, version: 4, visibility: 'UNPUBLISHED', ownerId: 2 }))
  await click('save')
  expect(api.updateReport.mock.lastCall?.[1].template).toEqual({
    templateVersion: 1, rowCount: 3, columnCount: 2, sources: SOURCES, cells: form().cells,
  })
})

it('an empty canvas is replaced without a question', async () => {
  await open(empty())
  await upload()
  expect(inDialog('upload-file')).toBeNull()
  expect(canvas()).toMatchObject({ rowCount: 3, columnCount: 2, cells: form().cells })
})

it('is one step: undo brings everything back, redo the form with its notices', async () => {
  const message = '3 个公式没有导入，格子留空'
  api.importReportTemplate.mockResolvedValue(form({ notices: [{ code: 'FORMULAS', count: 3, message }] }))
  await open()
  await upload()
  await clickInDialog('upload-confirm')
  const after = canvas()
  expect(notices()).toEqual([message])

  await click('undo')
  expect(canvas()).toEqual(designed())
  expect(has('dirty-indicator')).toBe(false)
  expect(notices()).toEqual([])
  expect(wrapper.get('[data-test="undo"]').attributes('disabled')).toBeDefined()

  await click('redo')
  expect(canvas()).toEqual(after)
  expect(notices()).toEqual([message])
})

it('shows every notice as the backend words it, also an unknown one, until closed', async () => {
  api.importReportTemplate.mockResolvedValue(form({
    notices: [
      { code: 'FORMULAS', count: 3, message: '3 个公式没有导入，格子留空' },
      { code: 'COMMENTS', message: '批注没有导入' },
      { code: 'NEW_ONE' as never, message: '<i>以后新增的</i>' },
    ],
  }))
  await open(empty())
  await upload()
  expect(notices()).toEqual(['3 个公式没有导入，格子留空', '批注没有导入', '<i>以后新增的</i>'])
  await wrapper.get('[data-test="import-notices"] .el-alert__close-btn').trigger('click')
  expect(has('import-notices')).toBe(false)
})

it('texts of the file and its name are only ever text', async () => {
  await open()
  await upload(new File(['PK'], `${HTML}.xlsx`))
  expect(inDialog('upload-question')?.textContent).toContain(HTML)
  await clickInDialog('upload-confirm')
  const cell = wrapper.get('td[data-coord="A3"]')
  expect(cell.text()).toContain(HTML)
  expect(document.body.querySelector('img, td b')).toBeNull()
})

it('cancelling the question changes nothing', async () => {
  await open()
  await upload()
  await clickInDialog('upload-cancel')
  expect(inDialog('upload-file')).toBeNull()
  expect(canvas()).toEqual(designed())
  expect(has('dirty-indicator')).toBe(false)
})

it('a wrong extension or more than 1 MB is said before anything is sent', async () => {
  await open()
  const big = new File(['PK'], '大.xlsx')
  Object.defineProperty(big, 'size', { value: MAX_IMPORT_BYTES + 1 })
  await upload(big)
  expect(inDialog('upload-error')?.textContent).toContain('图片也算在内')
  await choose(new File(['x'], '旧.xls'))
  expect(inDialog('upload-error')?.textContent).toContain('只能上传 .xlsx 文件')
  expect(api.importReportTemplate).not.toHaveBeenCalled()
})

it.each([
  [422, 'REPORT_IMPORT_INVALID', '文件含有宏，请另存为不含宏的 .xlsx 再上传'],
  [422, 'REPORT_TOO_LARGE', '合并单元格太多（最多 2000 个），请减少后再上传'],
  [503, 'IMPORT_BUSY', '正在处理的文件太多，请稍后再试'],
  [413, 'PAYLOAD_TOO_LARGE', '请求体过大'],
] as const)('%i %s: its message is shown, the canvas stays, and another file can be chosen', async (status, code, message) => {
  const details = { limit: 'TEMPLATE_CELLS', max: 2000 } as const
  api.importReportTemplate.mockRejectedValueOnce(new ApiError(status, { code, message, requestId: 'r-1', details }))
  await open()
  await upload()
  expect(inDialog('upload-error')?.querySelector('.error-notice__message')?.textContent?.trim()).toBe(message)
  expect(inDialog('upload-error')?.textContent).toContain('r-1')
  expect(canvas()).toEqual(designed())

  await choose()
  expect(inDialog('upload-error')).toBeNull()
  expect(inDialog('upload-question')).not.toBeNull()
})

it('sends one file at a time', async () => {
  const answer = pending()
  await open()
  await upload()
  expect(inDialog('upload-progress')?.textContent).toContain('表样.xlsx')
  expect(inDialog('upload-choose')?.getAttribute('aria-disabled') ?? inDialog('upload-choose')?.getAttribute('disabled')).not.toBeNull()
  await choose()
  expect(api.importReportTemplate).toHaveBeenCalledTimes(1)
  answer(form())
  await flushPromises()
  expect(inDialog('upload-question')).not.toBeNull()
})

it('closing while it is sent aborts, and the late answer is ignored', async () => {
  const answer = pending()
  await open(empty())
  await upload()
  await clickInDialog('upload-cancel')
  expect(signal().aborted).toBe(true)
  answer(form())
  await flushPromises()
  expect(canvas()).toEqual(empty())
})

it('edits made while it is sent are not overwritten without a question', async () => {
  const answer = pending()
  await open(empty())
  await upload()
  grid().vm.$emit('edit-text', { row: 2, column: 2 }, '刚写的')
  await flushPromises()
  answer(form())
  await flushPromises()
  expect(lossesShown()).toEqual(['全部 1 个格子，连同文字、合并和样式'])
  expect(canvas().cells.map((c) => c.content)).toEqual([{ type: 'TEXT', text: '刚写的' }])
})

it('another report: closes the dialog, aborts, and its canvas is not touched by the late answer', async () => {
  const answer = pending()
  await open()
  await upload()
  await router.push('/reports/22/edit')
  await flushPromises()
  expect(api.getReportTemplate).toHaveBeenLastCalledWith(22, expect.any(AbortSignal))
  expect(inDialog('upload-file')).toBeNull()
  expect(signal().aborted).toBe(true)
  answer(form())
  await flushPromises()
  expect(canvas()).toEqual(designed())
})

it('leaving the page aborts', async () => {
  pending()
  await open()
  await upload()
  await router.push('/reports')
  await flushPromises()
  expect(signal().aborted).toBe(true)
})

it('notices of one report are gone in the next', async () => {
  api.importReportTemplate.mockResolvedValue(form({ notices: [{ code: 'COMMENTS', message: '批注没有导入' }] }))
  await open(empty())
  await upload()
  expect(notices()).toHaveLength(1)
  api.updateReport.mockResolvedValue({ id: 21, name: '月报', version: 4, visibility: 'UNPUBLISHED', ownerId: 2 })
  await click('save')
  await router.push('/reports/22/edit')
  await flushPromises()
  expect(notices()).toEqual([])
})

it('a report that is too large with the form cannot be saved, and nothing is lost', async () => {
  const message = '模板超过 512 KB，请减少格子或筛选值'
  api.updateReport.mockRejectedValue(new ApiError(422, { code: 'REPORT_TOO_LARGE', message, details: { limit: 'TEMPLATE_BYTES', max: 524288 } }))
  await open(empty())
  await upload()
  const before = canvas()
  await click('save')
  expect(wrapper.get('[data-test="save-error"]').text()).toContain(message)
  expect(wrapper.get('[data-test="save-limit-detail"]').text()).toContain('512 KB')
  expect(canvas()).toEqual(before)
  expect(has('dirty-indicator')).toBe(true)
})

it('not offered for a template that is read-only', async () => {
  await open({ ...designed(), cells: [{ id: 'x', row: 1, column: 1, content: { type: 'FUTURE' } as never }] })
  expect(has('unsupported-template-notice')).toBe(true)
  expect(has('upload-template')).toBe(false)
})
