// Formulas in the report designer (#593; PRD US-96, 架构 §3.7): typing them and clicking cells into them, what is
// saved, what happens to them when the grid changes, and what the backend says about them. With the templates of
// T3, T4 and the other samples of `report-samples/`.
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { flushPromises, mount, type VueWrapper } from '@vue/test-utils'
import { createPinia, setActivePinia } from 'pinia'
import { createMemoryHistory, createRouter } from 'vue-router'
import fixture from '../../../../../docs/03-设计/report-samples/dataset-fixture.json'
import { ApiError } from '../../../api/errors'
import type { ReportFormulaContent, ReportProblem, ReportTemplate } from '../../../api/types'
import { toFormulaDisplay } from '../../../report/formula/input'
import { cellLabel, findCellById } from '../../../report/gridModel'
import { REPORT_INVALID_REASON_ADVICE } from '../../../report/problemAdvice'
import { useAuthStore } from '../../../stores/auth'
import { currentUsers } from '../../../test/fixtures/users'
import ReportEditorView from '../ReportEditorView.vue'

const api = vi.hoisted(() => ({
  getReport: vi.fn(),
  getReportTemplate: vi.fn(),
  createReport: vi.fn(),
  updateReport: vi.fn(),
  previewReport: vi.fn(),
}))
vi.mock('../../../api/endpoints/reports', () => api)
const datasetApi = vi.hoisted(() => ({ listDatasets: vi.fn(), getDataset: vi.fn(), listDatasetFieldValues: vi.fn() }))
vi.mock('../../../api/endpoints/datasets', () => datasetApi)
const uiMock = vi.hoisted(() => ({ confirm: vi.fn(), success: vi.fn(), warning: vi.fn() }))
vi.mock('element-plus', async (importOriginal) => ({
  ...(await importOriginal<typeof import('element-plus')>()),
  ElMessageBox: { confirm: uiMock.confirm },
  ElMessage: { success: uiMock.success, warning: uiMock.warning },
}))

interface Sample {
  requires?: string[]
  expect: Omit<ReportProblem, 'path' | 'message'>
  template: ReportTemplate
}
const samples = import.meta.glob<Sample>('../../../../../docs/03-设计/report-samples/{valid,invalid}/*.json', {
  eager: true,
  import: 'default',
})
/**
 * TODO(#671): conditional formats are read-only until the designer can edit them. Then drop this filter and the tests
 * in `samples with conditional formats` below, which fail as soon as it can.
 */
const hasConditions = (s: Sample) => s.requires?.includes('CONDITION') === true
const formulaSamples = (kind: 'valid' | 'invalid') =>
  Object.entries(samples)
    .filter(([path, s]) => path.includes(`/${kind}/`) && s.requires?.includes('FORMULA') && !hasConditions(s))
    .map(([path]) => path.split('/').pop()!.replace('.json', ''))
const sample = (name: string): Sample =>
  structuredClone(Object.entries(samples).find(([path]) => path.endsWith(`/${name}.json`))![1])

let wrapper: VueWrapper

async function open(template: ReportTemplate): Promise<void> {
  api.getReportTemplate.mockResolvedValue({ id: 21, name: '报表', description: null, version: 3, template })
  const pinia = createPinia()
  setActivePinia(pinia)
  Object.assign(useAuthStore(), { user: { ...currentUsers.EDITOR }, loaded: true })
  const router = createRouter({
    history: createMemoryHistory(),
    routes: [
      { path: '/', component: { template: '<i />' } },
      {
        path: '/reports/:id/edit',
        component: ReportEditorView,
        props: (route) => ({ reportId: Number(route.params.id) }),
      },
    ],
  })
  await router.push('/reports/21/edit')
  wrapper = mount({ template: '<router-view />' }, { global: { plugins: [pinia, router] }, attachTo: document.body })
  await flushPromises()
}

const td = (place: string) => wrapper.get(`td[data-coord="${place}"]`)
const cellText = (place: string) => td(place).get('[data-test="cell-text"]').text()
const input = () => wrapper.get<HTMLTextAreaElement>('textarea[data-test="formula-input"]')
const message = () => wrapper.get('[data-test="formula-message"]')
const selected = () => wrapper.get('[data-test="selected-coord"]').text()
const isDirty = () => wrapper.find('[data-test="dirty-indicator"]').exists()
const isEditing = () => wrapper.find('[data-test="formula-cancel"]').exists()

