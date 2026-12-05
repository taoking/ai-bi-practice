// Chart editor page (#146, US-48～50): dataset first, the field zone on the real dataset's fields
// with the chart type's channels, type switching, save disabled with reasons, opening a saved chart.
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { flushPromises, mount, type VueWrapper } from '@vue/test-utils'
import { ElSelect } from 'element-plus'
import { ApiError } from '../../../api/errors'
import { savedBarChart } from '../../../test/fixtures/charts'
import { datasetPage, ordersDataset } from '../../../test/fixtures/datasets'
import ChartEditorView from '../ChartEditorView.vue'

const api = vi.hoisted(() => ({
  getDataset: vi.fn(),
  listDatasets: vi.fn(),
  getChart: vi.fn(),
}))
vi.mock('../../../api/endpoints/datasets', () => ({ getDataset: api.getDataset, listDatasets: api.listDatasets }))
vi.mock('../../../api/endpoints/charts', () => ({ getChart: api.getChart }))

const ui = vi.hoisted(() => ({
  info: vi.fn(),
  warning: vi.fn(),
  handleApiError: vi.fn(),
  replace: vi.fn(),
}))
vi.mock('element-plus', async (importOriginal) => ({
  ...(await importOriginal<typeof import('element-plus')>()),
  ElMessage: { info: ui.info, warning: ui.warning },
}))
vi.mock('../../../utils/handleError', () => ({ handleApiError: ui.handleApiError }))
vi.mock('vue-router', async (importOriginal) => ({
  ...(await importOriginal<typeof import('vue-router')>()),
  useRouter: () => ({ replace: ui.replace }),
}))

let wrapper: VueWrapper

async function mountEditor(props: { chartId?: number; datasetId?: number }): Promise<VueWrapper> {
  wrapper = mount(ChartEditorView, { props, attachTo: document.body })
  await flushPromises()
  return wrapper
}

beforeEach(() => {
  vi.clearAllMocks()
  api.getDataset.mockResolvedValue(ordersDataset)
  api.listDatasets.mockResolvedValue(datasetPage)
  api.getChart.mockResolvedValue(savedBarChart)
})

afterEach(() => {
  wrapper?.unmount()
  document.body.innerHTML = ''
})

const texts = (selector: string) => wrapper.findAll(selector).map((n) => n.text())
const zoneLabels = () => wrapper.findAll('[data-test^="zone-"] .channel-zone__header').map((n) => n.text())
const zoneNames = (key: string) =>
  wrapper.get(`[data-test="zone-${key}"]`).findAll('[data-test="zone-item-name"]').map((n) => n.text())

async function addByMenu(id: number, to: string): Promise<void> {
  await wrapper.get(`[data-test="field-menu"][data-field-id="${id}"]`).trigger('click')
  await flushPromises()
  const item = document.body.querySelector<HTMLElement>(`[data-test="add-to-${to}"][data-field-id="${id}"]`)
  expect(item, `menu item add-to-${to} of field ${id}`).not.toBeNull()
  item?.click()
  await flushPromises()
}

describe('without a dataset', () => {
  it('asks for a dataset first and puts the pick into the URL', async () => {
    await mountEditor({})
    expect(api.getDataset).not.toHaveBeenCalled()
    expect(wrapper.find('[data-test="field-zone"]').exists()).toBe(false)
    expect(api.listDatasets).toHaveBeenCalledWith({ page: 1, size: 100, sort: 'name,asc' }, expect.any(AbortSignal))

    wrapper.getComponent(ElSelect).vm.$emit('update:modelValue', 2)
    expect(ui.replace).toHaveBeenCalledWith({ path: '/charts/new', query: { datasetId: '2' } })
  })

  it('loads the dataset once the URL has it', async () => {
    await mountEditor({})
    await wrapper.setProps({ datasetId: 1 })
    await flushPromises()
    expect(api.getDataset).toHaveBeenCalledWith(1, expect.any(AbortSignal))
    expect(wrapper.find('[data-test="dataset-pick"]').exists()).toBe(false)
    expect(wrapper.find('[data-test="field-zone"]').exists()).toBe(true)
  })
})

