// Conditional formats in the report designer (#671; PRD US-96, 架构 §2.15.15): editing them for one cell and for several,
// what does not fit any more, what cannot be saved, and going to the one the backend refuses.
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { flushPromises, mount, type VueWrapper } from '@vue/test-utils'
import { createPinia, setActivePinia } from 'pinia'
import { createMemoryHistory, createRouter } from 'vue-router'
import fixture from '../../../../../docs/03-设计/report-samples/dataset-fixture.json'
import { ApiError } from '../../../api/errors'
import type { ReportCondition, ReportProblem, ReportTemplate } from '../../../api/types'
import { useAuthStore } from '../../../stores/auth'
import { currentUsers } from '../../../test/fixtures/users'
import ReportEditorView from '../ReportEditorView.vue'

const api = vi.hoisted(() => ({
  getReport: vi.fn(), getReportTemplate: vi.fn(), createReport: vi.fn(), updateReport: vi.fn(), previewReport: vi.fn(),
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

const samples = import.meta.glob<{ template: ReportTemplate; expect: Omit<ReportProblem, 'message'> }>(
  '../../../../../docs/03-设计/report-samples/{valid,invalid}/condition-*.json',
  { eager: true, import: 'default' },
)
const sample = (name: string) =>
  structuredClone(Object.entries(samples).find(([path]) => path.endsWith(`/${name}.json`))![1])

const red = { color: '#C00000' }
const below: ReportCondition = { operator: 'LT', values: [0], style: red }
const high: ReportCondition = { operator: 'GTE', values: [100], style: { bold: true } }
const soldOut: ReportCondition = { operator: 'EQ', values: ['缺货'], style: { backgroundColor: '#FFEB9C' } }

/** A1 text; A2 text group; B2, C2 sums, D2 a share, E2 a date, F2 empty. */
function template(conditions: Record<string, ReportCondition[]> = {}): ReportTemplate {
  const sum = { type: 'AGGREGATE', sourceId: 's1', fieldId: 110, aggregation: 'SUM' } as const
  const cells: ReportTemplate['cells'] = [
    { id: 'a1', row: 1, column: 1, content: { type: 'TEXT', text: '标题' } },
    { id: 'a2', row: 2, column: 1, expand: 'DOWN', leftParent: { mode: 'AUTO' }, content: { type: 'GROUP', sourceId: 's1', fieldId: 105, direction: 'ASC' } },
    { id: 'b2', row: 2, column: 2, leftParent: { mode: 'AUTO' }, content: sum },
    { id: 'c2', row: 2, column: 3, leftParent: { mode: 'AUTO' }, content: sum },
    { id: 'd2', row: 2, column: 4, leftParent: { mode: 'AUTO' }, style: { numberFormat: { type: 'PERCENT' } }, content: { type: 'FORMULA', expression: '{b2} / {c2}' } },
    { id: 'e2', row: 2, column: 5, leftParent: { mode: 'AUTO' }, content: { type: 'AGGREGATE', sourceId: 's1', fieldId: 102, aggregation: 'MAX' } },
  ]
  return {
    templateVersion: 1, rowCount: 3, columnCount: 6,
    sources: [{ id: 's1', name: '订单', datasetId: 1, filters: [] }],
    cells: cells.map((c) => (conditions[c.id] ? { ...c, conditions: conditions[c.id] } : c)),
  }
}

let wrapper: VueWrapper
async function open(opened: ReportTemplate): Promise<void> {
  api.getReportTemplate.mockResolvedValue({ id: 21, name: '报表', description: null, version: 3, template: opened })
  const pinia = createPinia()
  setActivePinia(pinia)
  Object.assign(useAuthStore(), { user: { ...currentUsers.EDITOR }, loaded: true })
  const router = createRouter({
    history: createMemoryHistory(),
    routes: [
      { path: '/', component: { template: '<i />' } },
      { path: '/reports/:id/edit', component: ReportEditorView, props: (route) => ({ reportId: Number(route.params.id) }) },
    ],
  })
  await router.push('/reports/21/edit')
  wrapper = mount({ template: '<router-view />' }, { global: { plugins: [pinia, router] }, attachTo: document.body })
  await flushPromises()
}

const get = (test: string) => wrapper.get(`[data-test="${test}"]`)
const all = (test: string) => wrapper.findAll(`[data-test="${test}"]`)
const has = (test: string) => wrapper.find(`[data-test="${test}"]`).exists()
const td = (place: string) => wrapper.get(`td[data-coord="${place}"]`)
const badge = (place: string) => {
  const found = td(place).find('[data-test="cell-condition-badge"]')
  return found.exists() ? found.text() : null
}
const rows = () => all('condition-row')
async function click(test: string, index = 0): Promise<void> {
  await all(test)[index].trigger('click')
  await flushPromises()
}
async function select(from: string, to?: string): Promise<void> {
  await td(from).trigger('click')
  if (to) await td(to).trigger('click', { shiftKey: true })
  await flushPromises()
}
async function pickType(type: string): Promise<void> {
  await get(`condition-type-${type}`).get('input').setValue(true)
  await flushPromises()
}
const value = (index = 0) => {
  const el = all('condition-value')[index]
  return el.element.tagName === 'INPUT' ? el : el.get('input')
}
const shown = (index = 0) => (value(index).element as HTMLInputElement).value
async function type(text: string, index = 0): Promise<void> {
  await value(index).setValue(text)
  await flushPromises()
}
async function choose(choice: string, index = 0): Promise<void> {
  const selects = wrapper.findAllComponents({ name: 'ElSelect' }).filter((s) => s.attributes('data-test') === 'condition-operator')
  selects[index].vm.$emit('update:modelValue', choice)
  await flushPromises()
}
async function setColor(test: string, color: string, index = 0): Promise<void> {
  await all(test)[index].get('input').setValue(color)
  await flushPromises()
}
async function saved(): Promise<Record<string, ReportCondition[] | undefined>> {
  await click('save')
  const sent = api.updateReport.mock.calls.at(-1)![1].template as ReportTemplate
  return Object.fromEntries(sent.cells.filter((c) => c.conditions).map((c) => [c.id, c.conditions]))
}
const isDirty = () => has('dirty-indicator')
function refuse(problem: Omit<ReportProblem, 'message'>, message = '后端的说明') {
  return new ApiError(422, { code: 'REPORT_INVALID', message: '有错误', details: { problems: [{ ...problem, message }] } })
}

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

describe('one cell', () => {
  it('adds, changes, orders and removes conditions, and saves them as they are', async () => {
    await open(template())
    await select('B2')
    await click('condition-add')
    await type('-1.5')
    await click('condition-add')
    await choose('number:BETWEEN', 1)
    await type('0', 1)
    await type('10', 2)
    await setColor('condition-color', '', 1)
    await setColor('condition-background', '#ffeb9c', 1)
    await all('condition-bold')[1].get('input').setValue(true)
    expect(badge('B2')).toBe('条件 2')
    const between = { operator: 'BETWEEN', values: [0, 10], style: { backgroundColor: '#FFEB9C', bold: true } }
    const first = { operator: 'LT', values: [-1.5], style: red }
    expect(await saved()).toEqual({ b2: [first, between] })

    await click('condition-down')
    expect((await saved()).b2).toEqual([between, first])
    await choose('empty:IS_EMPTY', 0)
    expect((await saved()).b2![0]).toEqual({ operator: 'IS_EMPTY', style: between.style })
    await click('condition-remove')
    expect((await saved()).b2).toEqual([first])
    await click('condition-remove')
    expect(await saved()).toEqual({})
    expect(badge('B2')).toBeNull()
  })

  it('offers what the type of the cell allows, both kinds for a formula', async () => {
    await open(template({ a1: [soldOut], b2: [below], d2: [below] }))
    const options = async (place: string) => {
      await select(place)
      return wrapper.findAllComponents({ name: 'ElOption' })
        .map((o) => o.props('value') as string).filter((v) => /^(number|text|empty):/.test(v))
    }
    const number = ['GT', 'GTE', 'LT', 'LTE', 'EQ', 'NE', 'BETWEEN'].map((o) => `number:${o}`)
    const text = ['EQ', 'NE', 'CONTAINS', 'NOT_CONTAINS'].map((o) => `text:${o}`)
    const empty = ['IS_EMPTY', 'IS_NOT_EMPTY'].map((o) => `empty:${o}`)
    expect(await options('A1')).toEqual([...text, ...empty])
    expect(await options('B2')).toEqual([...number, ...empty])
    expect(await options('D2')).toEqual([...number, ...text, ...empty])
  })

  it('at most 5', async () => {
    await open(template({ b2: Array(4).fill(below) }))
    await select('B2')
    await click('condition-add')
    expect(rows()).toHaveLength(5)
    expect(get('condition-add').attributes('disabled')).toBeDefined()
  })

  it.each([
    ['E2', '日期格不能设条件格式'],
    ['F2', '空白格不能设条件格式'],
  ])('%s cannot have any: %s', async (place, reason) => {
    await open(template())
    await select(place)
    expect(get('condition-reason').text()).toContain(reason)
    expect(has('condition-add')).toBe(false)
  })

  it('says that percentages are compared as decimals', async () => {
    await open(template())
    await select('D2')
    expect(get('condition-editor').text()).toContain('按原始小数比较：10% 请填 0.1')
    await select('B2')
    expect(get('condition-editor').text()).not.toContain('10%')
    expect(get('condition-editor').text()).toContain('按实际的值比较，不按显示的样子')
  })
})

describe('several cells', () => {
  it('cells with the same ones are changed together, the selection stays', async () => {
    await open(template({ b2: [below], c2: [below] }))
    await select('B2', 'C2')
    expect(get('condition-targets').text()).toBe('同时改 2 格：B2、C2')
    await type('5')
    await click('condition-add')
    await type('9', 1)
    expect(get('selected-coord').text()).toBe('B2:C2')
    const both = [{ ...below, values: [5] }, { ...below, values: [9] }]
    expect(await saved()).toEqual({ b2: both, c2: both })
  })

  it('different ones are listed, and nothing is replaced without a question', async () => {
    await open(template({ b2: [below], c2: [high, below] }))
    await select('B2', 'C2')
    expect(rows()).toHaveLength(0)
    expect(has('condition-add')).toBe(false)
    expect(get('condition-mixed').text()).toContain('条件不同')
    expect(all('condition-set').map((s) => s.text())).toEqual([
      expect.stringMatching(/^B2.*小于 0：字色 #C00000/),
      expect.stringMatching(/^C2.*大于等于 100：加粗.*小于 0/),
    ])
    uiMock.confirm.mockRejectedValueOnce('cancel')
    await click('condition-unify', 1)
    expect(uiMock.confirm.mock.calls[0][0]).toBe('B2 现在的条件会换成 C2 的 2 条。确定吗？')
    expect(isDirty()).toBe(false)
    await click('condition-unify', 1)
    expect(rows()).toHaveLength(2)
    expect(await saved()).toEqual({ b2: [high, below], c2: [high, below] })
  })

  it('cells without any get those of the others at once: nothing is lost', async () => {
    await open(template({ c2: [below] }))
    await select('B2', 'C2')
    expect(all('condition-set')[0].text()).toContain('没有条件')
    await click('condition-unify')
    expect(uiMock.confirm).not.toHaveBeenCalled()
    expect(await saved()).toEqual({ b2: [below], c2: [below] })
  })

  it('removes all of them after a question', async () => {
    await open(template({ b2: [below], c2: [high] }))
    await select('B2', 'C2')
    await click('condition-clear')
    expect(uiMock.confirm.mock.calls[0][0]).toContain('将删掉 B2、C2 的全部条件')
    expect(await saved()).toEqual({})
  })

  it('numbers, texts and formulas are changed apart from each other', async () => {
    await open(template({ a2: [soldOut] }))
    await select('A2', 'F2')
    expect(get('condition-types').findAll('label').map((l) => l.text())).toEqual(['文字格 1', '数字格 2', '公式格 1', '日期格 1'])
    expect(shown()).toBe('缺货') // that of the active cell first
    await pickType('number')
    expect(rows()).toHaveLength(0)
    await click('condition-add')
    await type('0')
    await pickType('date')
    expect(get('condition-reason').text()).toContain('日期格')
    expect(await saved()).toEqual({ a2: [soldOut], b2: [below], c2: [below] })
  })
})

describe('the selection changes', () => {
  it('the type that was picked is forgotten: that of the active cell is shown again', async () => {
    await open(template({ a2: [soldOut], b2: [below], c2: [below] }))
    await select('A2', 'C2')
    await pickType('number')
    expect(shown()).toBe('0')
    await select('A2', 'B2')
    expect(shown()).toBe('缺货')
  })

  it('a refused number stays with its cell, also when the next one has none either', async () => {
    await open(template({ b2: [below], c2: [below] }))
    for (const place of ['C2', 'B2']) {
      await select(place)
      await type('9007199254740993')
      expect(shown()).toBe('9007199254740993')
    }
    await select('C2')
    expect(shown()).toBe('')
  })

  it('nor does it move to cells of another type in the same selection', async () => {
    await open(template({ c2: [below], d2: [below] }))
    await select('C2', 'D2')
    for (const picked of ['formula', 'number']) {
      await pickType(picked)
      await type('9007199254740993')
      expect(shown()).toBe('9007199254740993')
    }
    await pickType('formula')
    expect(shown()).toBe('')
  })

  const COLORS = ['condition-color', 'condition-background']
  const same: ReportCondition = { ...below, style: { color: '#C00000', backgroundColor: '#FFEB9C' } }
  const refused = (test: string) => all(test).map((c) => c.text().includes('未应用此次输入'))

  it.each(COLORS)('%s: what is said about a refused color does not move to another cell', async (test) => {
    await open(template({ b2: [same], c2: [same] }))
    await select('B2')
    await setColor(test, 'red')
    expect(refused(test)).toEqual([true])
    await select('C2')
    expect(refused(test)).toEqual([false])
  })

  it.each(
    COLORS.flatMap((test) => [[test, 'condition-down'], [test, 'condition-up'], [test, 'condition-remove']]),
  )('%s: nor to another condition with %s', async (test, action) => {
    await open(template({ b2: [same, { ...same, operator: 'GT' }, { ...same, operator: 'EQ' }] }))
    await select('B2')
    await setColor(test, 'red', 1)
    expect(refused(test)).toEqual([false, true, false])
    await click(action, 1)
    expect(refused(test)).not.toContain(true)
  })

  it.each(COLORS)('%s: nor to one that comes back with undo', async (test) => {
    await open(template({ b2: [same, { ...same, operator: 'GT' }] }))
    await select('B2')
    await click('condition-remove')
    await setColor(test, 'red')
    expect(refused(test)).toEqual([true])
    await click('undo')
    expect(refused(test)).toEqual([false, false])
  })
})

describe('what cannot be saved', () => {
  it.each([
    ['9007199254740993', '“9007199254740993”超出能准确处理的范围，整数不能超出 ±9007199254740991'],
    ['0.123456789', '最多 8 位小数'],
    ['', '请填写数字'],
  ])('%j: said at once; neither saved nor previewed', async (typed, error) => {
    await open(template({ b2: [below] }))
    await select('B2')
    await type(typed)
    expect(get('condition-value-error').text()).toBe(error)
    expect(shown()).toBe(typed)
    expect(isDirty()).toBe(true)
    await click('save')
    await click('preview')
    expect(uiMock.warning.mock.calls).toEqual(Array(2).fill(['B2 的第 1 条条件：数字没填或不能用']))
    expect(api.updateReport).not.toHaveBeenCalled()
    expect(api.previewReport).not.toHaveBeenCalled()
    await type('7')
    expect((await saved()).b2![0].values).toEqual([7])
  })

  it('goes to the first one that is not finished, wherever it is', async () => {
    await open(template({ b2: [below, high] }))
    await select('B2')
    await type('x', 1)
    await select('A1')
    await click('save')
    expect(uiMock.warning).toHaveBeenCalledWith('B2 的第 2 条条件：数字没填或不能用')
    expect(get('selected-coord').text()).toBe('B2')
    expect(rows()[1].text()).toContain('请填写数字')
  })

  it('a condition without an effect, or with the bigger number first', async () => {
    await open(template({ b2: [{ ...below, operator: 'BETWEEN', values: [1, 2] }] }))
    await select('B2')
    await type('3')
    expect(get('condition-error').text()).toBe('前一个数不能大于后一个')
    await type('1')
    await setColor('condition-color', '')
    expect(get('condition-error').text()).toBe('字色、底色、加粗至少设一样')
    await click('save')
    expect(api.updateReport).not.toHaveBeenCalled()
  })

  it('what is half typed does not move to another condition', async () => {
    await open(template({ b2: [below, high] }))
    await select('B2')
    await type('x')
    await click('condition-down')
    expect([shown(0), shown(1)]).toEqual(['100', ''])
    await type('', 0)
    await type('y', 1)
    await click('condition-up', 1) // neither has a number: the template cannot tell them apart
    expect([shown(0), shown(1)]).toEqual(['', ''])
  })

  it('a number typed as 1.0 is not typed over', async () => {
    await open(template({ b2: [below] }))
    await select('B2')
    await type('1.')
    await type('1.0')
    expect(shown()).toBe('1.0')
    expect((await saved()).b2![0].values).toEqual([1])
  })
})

describe('conditions that do not fit any more', () => {
  async function setField(id: number): Promise<void> {
    wrapper.findComponent({ name: 'ReportCellPanel' }).vm.$emit('set-field', id)
    await flushPromises()
  }

  it('stay, and are pointed out: once when it happens, in the grid and in the panel', async () => {
    await open(template({ b2: [below] }))
    await select('B2')
    wrapper.findComponent({ name: 'ReportCellPanel' }).vm.$emit('set-kind', 'VALUE')
    await flushPromises()
    expect(uiMock.warning).not.toHaveBeenCalled()
    await setField(102)
    expect(uiMock.warning.mock.calls).toEqual([
      ['B2 的条件格式不再适用，没有自动删掉。请在右侧「条件格式」里修改或删掉'],
    ])
    expect(badge('B2')).toBe('条件 1!')
    expect(get('condition-misfit').text()).toContain('没有自动删掉')
    expect(get('condition-editor').text()).toContain('小于 0：字色 #C00000')
    expect(await saved()).toEqual({ b2: [below] })
    expect(uiMock.warning).toHaveBeenCalledTimes(1)

    await setField(110)
    expect(badge('B2')).toBe('条件 1')
    await setField(102)
    await click('condition-clear')
    expect(await saved()).toEqual({})
  })

  it('a number cell that becomes a text: the comparison is shown, with the reason, and can be changed', async () => {
    await open(template({ b2: [below] }))
    await select('B2')
    wrapper.findComponent({ name: 'ReportCellPanel' }).vm.$emit('set-kind', 'TEXT')
    await flushPromises()
    expect(rows()[0].text()).toContain('现在是文字格，不能用“小于”数字')
    await choose('text:EQ')
    expect(shown()).toBe('0')
    expect(has('condition-error')).toBe(false)
    expect(badge('B2')).toBe('条件 1')
  })
})

describe('with the rest of the designer', () => {
  it('is undone and redone, typing in one step', async () => {
    await open(template({ b2: [below] }))
    await select('B2')
    await click('condition-add')
    await type('1', 1)
    await type('12', 1)
    await value(1).trigger('focusout')
    await click('undo')
    expect(shown(1)).toBe('')
    await click('undo')
    expect(rows()).toHaveLength(1)
    expect(isDirty()).toBe(false)
    await click('redo')
    await click('redo')
    expect((await saved()).b2).toEqual([below, { ...below, values: [12] }])
  })

  it('goes along when lines are inserted and when it is copied', async () => {
    await open(template({ b2: [below] }))
    await select('B2')
    await click('insert-row-above')
    await click('insert-col-left')
    expect(badge('C3')).toBe('条件 1')
    await select('C3')
    const clipboard = new Map<string, string>()
    const data = { setData: (k: string, v: string) => clipboard.set(k, v), getData: (k: string) => clipboard.get(k) ?? '' }
    const press = async (name: string) => {
      const event = Object.assign(new Event(name, { bubbles: true, cancelable: true }), { clipboardData: data })
      get('grid-table-container').element.dispatchEvent(event)
      await flushPromises()
    }
    await press('copy')
    await select('C1')
    await press('paste')
    expect(badge('C1')).toBe('条件 1')
    await type('8')
    expect(badge('C3')).toBe('条件 1')
    expect(Object.values(await saved()).map((c) => c![0].values)).toEqual([[8], [0]])
  })

  it.each(['condition-crosstab-every-copy', 'condition-formula', 'condition-null-group', 'condition-number-boundaries'])(
    '%s: opened and saved again it is the same',
    async (name) => {
      const { template: opened } = sample(name)
      await open(opened)
      expect(has('unsupported-template-notice')).toBe(false)
      expect(isDirty()).toBe(false)
      for (const c of opened.cells) await td(`${String.fromCharCode(64 + c.column)}${c.row}`).trigger('click')
      expect(isDirty()).toBe(false)
      await get('report-name-input').setValue('改名')
      expect(await saved()).toEqual(
        Object.fromEntries(opened.cells.filter((c) => c.conditions).map((c) => [c.id, c.conditions])),
      )
    },
  )

  it('an integer that may have been rounded: read-only, with the reason', async () => {
    await open(template({ b2: [{ ...below, values: [JSON.parse('9007199254740993')] }] }))
    expect(get('unsupported-reason').text()).toContain('格子 #3的条件 #1包含超出安全范围')
    await select('B2')
    expect(badge('B2')).toBe('条件 1')
    expect(value().attributes('disabled')).toBeDefined()
    expect(get('save').attributes('disabled')).toBeDefined()
  })

  describe('read-only', () => {
    const rounded: ReportCondition = { ...below, values: [JSON.parse('9007199254740993')] }
    /** Everything in the panel that can be operated, except for choosing the type to look at. */
    const controls = () =>
      get('condition-editor').findAll('button, input, select, textarea')
        .filter((c) => !c.element.closest('[data-test="condition-types"]'))
    const enabled = () =>
      controls().filter((c) => c.attributes('disabled') === undefined).map((c) => c.element.outerHTML)

    it('one cell: nothing can be operated', async () => {
      await open(template({ b2: [below, rounded, { ...high, operator: 'BETWEEN', values: [1, 2] }], a1: [soldOut] }))
      await select('B2')
      // Of each: up, down, remove, operator, the values, two colors with 2 or 3 parts each, bold; and adding one.
      expect(controls().length).toBeGreaterThan(3 * 9)
      expect(enabled()).toEqual([])
      // The color pickers are no native controls.
      const pickers = wrapper.findAllComponents({ name: 'ReportConditionRow' })
        .flatMap((row) => row.findAllComponents({ name: 'ElColorPicker' }))
      expect(pickers.map((p) => p.props('disabled'))).toEqual(Array(6).fill(true))
      await select('A1')
      expect(shown()).toBe('缺货')
      expect(enabled()).toEqual([])
    })

    it('several with different ones: neither made the same nor removed', async () => {
      await open(template({ b2: [below], c2: [rounded] }))
      await select('B2', 'C2')
      expect(controls().map((c) => c.text())).toEqual(['2 格都用这种', '2 格都用这种', '全部删掉'])
      expect(enabled()).toEqual([])
    })

    it('those that do not fit cannot be removed', async () => {
      await open(template({ b2: [rounded], e2: [below] }))
      await select('E2')
      expect(controls().map((c) => c.text())).toEqual(['删掉条件'])
      expect(enabled()).toEqual([])
    })

    it('the panel passes nothing on, whatever its parts say', async () => {
      await open(template({ b2: [rounded, below], c2: [below] }))
      const panel = wrapper.getComponent({ name: 'ReportConditionEditor' })
      await select('B2')
      const row = wrapper.findAllComponents({ name: 'ReportConditionRow' })[0]
      row.vm.$emit('change', high)
      row.vm.$emit('move', 1)
      row.vm.$emit('remove')
      const press = async (test: string) => {
        for (const button of panel.findAllComponents({ name: 'ElButton' })) {
          if (button.attributes('data-test') === test) button.vm.$emit('click')
        }
        await flushPromises()
      }
      await press('condition-add')
      await select('B2', 'C2')
      await press('condition-unify')
      await press('condition-clear')
      expect(panel.emitted('change')).toBeUndefined()
    })
  })

  it.each([['x'], [[null, 'x', {}, { operator: 'LT' }, { operator: 'toString', style: {} }, { operator: 'LT', values: 3, style: {} }]]])(
    'opens conditions it does not know read-only: %j',
    async (conditions) => {
      await open(template({ b2: conditions as never }))
      await select('B2')
      expect(has('unsupported-template-notice')).toBe(true)
      expect(has('condition-editor')).toBe(true)
    },
  )
})

describe('refused by the backend', () => {
  it('goes to the condition, and says it there', async () => {
    const scroll = vi.fn()
    Element.prototype.scrollIntoView = scroll
    const message = 'B2 的第 2 条条件：不能用包含'
    api.updateReport.mockRejectedValue(
      refuse({ path: 'cells[2].conditions[1].operator', cellId: 'b2', reason: 'CONDITION_OPERATOR_NOT_ALLOWED' }, message),
    )
    await open(template({ b2: [below, high] }))
    await get('report-name-input').setValue('改名')
    await click('save')
    expect(get('problem-locate').text()).toBe('定位格子 B2 的第 2 条条件')
    await click('problem-locate')
    expect(get('selected-coord').text()).toBe('B2')
    expect(scroll.mock.contexts).toEqual([rows()[1].element])
    expect(rows().map((r) => r.text().includes(message))).toEqual([false, true])
    await type('1')
    expect(get('condition-editor').text()).not.toContain(message) // out of date
    Reflect.deleteProperty(Element.prototype, 'scrollIntoView')
  })

  it('the same from the preview; one about the whole cell is said above its conditions', async () => {
    api.previewReport.mockRejectedValueOnce(
      refuse({ path: 'cells[2].conditions[0].style', cellId: 'b2', reason: 'INVALID_STRUCTURE' }),
    )
    await open(template({ b2: [below, high] }))
    await click('preview')
    expect(get('preview-problem-locate').text()).toBe('定位 B2 的第 1 条条件')
    expect(get('preview-problem-advice').text()).toContain('字色、底色、加粗至少设一样')
    await click('preview-problem-locate')
    expect(rows()[0].text()).toContain('后端的说明')

    api.previewReport.mockRejectedValueOnce(
      refuse({ path: 'cells[2].conditions', cellId: 'b2', reason: 'TOO_MANY_CONDITIONS' }),
    )
    await click('preview')
    expect(get('preview-problem-locate').text()).toBe('定位 B2')
    await click('preview-problem-locate')
    expect(get('condition-cell-error').text()).toBe('后端的说明')
  })

  it('the same from saving and from the preview is said once, for a condition and for the cell', async () => {
    const problems: ReportProblem[] = [
      { path: 'cells[2].conditions[1].operator', cellId: 'b2', reason: 'CONDITION_OPERATOR_NOT_ALLOWED', message: '不能用包含' },
      { path: 'cells[2].conditions', cellId: 'b2', reason: 'TOO_MANY_CONDITIONS', message: '条件太多' },
    ]
    const error = new ApiError(422, { code: 'REPORT_INVALID', message: '有错误', details: { problems } })
    api.updateReport.mockRejectedValue(error)
    api.previewReport.mockRejectedValue(error)
    await open(template({ b2: [below, high] }))
    await get('report-name-input').setValue('改名')
    await select('B2')
    await click('save')
    await click('preview')
    expect(has('save-problems')).toBe(true)
    expect(has('preview-problem-locate')).toBe(true)
    expect(all('condition-error').map((e) => e.text())).toEqual(['不能用包含'])
    expect(all('condition-cell-error').map((e) => e.text())).toEqual(['条件太多'])
  })

  it('the grid shows that there are conditions, not which one is met; the preview has the styles of the backend', async () => {
    api.previewReport.mockResolvedValue({
      rowCount: 1, columnCount: 1, notices: [], generatedAt: '2026-12-30T00:00:00Z',
      cells: [{ row: 1, column: 1, style: 0, value: '标题' }],
      styles: [{ dataType: 'STRING', color: '#C00000' }],
    })
    await open(template({ a1: [{ operator: 'EQ', values: ['标题'], style: red }] }))
    expect(badge('A1')).toBe('条件 1')
    expect((td('A1').element as HTMLElement).style.color).toBe('')
    await click('preview')
    const shownCell = get('report-preview-panel').get('td').element as HTMLElement
    expect(shownCell.style.color).toBe('rgb(192, 0, 0)')
  })
})