async function click(test: string): Promise<void> {
  await wrapper.get(`[data-test="${test}"]`).trigger('click')
  await flushPromises()
}
async function clickCell(place: string, options: MouseEventInit = {}): Promise<void> {
  await td(place).trigger('mousedown', { button: 0 })
  await td(place).trigger('mouseup', { button: 0 })
  await td(place).trigger('click', { detail: 1, ...options })
  await flushPromises()
}
async function setKind(kind: string): Promise<void> {
  const selects = wrapper.findAllComponents({ name: 'ElSelect' })
  selects.find((s) => s.attributes('data-test') === 'cell-kind-select')!.vm.$emit('update:modelValue', kind)
  await flushPromises()
}
async function edit(place: string): Promise<void> {
  await clickCell(place)
  input().element.focus()
  await flushPromises()
}
async function type(text: string): Promise<void> {
  await input().setValue(text)
  await flushPromises()
}
async function key(name: string, options: Record<string, unknown> = {}): Promise<void> {
  await input().trigger('keydown', { key: name, ...options })
  await flushPromises()
}
async function saved(): Promise<ReportTemplate> {
  await click('save')
  return api.updateReport.mock.calls.at(-1)![1].template
}
const formulaIn = (template: ReportTemplate, id: string) =>
  (findCellById(template, id)?.content as ReportFormulaContent).expression
const inOrder = (t: ReportTemplate) => ({ ...t, cells: [...t.cells].sort((a, b) => a.row - b.row || a.column - b.column) })

beforeEach(() => {
  for (const fn of [...Object.values(api), ...Object.values(datasetApi), ...Object.values(uiMock)]) fn.mockReset()
  const report = { id: 21, name: '报表', visibility: 'UNPUBLISHED', ownerId: 2, version: 4 }
  api.getReport.mockResolvedValue(report)
  api.updateReport.mockResolvedValue(report)
  datasetApi.listDatasets.mockResolvedValue({ items: [], page: 1, size: 20, total: 0 })
  datasetApi.getDataset.mockImplementation((id: number) => {
    const found = (fixture.datasets as unknown as Array<{ id: number }>).find((d) => d.id === id)
    return Promise.resolve({ name: `数据集 ${id}`, ...found })
  })
  uiMock.confirm.mockResolvedValue('confirm')
})

afterEach(() => {
  wrapper?.unmount()
  document.body.innerHTML = ''
})

describe('the samples with formulas', () => {
  it.each(formulaSamples('valid'))('opens %s for editing and saves an unrelated edit without changing it', async (name) => {
    const { template } = sample(name)
    await open(template)
    expect(wrapper.find('[data-test="unsupported-template-notice"]').exists()).toBe(false)
    expect(isDirty()).toBe(false)
    await wrapper.get('input[data-test="report-name-input"]').setValue('改名')
    expect(await saved()).toEqual(inOrder(template))
  })

  it.each(['t3-multi-source', 't4-monthly-page'])('%s: its formulas can be entered', async (name) => {
    const { template } = sample(name)
    const formulas = template.cells.filter((c) => c.content.type === 'FORMULA')
    await open({ ...template, cells: template.cells.filter((c) => c.content.type !== 'FORMULA') })
    for (const cell of formulas) {
      await clickCell(cellLabel(cell.row, cell.column))
      await setKind('FORMULA')
      await type(`=${toFormulaDisplay(template, (cell.content as ReportFormulaContent).expression).toLowerCase()}`)
      await key('Enter')
    }
    const content = (t: ReportTemplate) => inOrder(t).cells.map(({ row, column, content }) => ({ row, column, content }))
    expect(content(await saved())).toEqual(content(template))
    expect(cellText(name === 't3-multi-source' ? 'E3' : 'C3')).toBe(
      name === 't3-multi-source' ? '=C3 / D3 - 1' : '=B3 / PREV_PERIOD(B3) - 1',
    )
  })

  it.each(formulaSamples('invalid'))('%s: names the problem, says what to do and goes to the cell', async (name) => {
    const { template, expect: problem } = sample(name)
    await open(template)
    api.updateReport.mockRejectedValue(
      new ApiError(422, {
        code: 'REPORT_INVALID',
        message: '报表模板有错误',
        details: { problems: [{ path: 'cells[0]', message: '后端的说明', ...problem }] },
      }),
    )
    await wrapper.get('input[data-test="report-name-input"]').setValue('改名')
    await click('save')
    const item = wrapper.get('[data-test="save-problem-item"]')
    const advice = REPORT_INVALID_REASON_ADVICE[problem.reason as keyof typeof REPORT_INVALID_REASON_ADVICE]
    expect(item.text()).toContain(advice.label)
    expect(item.text()).toContain('后端的说明')
    expect(item.get('[data-test="save-problem-advice"]').text()).not.toBe('')
    for (const [id, test] of [
      [problem.relatedCellId, 'problem-locate-related'],
      [problem.cellId, 'problem-locate'],
    ] as const) {
      const cell = id && findCellById(template, id)
      if (!cell) continue
      await click(test)
      expect(selected().split(':')[0]).toBe(cellLabel(cell.row, cell.column))
    }
  })
})