describe('new chart on a dataset', () => {
  it('lists the dataset fields without the hidden ones', async () => {
    await mountEditor({ datasetId: 1 })
    const listed = wrapper.findAll('[data-test="field-item"]').map((n) => Number(n.attributes('data-field-id')))
    expect(listed.sort()).toEqual([101, 102, 103, 104, 105, 106, 108])
    expect(wrapper.get('[data-test="editor-dataset"]').text()).toBe('数据集：订单')
  })

  it('starts as a bar chart: its channels as zones, save disabled with channel-worded reasons once', async () => {
    await mountEditor({ datasetId: 1 })
    expect(zoneLabels()).toEqual(['X 轴', '度量', '系列', '筛选'])
    expect(wrapper.get('[data-test="save"]').attributes('disabled')).toBeDefined()
    expect(texts('[data-test="save-reason"]')).toEqual(['「X 轴」还需要 1 个字段', '「度量」还需要 1 个字段'])
  })

  it('filling the channels enables save; a series takes the menu like the other zones', async () => {
    await mountEditor({ datasetId: 1 })
    await addByMenu(101, 'dimensions')
    await addByMenu(104, 'measures')
    expect(zoneNames('dimensions')).toEqual(['区域'])
    expect(wrapper.find('[data-test="save-blocked"]').exists()).toBe(false)
    expect(wrapper.get('[data-test="save"]').attributes('disabled')).toBeUndefined()

    await addByMenu(105, 'measures')
    await addByMenu(102, 'series')
    expect(zoneNames('series')).toEqual(['下单日期'])
    expect(texts('[data-test="save-reason"]')).toEqual(['有系列维度时只能有一个度量'])

    await wrapper.get('[data-test="save"]').trigger('click')
    expect(ui.info).not.toHaveBeenCalled()
  })

  it('save, when allowed, is not wired yet (#148)', async () => {
    await mountEditor({ datasetId: 1 })
    await addByMenu(101, 'dimensions')
    await addByMenu(104, 'measures')
    await wrapper.get('[data-test="save"]').trigger('click')
    expect(ui.info).toHaveBeenCalledWith('保存功能尚未开放')
  })

  it('switching type changes the zones and keeps what the target type keeps', async () => {
    await mountEditor({ datasetId: 1 })
    await addByMenu(101, 'dimensions')
    await addByMenu(104, 'measures')
    await wrapper.get('[data-test="type-KPI"] input').setValue(true)
    expect(zoneLabels()).toEqual(['度量', '筛选'])
    expect(zoneNames('measures')).toEqual(['金额'])
    expect(texts('[data-test="dropped-item"]')).toEqual(['X 轴「区域」'])

    await wrapper.get('[data-test="type-TABLE"] input').setValue(true)
    expect(zoneLabels()).toEqual(['维度', '度量', '筛选'])
    await wrapper.get('[data-test="mode-DETAIL"] input').setValue(true)
    expect(zoneLabels()).toEqual(['列', '筛选'])
    expect(zoneNames('columns')).toEqual(['金额'])
    await addByMenu(108, 'columns')
    expect(zoneNames('columns')).toEqual(['金额', '备注'])
  })

  it('a dataset that cannot be loaded: error shown, back to picking one', async () => {
    const error = new ApiError(404, { code: 'NOT_FOUND', message: '数据集不存在' })
    api.getDataset.mockRejectedValue(error)
    await mountEditor({ datasetId: 9 })
    expect(ui.handleApiError).toHaveBeenCalledWith(error)
    expect(ui.replace).toHaveBeenCalledWith('/charts/new')
  })
})

describe('editing a saved chart', () => {
  it('opens the chart spec on its dataset', async () => {
    await mountEditor({ chartId: 7 })
    expect(api.getChart).toHaveBeenCalledWith(7, expect.any(AbortSignal))
    expect(api.getDataset).toHaveBeenCalledWith(1, expect.any(AbortSignal))
    expect(wrapper.get('h1').text()).toBe('编辑图表「各区域销售额」')
    expect(zoneNames('dimensions')).toEqual(['区域'])
    expect(zoneNames('measures')).toEqual(['金额'])
    expect(zoneNames('filters')).toEqual(['是否已付款'])
    expect(wrapper.get('[data-test="option-orientation-HORIZONTAL"]').classes()).toContain('is-active')
    expect(wrapper.get('[data-test="save"]').attributes('disabled')).toBeUndefined()
  })

  it('removing the sorted measure removes its sort too, so the spec stays valid', async () => {
    await mountEditor({ chartId: 7 })
    await addByMenu(105, 'measures')
    await wrapper.get('[data-test="zone-measures"]').findAll('[data-test="zone-item-remove"]')[0].trigger('click')
    expect(zoneNames('measures')).toEqual(['数量'])
    expect(wrapper.find('[data-test="save-blocked"]').exists()).toBe(false)
  })

  it('a chart that cannot be opened: error shown, back to the list', async () => {
    const error = new ApiError(404, { code: 'NOT_FOUND', message: '图表不存在' })
    api.getChart.mockRejectedValue(error)
    await mountEditor({ chartId: 99 })
    expect(ui.handleApiError).toHaveBeenCalledWith(error)
    expect(ui.replace).toHaveBeenCalledWith('/charts')
    expect(api.getDataset).not.toHaveBeenCalled()
  })

  it('aborts the previous load request when switching routes or unmounting', async () => {
    const signals: AbortSignal[] = []
    api.getChart.mockImplementation((_id: number, signal?: AbortSignal) => {
      if (signal) signals.push(signal)
      return new Promise(() => undefined)
    })
    await mountEditor({ chartId: 7 })
    expect(signals).toHaveLength(1)
    expect(signals[0].aborted).toBe(false)

    await wrapper.setProps({ chartId: 8 })
    await flushPromises()
    expect(signals).toHaveLength(2)
    expect(signals[0].aborted).toBe(true)
    expect(signals[1].aborted).toBe(false)

    wrapper.unmount()
    expect(signals[1].aborted).toBe(true)
  })
})