describe('samples with conditional formats: read-only until #671', () => {
  const names = Object.entries(samples)
    .filter(([path, s]) => path.includes('/valid/') && hasConditions(s))
    .map(([path]) => path.split('/').pop()!.replace('.json', ''))

  it('there are some', () => {
    expect(names).toContain('condition-formula')
  })

  it.each(names)('%s: says why, and nothing can be changed or saved', async (name) => {
    const { template } = sample(name)
    const cell = template.cells.find((c) => c.conditions)!
    await open(template)
    const notice = wrapper.get('[data-test="unsupported-template-notice"]')
    expect(notice.text()).toContain('只读模式')
    expect(notice.text()).toContain('未识别字段：conditions')
    expect(wrapper.get('[data-test="save"]').attributes('disabled')).toBeDefined()
    expect(wrapper.get('input[data-test="report-name-input"]').attributes('disabled')).toBeDefined()

    const place = cellLabel(cell.row, cell.column)
    const before = cellText(place)
    await clickCell(place)
    await wrapper.get('[data-test="grid-table-container"]').trigger('keydown', { key: 'Delete' })
    await click('save')
    expect(cellText(place)).toBe(before)
    expect(isDirty()).toBe(false)
    expect(api.updateReport).not.toHaveBeenCalled()
    expect(api.createReport).not.toHaveBeenCalled()
  })
})

describe('typing a formula', () => {
  beforeEach(() => open(sample('t3-multi-source').template))

  it('Enter stores it, with the IDs of the cells, and the focus goes back to the grid', async () => {
    await edit('E3')
    expect(input().element.value).toBe('C3 / D3 - 1')
    expect(isEditing()).toBe(true)
    await type('= round(c3 / d3, 2) ')
    expect(isDirty()).toBe(true)
    await key('Enter')
    expect(isEditing()).toBe(false)
    expect(input().element.value).toBe('ROUND(C3 / D3, 2)')
    expect(cellText('E3')).toBe('=ROUND(C3 / D3, 2)')
    expect(document.activeElement).toBe(wrapper.get('[data-test="grid-table-container"]').element)
    expect(formulaIn(await saved(), 'c-e3')).toBe('ROUND({c-c3} / {c-d3}, 2)')
  })

  it('Esc leaves it as it was', async () => {
    await edit('E3')
    await type('C3 +')
    await key('Escape')
    expect(isEditing()).toBe(false)
    expect(input().element.value).toBe('C3 / D3 - 1')
    expect(isDirty()).toBe(false)
  })

  it('Enter does not store it with Shift, nor while an input method is in use', async () => {
    await edit('E3')
    await type('C3')
    await key('Enter', { shiftKey: true })
    await key('Enter', { isComposing: true })
    expect(isEditing()).toBe(true)
    await key('Enter')
    expect(isEditing()).toBe(false)
  })

  it('starts from the grid with Enter or a double click', async () => {
    await clickCell('E3')
    expect(isEditing()).toBe(false)
    await wrapper.get('[data-test="grid-table-container"]').trigger('keydown', { key: 'Enter' })
    await flushPromises()
    expect(isEditing()).toBe(true)
    expect(document.activeElement).toBe(input().element)
    await key('Escape')
    await td('F3').trigger('dblclick')
    await flushPromises()
    expect(selected()).toBe('F3')
    expect(isEditing()).toBe(true)
  })

  it('the message below the input is there while it is being edited only, whatever it says: the grid must not move', async () => {
    await clickCell('E3')
    const shown = () => wrapper.find('[data-test="formula-message"]').exists()
    // Without this class the input is one line high and hides the other lines of the formula.
    const isHigh = () => wrapper.get('[data-test="formula-editor"]').classes().includes('formula-input--editing')
    expect([shown(), isHigh()]).toEqual([false, false])
    await edit('E3')
    expect(isHigh()).toBe(true)
    expect(message().text()).toContain('Enter 确认')
    await type('C3 + ?')
    expect(shown()).toBe(true)
    await key('Escape')
    expect([shown(), isHigh()]).toEqual([false, false])
  })

  it('says what is wrong while typing, and goes there', async () => {
    await edit('E3')
    await type('C3 /')
    expect(message().text()).toContain('公式在第 4 个字符后面没有写完')
    expect(message().classes()).not.toContain('formula-input__message--error')
    expect(input().attributes('aria-invalid')).toBe('false')
    await type('C3 / 😀 + C9')
    expect(input().attributes('aria-invalid')).toBe('true')
    expect(message().text()).toContain('公式第 6 个字符有误')
    expect(message().classes()).toContain('formula-input__message--error')
    await click('formula-go-to-problem')
    expect([input().element.selectionStart, input().element.selectionEnd]).toEqual([5, 7])
    await type('C3 / A9')
    expect(message().text()).toContain('公式第 6 个字符有误：表格里没有 A9')
    await click('formula-go-to-problem')
    expect([input().element.selectionStart, input().element.selectionEnd]).toEqual([5, 7])
  })

  it('leaves types, directions and sums to the backend', async () => {
    await edit('E3')
    await type('SUM(G3) + "x" + RUNNING(A1) + E3')
    expect(message().classes()).not.toContain('formula-input__message--error')
    await key('Enter')
    expect(formulaIn(await saved(), 'c-e3')).toBe('SUM({c-g3}) + "x" + RUNNING({c-a1}) + {c-e3}')
  })

  it('one that cannot be read holds everything else up until it is corrected or cancelled', async () => {
    await edit('E3')
    await type('C3 / (')
    for (const test of ['delete-row', 'insert-col-left', 'clear-cell', 'add-source-btn', 'formula-finish']) {
      expect(wrapper.get(`[data-test="${test}"]`).attributes('disabled'), test).toBeDefined()
    }
    await key('Enter')
    await click('save')
    await click('preview')
    expect(uiMock.warning.mock.calls).toEqual(Array(3).fill(['E3 的公式还没有写对，请先改好，或按 Esc 取消修改']))
    expect(api.updateReport).not.toHaveBeenCalled()
    expect(api.previewReport).not.toHaveBeenCalled()
    expect(selected()).toBe('E3')
    expect(input().element.value).toBe('C3 / (')
    expect(isDirty()).toBe(true)
  })

  it('a finished one is stored before anything else is done: saving, another change, leaving the input', async () => {
    await edit('E3')
    await type('C3')
    expect(formulaIn(await saved(), 'c-e3')).toBe('{c-c3}')

    await edit('E3')
    await type('D3')
    await click('insert-row-above')
    expect(cellText('E4')).toBe('=D4')

    await edit('F4')
    await type('C4')
    input().element.blur()
    await flushPromises()
    expect(isEditing()).toBe(false)
    expect(cellText('F4')).toBe('=C4')
  })

  it('Escape on the grid cancels a blocked formula draft and leaves its cell selected (#604)', async () => {
    await edit('E3')
    await type('C3 / ')
    await key('z', { ctrlKey: true })
    expect(input().element.value).toBe('C3 / ')
    const table = wrapper.get<HTMLElement>('[data-test="grid-table-container"]')
    table.element.focus()
    await table.trigger('keydown', { key: 'Escape' })
    await flushPromises()
    expect(isEditing()).toBe(false)
    expect(selected()).toBe('E3')
    expect(input().element.value).toBe('C3 / D3 - 1')
    expect(isDirty()).toBe(false)
    expect(document.activeElement).toBe(table.element)
  })

  it('scrolling the grid does not end it', async () => {
    await edit('E3')
    await type('C3 / ')
    wrapper.get<HTMLElement>('[data-test="grid-table-container"]').element.focus()
    await flushPromises()
    expect(isEditing()).toBe(true)
    await clickCell('G3')
    expect(input().element.value).toBe('C3 / G3')
    expect(document.activeElement).toBe(input().element)
  })

  it.each([
    ['Backspace', {}],
    ['Delete', {}],
    ['ArrowUp', {}],
    ['ArrowRight', { shiftKey: true }],
  ])('the keys of the grid do nothing to its cells meanwhile: %s %o', async (name, options) => {
    const table = wrapper.get<HTMLElement>('[data-test="grid-table-container"]')
    await edit('E3')
    await type('C3 * 2')
    table.element.focus()
    const event = new KeyboardEvent('keydown', { key: name, ...options, bubbles: true, cancelable: true })
    table.element.dispatchEvent(event)
    await flushPromises()
    expect(event.defaultPrevented).toBe(false) // the arrow keys scroll
    expect(selected()).toBe('E3')
    expect(input().element.value).toBe('C3 * 2')
    expect(cellText('E3')).toBe('=C3 / D3 - 1')

    await table.trigger('keydown', { key: 'Enter' })
    await flushPromises()
    expect(document.activeElement).toBe(input().element)
    expect(input().element.value).toBe('C3 * 2')
  })

  it.each(['[data-row-header="4"]', '[data-col-header="C"]', '.report-design-grid__corner'])(
    'the headers do nothing meanwhile, and do not take the focus: %s',
    async (header) => {
      const press = async () => {
        const event = new MouseEvent('mousedown', { bubbles: true, cancelable: true, button: 0 })
        wrapper.get(header).element.dispatchEvent(event)
        await wrapper.get(header).trigger('mouseup')
        await wrapper.get(header).trigger('click')
        await flushPromises()
        return event.defaultPrevented
      }
      await edit('E3')
      await type('C3 * 2')
      expect(await press()).toBe(true)
      expect(selected()).toBe('E3')
      expect(isEditing()).toBe(true)
      expect(input().element.value).toBe('C3 * 2')
      await key('Escape')
      expect(await press()).toBe(false)
      expect(selected()).toBe({ '[data-row-header="4"]': 'E4', '[data-col-header="C"]': 'C3' }[header] ?? 'E3')
    },
  )

  it('leaving it by clicking a button ends it after the click: until then nothing moves', async () => {
    const button = wrapper.get<HTMLElement>('[data-test="add-source-btn"]')
    await edit('E3')
    await type('C3')
    await button.trigger('mousedown')
    button.element.focus()
    await flushPromises()
    expect(isEditing()).toBe(true)
    let duringClick: boolean | undefined
    button.element.addEventListener('click', () => (duringClick = isEditing()), { capture: true, once: true })
    await button.trigger('mouseup')
    await button.trigger('click')
    expect(duringClick).toBe(true)
    await vi.waitFor(() => expect(isEditing()).toBe(false))
    expect(cellText('E3')).toBe('=C3')
  })

  it('a formula started by that click goes on', async () => {
    const button = wrapper.get<HTMLElement>('[data-test="add-source-btn"]')
    await edit('E3')
    await type('C3')
    await button.trigger('mousedown')
    button.element.focus()
    await button.trigger('mouseup')
    input().element.focus()
    await new Promise((resolve) => setTimeout(resolve, 5))
    await flushPromises()
    expect(isEditing()).toBe(true)
  })

  it('switching to another window does not end it', async () => {
    await edit('E3')
    await type('C3')
    // The input stays the active element of the page.
    input().element.dispatchEvent(new FocusEvent('focusout', { bubbles: true }))
    await flushPromises()
    expect(document.activeElement).toBe(input().element)
    expect(isEditing()).toBe(true)
  })

  it('is stored before going to the cell of a problem', async () => {
    api.updateReport.mockRejectedValueOnce(
      new ApiError(422, {
        code: 'REPORT_INVALID',
        message: '报表模板有错误',
        details: { problems: [{ path: 'cells[0]', message: '说明', reason: 'ONLY_ONE_COPY', cellId: 'c-c3' }] },
      }),
    )
    await wrapper.get('input[data-test="report-name-input"]').setValue('改名')
    await click('save')
    await edit('E3')
    await type('C3 * 2')
    await click('problem-locate')
    expect(selected()).toBe('C3')
    expect(cellText('E3')).toBe('=C3 * 2')
  })

  it('leaving the grid after that does, and so does the Tab key, which goes to the grid', async () => {
    const table = wrapper.get<HTMLElement>('[data-test="grid-table-container"]').element
    await edit('E3')
    await type('C3')
    table.focus()
    await flushPromises()
    expect(isEditing()).toBe(true)
    wrapper.get<HTMLElement>('[data-test="add-source-btn"]').element.focus()
    await flushPromises()
    expect(isEditing()).toBe(false)
    expect(cellText('E3')).toBe('=C3')

    await edit('E3')
    await type('D3')
    await key('Tab')
    expect(isEditing()).toBe(false)
    expect(cellText('E3')).toBe('=D3')
  })

  it('a new formula cell can be typed into at once; an empty one is left to the backend', async () => {
    await clickCell('F4')
    await setKind('FORMULA')
    expect(document.activeElement).toBe(input().element)
    expect(isEditing()).toBe(true)
    await key('Escape')
    expect(cellText('F4')).toBe('（空公式）')
    expect(wrapper.get('[data-test="formula-problem"]').text()).toContain('公式是空的')
    const cell = (await saved()).cells.find((c) => c.row === 4 && c.column === 6)
    expect(cell?.content).toEqual({ type: 'FORMULA', expression: '' })
  })
})

describe('clicking cells into a formula', () => {
  beforeEach(() => open(sample('t3-multi-source').template))
  const caret = () => [input().element.selectionStart, input().element.selectionEnd]

  it('inserts the place at the caret and leaves the selection where it is', async () => {
    await edit('E3')
    await type('SUM() - 1')
    input().element.setSelectionRange(4, 4)
    await clickCell('C3')
    expect(input().element.value).toBe('SUM(C3) - 1')
    expect(caret()).toEqual([6, 6])
    expect(selected()).toBe('E3')
    expect(document.activeElement).toBe(input().element)

    input().element.setSelectionRange(0, 7)
    await clickCell('G4')
    expect(input().element.value).toBe('G4 - 1')
    expect(caret()).toEqual([2, 2])
    await key('Enter')
    expect(formulaIn(await saved(), 'c-e3')).toBe('{c-g4} - 1')
  })

  it('another cell right after one was clicked takes its place; the second click of a double click does nothing', async () => {
    await edit('E3')
    await type('')
    await clickCell('C3')
    await clickCell('D3')
    await clickCell('G3', { detail: 2 }) // where the pointer is once the grid has moved
    expect(input().element.value).toBe('D3')
    await type('D3 + ')
    await clickCell('C3')
    expect(input().element.value).toBe('D3 + C3')
    await type('D3 + C3 ')
    await type('D3 + C3')
    await clickCell('G3')
    expect(input().element.value).toBe('D3 + C3G3')
  })

  it.each([
    ['Enter', 'D3G3'],
    ['Escape', 'C3G3 / D3 - 1'],
  ])('but not one from before the formula was finished or cancelled: %s', async (end, expected) => {
    await edit('E3')
    await type('')
    await clickCell('D3')
    await key(end)
    await wrapper.get('[data-test="grid-table-container"]').trigger('keydown', { key: 'Enter' })
    await flushPromises()
    input().element.setSelectionRange(2, 2)
    await clickCell('G3')
    expect(input().element.value).toBe(expected)
  })

  it('at the caret, also when the API was given other line breaks', async () => {
    wrapper.unmount()
    const { template } = sample('t3-multi-source')
    const expression = '{c-c3} /\r\n{c-d3}\r\n - 1'
    findCellById(template, 'c-e3')!.content = { type: 'FORMULA', expression }
    await open(template)
    await edit('E3')
    expect(isDirty()).toBe(false)
    const at = input().element.value.indexOf(' - 1')
    input().element.setSelectionRange(at, at)
    await clickCell('G3')
    expect(input().element.value).toBe('C3 /\nD3\nG3 - 1')
    await key('Escape')
    expect(isDirty()).toBe(false)
    await wrapper.get('input[data-test="report-name-input"]').setValue('改名')
    expect(formulaIn(await saved(), 'c-e3')).toBe(expression)
  })

  it('does not take the focus from the input, which would end the formula', async () => {
    await edit('E3')
    const event = new MouseEvent('mousedown', { bubbles: true, cancelable: true, button: 0 })
    td('C3').element.dispatchEvent(event)
    expect(event.defaultPrevented).toBe(true)
    await key('Escape')
    const other = new MouseEvent('mousedown', { bubbles: true, cancelable: true, button: 0 })
    td('C3').element.dispatchEvent(other)
    expect(other.defaultPrevented).toBe(false)
  })

  it('an empty cell is not inserted, a merged one by its top left corner', async () => {
    await edit('E3')
    await type('')
    await clickCell('F4')
    expect(uiMock.warning).toHaveBeenCalledWith('F4 是空格子，不能引用')
    expect(input().element.value).toBe('')
    await key('Escape')

    await clickCell('C4')
    await td('C3').trigger('click', { shiftKey: true })
    await click('merge-cells')
    await edit('E3')
    await type('')
    await clickCell('C3')
    expect(input().element.value).toBe('C3')
    await type('c4')
    await key('Enter')
    expect(input().element.value).toBe('C3')
    expect(formulaIn(await saved(), 'c-e3')).toBe('{c-c3}')
  })

  it('selects as usual when no formula is being edited', async () => {
    await clickCell('E3')
    await clickCell('C3')
    expect(selected()).toBe('C3')
  })
})

describe('when the grid changes', () => {
  it('formulas show the new places, and refer to the same cells', async () => {
    const { template } = sample('t3-multi-source')
    await open(template)
    await clickCell('A1')
    await click('insert-row-above')
    await clickCell('B1')
    await click('insert-col-left')
    expect(cellText('F4')).toBe('=D4 / E4 - 1')
    await clickCell('F4')
    expect(input().element.value).toBe('D4 / E4 - 1')
    const result = await saved()
    for (const id of ['c-e3', 'c-f3', 'c-e4']) expect(formulaIn(result, id)).toBe(formulaIn(template, id))
    expect(uiMock.confirm).not.toHaveBeenCalled()
  })

  it.each([
    ['clearing it', async () => click('clear-cell')],
    ['deleting its column', async () => click('delete-col')],
    ['turning it into a text', async () => setKind('TEXT')],
    ['emptying it', async () => setKind('EMPTY')],
  ])('asks before formulas lose a cell: %s', async (_, change) => {
    await open(sample('t3-multi-source').template)
    await clickCell('D3')
    uiMock.confirm.mockRejectedValueOnce('cancel')
    await change()
    const [question] = uiMock.confirm.mock.calls[0]
    expect(question).toMatch(/^这样改会同时让 [12] 个公式（E3.*）对 D3.* 的引用失效。确定继续吗？$/)
    expect(isDirty()).toBe(false)
    await change()
    expect(uiMock.confirm).toHaveBeenCalledTimes(2)
    expect(isDirty()).toBe(true)
  })

  it('a removed cell shows as #REF!, its ID stays in the formula and is not given to a new cell', async () => {
    const { template } = sample('t3-multi-source')
    findCellById(template, 'c-d3')!.id = 'c-1'
    findCellById(template, 'c-e3')!.content = { type: 'FORMULA', expression: '{c-c3} / {c-1} - 1' }
    await open(template)
    await clickCell('D3')
    await click('clear-cell')
    expect(cellText('E3')).toBe('=C3 / #REF! - 1')
    await wrapper.get('input[data-test="text-editor-input"]').setValue('新格子')
    await flushPromises()
    expect(cellText('E3')).toBe('=C3 / #REF! - 1')

    await clickCell('E3')
    expect(wrapper.get('[data-test="formula-problem"]').text()).toContain('引用的格子已经删除')
    await edit('E3')
    expect(input().element.value).toBe('C3 / {c-1} - 1')
    expect(message().text()).toContain('公式第 6 个字符有误：引用的格子已经删除')
    await type('C3 / {c-1} - 2')
    await key('Enter')
    expect(formulaIn(await saved(), 'c-e3')).toBe('{c-c3} / {c-1} - 2')
  })

  it('asks once for links and formulas together', async () => {
    const withBoth = () => {
      const { template } = sample('t3-multi-source')
      findCellById(template, 'c-e4')!.content = { type: 'FORMULA', expression: 'COUNT({c-a3}) + {c-c3}' }
      return template
    }
    const both = '删掉「本月」、「上月」对上 A3 的关联，并让 1 个公式（E4）对 A3 的引用失效'
    await open(withBoth())
    await clickCell('A3')
    await click('clear-cell')
    expect(uiMock.confirm).toHaveBeenCalledOnce()
    expect(uiMock.confirm.mock.calls[0][0]).toBe(`这样改会同时${both}。确定继续吗？`)
    expect((await saved()).sources.some((s) => s.links)).toBe(false)
    wrapper.unmount()

    for (const [test, start] of [
      ['clear-cell', '将清空 A3:B3 里 A3、B3 的内容，并'],
      ['merge-cells', '合并 A2:A3 只保留左上角 A2 的内容，将清空 A3，并'],
    ]) {
      uiMock.confirm.mockClear()
      await open(withBoth())
      await clickCell('A3')
      await td(test === 'clear-cell' ? 'B3' : 'A2').trigger('click', { shiftKey: true })
      await click(test)
      expect(uiMock.confirm).toHaveBeenCalledOnce()
      expect(uiMock.confirm.mock.calls[0][0]).toContain(`${start}${both}。`)
      expect((await saved()).sources.some((s) => s.links)).toBe(false)
      wrapper.unmount()
    }
  })

  it('names the formulas in the question before a source gets another dataset', async () => {
    datasetApi.listDatasets.mockResolvedValue({ items: fixture.datasets, page: 1, size: 20, total: 2 })
    await open(sample('t4-monthly-page').template)
    const selects = wrapper.findAllComponents({ name: 'ElSelect' })
    const select = selects.find((s) => s.attributes('data-test') === 'source-dataset-select')!
    const other = (fixture.datasets as unknown as Array<{ id: number }>).find((d) => d.id !== select.props('modelValue'))!
    select.vm.$emit('update:modelValue', other.id)
    select.vm.$emit('change', other.id)
    await flushPromises()
    expect(uiMock.confirm).toHaveBeenCalledOnce()
    expect(uiMock.confirm.mock.calls[0][0]).toContain('让 3 个公式（C3、D3、H3）对 B1、B3、G3 的引用失效')
  })

  it('names the formulas in the question before a source goes', async () => {
    await open(sample('t4-monthly-page').template)
    await click('remove-source-btn')
    expect(uiMock.confirm).toHaveBeenCalledOnce()
    expect(uiMock.confirm.mock.calls[0][0]).toContain('这样会让 3 个公式（C3、D3、H3）对 B1、B3、G3 的引用失效。确定删除吗？')
    expect(cellText('D3')).toBe('=RUNNING(#REF!)')
  })

  it('that question knows the formula being edited, too', async () => {
    await open(sample('t4-monthly-page').template)
    await edit('D3')
    await type('1')
    await click('remove-source-btn')
    expect(uiMock.confirm.mock.calls[0][0]).toContain('让 2 个公式（C3、H3）')
    expect(cellText('D3')).toBe('=1')
  })
})

describe('a formula cell in the panel', () => {
  it('has a number format, both parents, no source, and says what can be written', async () => {
    await open(sample('t3-multi-source').template)
    await clickCell('E3')
    expect(wrapper.find('[data-test="binding-config"]').exists()).toBe(false)
    expect(wrapper.get('[data-test="formula-config"]').text()).toContain('PREV_PERIOD')
    expect(wrapper.get('[data-test="cell-style-editor"]').text()).toContain('数字格式')
    expect(wrapper.get('[data-test="inspector-parent"]').text()).toBe('默认（自动 → A3）')
    expect(wrapper.get('[data-test="inspector-content"]').text()).toBe('=C3 / D3 - 1')
  })

  it('cannot be edited in a report that is read-only', async () => {
    await open({ ...sample('t3-multi-source').template, conditionalFormats: [] } as ReportTemplate)
    await clickCell('E3')
    expect(input().element.value).toBe('C3 / D3 - 1')
    expect(input().element.disabled).toBe(true)
    await td('E3').trigger('dblclick')
    await flushPromises()
    expect(isEditing()).toBe(false)
  })
})
