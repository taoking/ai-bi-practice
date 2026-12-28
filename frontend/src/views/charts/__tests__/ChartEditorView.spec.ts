// Chart editor page (#146, #147, #148; US-48～52, US-42 editor sort, US-73, AC-01):
// dataset first, field zone on the real dataset's fields with filters, live preview (500 ms debounce,
// abort, missing-channel hint, truncation, error, data-render-state), editor table header server
// sorting, sort editor, row limit, dropped-sort notice (#146 review), create / update save with
// version, 409 conflict reload, 422 CHART_SPEC_INVALID display, and non-owner EDITOR read-only mode.
import { createPinia, setActivePinia } from 'pinia'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { flushPromises, mount, type VueWrapper } from '@vue/test-utils'
import { ElSelect } from 'element-plus'
import { ApiError } from '../../../api/errors'
import type { ChartPreviewRequest, CurrentUser, QueryResult } from '../../../api/types'
import VisibilityDialog from '../../../components/common/VisibilityDialog.vue'
import { useAuthStore } from '../../../stores/auth'
import { useUiStore } from '../../../stores/ui'
import { savedBarChart, savedTableChart } from '../../../test/fixtures/charts'
import { datasetPage, ordersDataset, sqlOrdersDataset, sqlOrdersDatasetForEditor } from '../../../test/fixtures/datasets'
import { generatedSql } from '../../../test/fixtures/generatedSql'
import { PICKER_LOAD_FAILED } from '../../../composables/usePickerState'
import { CHART_PUBLISH_NOTICE, GRANTED_ONLY_NOTICE, NOT_GRANTED_NOTICE } from '../../../utils/datasourceAccess'
import { barRegionAmount, tableAggregate, tableDetailTruncated } from '../../../test/fixtures/queryResults'
import { currentUsers } from '../../../test/fixtures/users'
import ChartEditorView from '../ChartEditorView.vue'

interface FakeChart {
  setOption: ReturnType<typeof vi.fn>
  resize: ReturnType<typeof vi.fn>
  dispose: ReturnType<typeof vi.fn>
  finish(): void
}
const fakeCharts: FakeChart[] = []
vi.mock('../../../components/chart/echarts', () => ({
  init: () => {
    const handlers: Record<string, (() => void)[]> = {}
    const chart: FakeChart & { on(event: string, fn: () => void): void } = {
      setOption: vi.fn(),
      resize: vi.fn(),
      dispose: vi.fn(),
      on: (event, fn) => {
        ;(handlers[event] ??= []).push(fn)
      },
      finish: () => handlers.finished?.forEach((fn) => fn()),
    }
    fakeCharts.push(chart)
    return chart
  },
}))

const api = vi.hoisted(() => ({
  getDataset: vi.fn(),
  listDatasets: vi.fn(),
  listDatasetFieldValues: vi.fn(),
  getChart: vi.fn(),
  createChart: vi.fn(),
  updateChart: vi.fn(),
  previewChart: vi.fn(),
  previewChartSql: vi.fn(),
}))
vi.mock('../../../api/endpoints/datasets', () => ({
  getDataset: api.getDataset,
  listDatasets: api.listDatasets,
  listDatasetFieldValues: api.listDatasetFieldValues,
}))
vi.mock('../../../api/endpoints/charts', () => ({
  getChart: api.getChart,
  createChart: api.createChart,
  updateChart: api.updateChart,
  previewChart: api.previewChart,
  previewChartSql: api.previewChartSql,
}))

const ui = vi.hoisted(() => ({
  info: vi.fn(),
  success: vi.fn(),
  warning: vi.fn(),
  handleApiError: vi.fn(),
  replace: vi.fn(),
  push: vi.fn(),
}))
vi.mock('element-plus', async (importOriginal) => ({
  ...(await importOriginal<typeof import('element-plus')>()),
  ElMessage: { info: ui.info, success: ui.success, warning: ui.warning },
}))
vi.mock('../../../utils/handleError', () => ({ handleApiError: ui.handleApiError }))
vi.mock('vue-router', async (importOriginal) => ({
  ...(await importOriginal<typeof import('vue-router')>()),
  useRouter: () => ({ replace: ui.replace, push: ui.push }),
}))

let wrapper: VueWrapper

function setUser(user: CurrentUser): void {
  const auth = useAuthStore()
  auth.user = user
  auth.loaded = true
}

async function mountEditor(
  props: { chartId?: number; datasetId?: number; dashboardId?: number },
  user: CurrentUser = currentUsers.EDITOR,
): Promise<VueWrapper> {
  setUser(user)
  wrapper = mount(ChartEditorView, {
    props,
    global: { stubs: { VisibilityDialog: true } },
    attachTo: document.body,
  })
  await flushPromises()
  return wrapper
}

beforeEach(() => {
  setActivePinia(createPinia())
  vi.clearAllMocks()
  fakeCharts.length = 0
  api.getDataset.mockResolvedValue(ordersDataset)
  api.listDatasets.mockResolvedValue(datasetPage)
  api.getChart.mockResolvedValue(savedBarChart)
  api.createChart.mockResolvedValue(savedBarChart)
  api.updateChart.mockResolvedValue({ ...savedBarChart, version: savedBarChart.version + 1 })
  api.previewChart.mockResolvedValue(barRegionAmount)
  api.previewChartSql.mockResolvedValue(generatedSql)
})

afterEach(() => {
  wrapper?.unmount()
  document.body.innerHTML = ''
  vi.useRealTimers()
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

  describe('nothing to pick (#522)', () => {
    const none = { items: [], page: 1, size: 100, total: 0 }
    const search = (q: string) =>
      (wrapper.getComponent(ElSelect).props('remoteMethod') as (q: string) => Promise<void>)(q).then(flushPromises)

    it('tells an EDITOR that only granted datasources are listed, also while searching', async () => {
      api.listDatasets.mockResolvedValue(none)
      await mountEditor({})
      expect(wrapper.get('[data-test="granted-only"]').text()).toBe(GRANTED_ONLY_NOTICE)
      await search('abc')
      expect(wrapper.get('[data-test="granted-only"]').text()).toBe(GRANTED_ONLY_NOTICE)

      // Granted in the meantime.
      api.listDatasets.mockResolvedValue(datasetPage)
      await search('')
      expect(wrapper.find('[data-test="granted-only"]').exists()).toBe(false)
    })

    it('says nothing to ADMIN', async () => {
      api.listDatasets.mockResolvedValue(none)
      await mountEditor({}, currentUsers.ADMIN)
      expect(wrapper.find('[data-test="granted-only"]').exists()).toBe(false)
    })

    it('a search without a match is only that', async () => {
      await mountEditor({})
      expect(wrapper.find('[data-test="granted-only"]').exists()).toBe(false)
      api.listDatasets.mockResolvedValue(none)
      await search('abc')
      expect(wrapper.find('[data-test="granted-only"]').exists()).toBe(false)
      expect(wrapper.getComponent(ElSelect).props('noDataText')).toBe('没有匹配的数据集')
    })

    it('says nothing when the list could not be loaded', async () => {
      api.listDatasets.mockRejectedValue(new ApiError(500, { code: 'INTERNAL_ERROR', message: '服务器错误' }))
      await mountEditor({})
      expect(ui.handleApiError).toHaveBeenCalledOnce()
      expect(wrapper.find('[data-test="granted-only"]').exists()).toBe(false)
      expect(wrapper.getComponent(ElSelect).props('noDataText')).toBe(PICKER_LOAD_FAILED)
      await search('abc')
      expect(wrapper.getComponent(ElSelect).props('noDataText')).toBe(PICKER_LOAD_FAILED)
      expect(ui.handleApiError).toHaveBeenCalledTimes(2)
    })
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

  it('starts as a bar chart: its channels as zones, save disabled with name and channel reasons once', async () => {
    await mountEditor({ datasetId: 1 })
    expect(zoneLabels()).toEqual(['X 轴', '度量', '系列', '筛选'])
    expect(wrapper.get('[data-test="save"]').attributes('disabled')).toBeDefined()
    expect(texts('[data-test="save-reason"]')).toEqual([
      '名称：请输入名称',
      '「X 轴」还需要 1 个字段',
      '「度量」还需要 1 个字段',
    ])
  })

  it('filling name and channels enables save and creates a new chart (POST /api/charts)', async () => {
    await mountEditor({ datasetId: 1 })
    await addByMenu(101, 'dimensions')
    await addByMenu(104, 'measures')
    // Still blocked until name is entered.
    expect(texts('[data-test="save-reason"]')).toEqual(['名称：请输入名称'])

    await wrapper.get('[data-test="chart-name-input"]').setValue('  各区域销售额  ')
    await wrapper.get('[data-test="chart-description-input"]').setValue('  按区域汇总  ')
    expect(zoneNames('dimensions')).toEqual(['区域'])
    expect(wrapper.find('[data-test="save-blocked"]').exists()).toBe(false)
    expect(wrapper.get('[data-test="save"]').attributes('disabled')).toBeUndefined()

    await wrapper.get('[data-test="save"]').trigger('click')
    await flushPromises()
    expect(api.createChart).toHaveBeenCalledWith({
      name: '各区域销售额',
      description: '按区域汇总',
      spec: expect.objectContaining({
        chartType: 'BAR',
        datasetId: 1,
        dimensions: [{ fieldId: 101 }],
        measures: [{ fieldId: 104, aggregation: 'SUM' }],
      }),
    })
    expect(ui.success).toHaveBeenCalledWith('已保存')
    expect(ui.replace).toHaveBeenCalledWith('/charts/7/edit')
  })

  it('blocks save when series has more than one measure', async () => {
    await mountEditor({ datasetId: 1 })
    await wrapper.get('[data-test="chart-name-input"]').setValue('多度量测试')
    await addByMenu(101, 'dimensions')
    await addByMenu(104, 'measures')
    await addByMenu(105, 'measures')
    await addByMenu(102, 'series')
    expect(zoneNames('series')).toEqual(['下单日期'])
    expect(texts('[data-test="save-reason"]')).toEqual(['有系列维度时只能有一个度量'])

    await wrapper.get('[data-test="save"]').trigger('click')
    expect(api.createChart).not.toHaveBeenCalled()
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

describe('editing and saving a saved chart (US-51, US-73, AC-01, #146 review)', () => {
  it('opens the chart spec on its dataset with matching name, fields, filter, sort, limit and options', async () => {
    await mountEditor({ chartId: 7 })
    expect(api.getChart).toHaveBeenCalledWith(7, expect.any(AbortSignal))
    expect(api.getDataset).toHaveBeenCalledWith(1, expect.any(AbortSignal))
    expect(wrapper.get('h1').text()).toBe('编辑图表「各区域销售额」')
    expect((wrapper.get('[data-test="chart-name-input"]').element as HTMLInputElement).value).toBe('各区域销售额')
    expect(zoneNames('dimensions')).toEqual(['区域'])
    expect(zoneNames('measures')).toEqual(['金额'])
    expect(zoneNames('filters')).toEqual(['是否已付款'])
    expect(wrapper.findAll('[data-test="sort-item"]')).toHaveLength(1)
    expect((wrapper.get('[data-test="limit-input"]').element as HTMLInputElement).value).toBe('20')
    expect(wrapper.get('[data-test="option-orientation-HORIZONTAL"]').classes()).toContain('is-active')
    expect(wrapper.get('[data-test="save"]').attributes('disabled')).toBeUndefined()
  })

  it('updates a saved chart with version (PUT /api/charts/{id})', async () => {
    await mountEditor({ chartId: 7 })
    await wrapper.get('[data-test="chart-name-input"]').setValue('各区域销售额 v2')
    await wrapper.get('[data-test="limit-input"]').setValue('50')

    await wrapper.get('[data-test="save"]').trigger('click')
    await flushPromises()

    expect(api.updateChart).toHaveBeenCalledWith(7, {
      name: '各区域销售额 v2',
      description: null,
      spec: expect.objectContaining({ limit: 50 }),
      version: 3,
    })
    expect(ui.success).toHaveBeenCalledWith('已保存')
  })

  it('handles 409 VERSION_CONFLICT by registering reload with the shared conflict dialog', async () => {
    const conflict = new ApiError(409, {
      code: 'VERSION_CONFLICT',
      message: '版本冲突',
      details: { currentVersion: 4 },
    })
    api.updateChart.mockRejectedValueOnce(conflict)
    await mountEditor({ chartId: 7 })

    await wrapper.get('[data-test="save"]').trigger('click')
    await flushPromises()
    expect(ui.handleApiError).toHaveBeenCalledWith(conflict, expect.objectContaining({ onFieldErrors: expect.any(Function) }))

    // Conflict dialog's "重新加载" reloads the latest chart from the server.
    const newer = { ...savedBarChart, name: '别人刚改的名', version: 4 }
    api.getChart.mockResolvedValueOnce(newer)
    const uiStore = useUiStore()
    uiStore.openConflict(conflict)
    await uiStore.conflict?.reload()
    await flushPromises()
    expect(api.getChart).toHaveBeenCalledTimes(2)
    expect((wrapper.get('[data-test="chart-name-input"]').element as HTMLInputElement).value).toBe('别人刚改的名')
  })

  it('displays backend 422 CHART_SPEC_INVALID (e.g. smaller BI_QUERY_MAX_ROWS) on save', async () => {
    const specErr = new ApiError(422, {
      code: 'CHART_SPEC_INVALID',
      message: 'limit 不能超过 500',
      requestId: 'req-limit-422',
      details: { path: 'limit', reason: 'LIMIT_EXCEEDED' },
    })
    api.updateChart.mockRejectedValueOnce(specErr)
    await mountEditor({ chartId: 7 })
    await wrapper.get('[data-test="limit-input"]').setValue('1000')
    await wrapper.get('[data-test="save"]').trigger('click')
    await flushPromises()

    expect(wrapper.get('[data-test="save-error"]').text()).toContain('limit 不能超过 500')
    expect(ui.handleApiError).toHaveBeenCalledWith(specErr, expect.any(Object))
  })

  it('shows 400 VALIDATION_FAILED fieldErrors under name and description and clears them on edit', async () => {
    const valErr = new ApiError(400, {
      code: 'VALIDATION_FAILED',
      message: '请求参数不合法',
      fieldErrors: [
        { field: 'name', code: 'INVALID', message: '名称包含非法字符' },
        { field: 'description', code: 'TOO_LONG', message: '描述不能超过 500 个字符' },
      ],
    })
    api.updateChart.mockRejectedValueOnce(valErr)
    ui.handleApiError.mockImplementationOnce(
      (_err: unknown, opts?: { onFieldErrors?: (errors: Record<string, string>) => void }) => {
        opts?.onFieldErrors?.({
          name: '名称包含非法字符',
          description: '描述不能超过 500 个字符',
        })
      },
    )

    await mountEditor({ chartId: 7 })
    await wrapper.get('[data-test="save"]').trigger('click')
    await flushPromises()

    expect(wrapper.get('[data-test="error-name"]').text()).toBe('名称包含非法字符')
    expect(wrapper.get('[data-test="error-description"]').text()).toBe('描述不能超过 500 个字符')

    // Editing name clears the stale server field errors.
    await wrapper.get('[data-test="chart-name-input"]').setValue('合法图表名称')
    await flushPromises()
    expect(wrapper.find('[data-test="error-name"]').exists()).toBe(false)
    expect(wrapper.find('[data-test="error-description"]').exists()).toBe(false)
  })

  it('shows a dropped-sort notice instead of silently dropping sorts when removing a sorted measure (#146 review)', async () => {
    await mountEditor({ chartId: 7 })
    await addByMenu(105, 'measures')
    await wrapper.get('[data-test="zone-measures"]').findAll('[data-test="zone-item-remove"]')[0].trigger('click')
    expect(zoneNames('measures')).toEqual(['数量'])
    expect(wrapper.find('[data-test="save-blocked"]').exists()).toBe(false)
    expect(wrapper.get('[data-test="dropped-notice"]').text()).toContain('字段变动，去掉了 1 项失效排序')
    expect(texts('[data-test="dropped-item"]')).toEqual(['排序「金额（求和）」'])
  })

  it('non-owner EDITOR opens /charts/:id/edit in read-only mode without saving (AC-01)', async () => {
    api.getChart.mockResolvedValue(savedTableChart) // owned by ADMIN (id 1)
    await mountEditor({ chartId: 8 }, currentUsers.EDITOR) // EDITOR (id 2)

    expect(wrapper.get('[data-test="readonly-notice"]').text()).toContain('你不是该图表的所有者')
    expect(wrapper.find('[data-test="save"]').exists()).toBe(false)
    expect(wrapper.get('[data-test="chart-name-input"]').attributes('disabled')).toBeDefined()
    expect(wrapper.find('[data-test="field-menu"]').exists()).toBe(false)
    expect(api.updateChart).not.toHaveBeenCalled()
  })

  it('ADMIN can edit and save another user’s chart (AC-01)', async () => {
    await mountEditor({ chartId: 7 }, currentUsers.ADMIN) // owned by EDITOR (id 2)
    expect(wrapper.find('[data-test="readonly-notice"]').exists()).toBe(false)
    expect(wrapper.get('[data-test="save"]').attributes('disabled')).toBeUndefined()
    await wrapper.get('[data-test="save"]').trigger('click')
    await flushPromises()
    expect(api.updateChart).toHaveBeenCalledTimes(1)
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

describe('live preview and editor table sorting (#147, US-49, US-42)', () => {
  it('does not call previewChart while required channels are missing, and shows what is missing in the chart area', async () => {
    vi.useFakeTimers()
    await mountEditor({ datasetId: 1 })
    await vi.advanceTimersByTimeAsync(1000)
    expect(api.previewChart).not.toHaveBeenCalled()
    expect(texts('[data-test="preview-missing-item"]')).toEqual([
      '「X 轴」还需要 1 个字段',
      '「度量」还需要 1 个字段',
    ])

    // Filling only one required channel still does not fetch.
    await addByMenu(101, 'dimensions')
    await vi.advanceTimersByTimeAsync(1000)
    expect(api.previewChart).not.toHaveBeenCalled()
    expect(texts('[data-test="preview-missing-item"]')).toEqual(['「度量」还需要 1 个字段'])
  })

  it('debounces 500 ms after channels are filled, cancels in-flight requests on newer edits, and reaches ready', async () => {
    vi.useFakeTimers()
    const signals: AbortSignal[] = []
    let resolveFirst!: (r: QueryResult) => void
    let resolveSecond!: (r: QueryResult) => void
    api.previewChart
      .mockImplementationOnce((_body: ChartPreviewRequest, signal?: AbortSignal) => {
        if (signal) signals.push(signal)
        return new Promise<QueryResult>((res) => {
          resolveFirst = res
        })
      })
      .mockImplementationOnce((_body: ChartPreviewRequest, signal?: AbortSignal) => {
        if (signal) signals.push(signal)
        return new Promise<QueryResult>((res) => {
          resolveSecond = res
        })
      })

    await mountEditor({ datasetId: 1 })
    await addByMenu(101, 'dimensions')
    await addByMenu(104, 'measures')
    expect(wrapper.find('[data-test="preview-missing"]').exists()).toBe(false)
    expect(wrapper.get('[data-testid="chart-container"]').attributes('data-render-state')).toBe('loading')

    await vi.advanceTimersByTimeAsync(499)
    expect(api.previewChart).not.toHaveBeenCalled()

    await vi.advanceTimersByTimeAsync(1)
    expect(api.previewChart).toHaveBeenCalledTimes(1)
    expect(signals[0].aborted).toBe(false)

    // Edit spec while request 1 is still in flight -> request 1 is aborted.
    await addByMenu(105, 'measures')
    expect(signals[0].aborted).toBe(true)

    await vi.advanceTimersByTimeAsync(500)
    expect(api.previewChart).toHaveBeenCalledTimes(2)
    expect(signals[1].aborted).toBe(false)

    // Late resolution of request 1 is ignored.
    resolveFirst(barRegionAmount)
    await flushPromises()
    expect(wrapper.get('[data-testid="chart-container"]').attributes('data-render-state')).toBe('loading')

    // Request 2 resolves and ECharts finishes -> data-render-state becomes ready.
    resolveSecond(barRegionAmount)
    await flushPromises()
    expect(fakeCharts).toHaveLength(1)
    fakeCharts[0].finish()
    await flushPromises()
    expect(wrapper.get('[data-testid="chart-container"]').attributes('data-render-state')).toBe('ready')
  })

  it('shows US-47 error with requestId (data-render-state="error") and recovers to ready on next success', async () => {
    vi.useFakeTimers()
    api.previewChart
      .mockRejectedValueOnce(
        new ApiError(504, {
          code: 'QUERY_TIMEOUT',
          message: '查询超时（30 秒），请缩小范围',
          requestId: 'req-timeout-1',
        }),
      )
      .mockResolvedValueOnce(barRegionAmount)

    await mountEditor({ chartId: 7 })
    await vi.advanceTimersByTimeAsync(500)
    await flushPromises()

    const container = wrapper.get('[data-testid="chart-container"]')
    expect(container.attributes('data-render-state')).toBe('error')
    expect(wrapper.get('[data-testid="chart-error"]').text()).toContain('查询超时（30 秒），请缩小范围')
    expect(wrapper.get('[data-testid="request-id"]').text()).toBe('req-timeout-1')
    expect(ui.handleApiError).not.toHaveBeenCalled()

    // Editing the spec triggers a new fetch that succeeds -> ready.
    await addByMenu(105, 'measures')
    await vi.advanceTimersByTimeAsync(500)
    await flushPromises()
    fakeCharts[fakeCharts.length - 1].finish()
    await flushPromises()
    expect(wrapper.get('[data-testid="chart-container"]').attributes('data-render-state')).toBe('ready')
  })

  it('table in editor: clicking a header updates spec sorts and re-fetches, shows US-25 truncation and UNKNOWN placeholder', async () => {
    vi.useFakeTimers()
    api.getDataset.mockResolvedValue({
      ...ordersDataset,
      fields: ordersDataset.fields.map((f) => (f.id === 107 ? { ...f, hidden: false } : f)),
    })
    api.previewChart.mockResolvedValue(tableDetailTruncated)

    await mountEditor({ datasetId: 1 })
    await wrapper.get('[data-test="type-TABLE"] input').setValue(true)
    await wrapper.get('[data-test="mode-DETAIL"] input').setValue(true)
    await addByMenu(101, 'columns')
    await addByMenu(102, 'columns')
    await addByMenu(108, 'columns')
    await addByMenu(107, 'columns')

    await vi.advanceTimersByTimeAsync(500)
    await flushPromises()
    expect(api.previewChart).toHaveBeenCalledTimes(1)
    expect(wrapper.get('[data-testid="chart-container"]').attributes('data-render-state')).toBe('ready')
    expect(wrapper.get('[data-testid="truncated-notice"]').text()).toBe('结果已截断，只显示前 3 行')

    // UNKNOWN column shows "[不支持的类型]" and clicking it does not re-fetch.
    const firstRowCells = wrapper.findAll('.el-table__body tbody tr')[0].findAll('td').map((td) => td.text())
    expect(firstRowCells).toEqual(['华南', '2026-01-03', '<b>加急</b>', '[不支持的类型]'])
    await wrapper.findAll('.el-table__header th')[3].trigger('click')
    await vi.advanceTimersByTimeAsync(500)
    expect(api.previewChart).toHaveBeenCalledTimes(1)

    // Clicking a sortable column header updates spec.sorts and triggers a server re-query.
    await wrapper.findAll('.el-table__header th')[1].trigger('click')
    await vi.advanceTimersByTimeAsync(500)
    await flushPromises()
    expect(api.previewChart).toHaveBeenCalledTimes(2)
    expect(api.previewChart.mock.calls[1][0].spec.sorts).toEqual([{ fieldId: 102, direction: 'ASC' }])
    // Server sort does not show the client-side fetched-rows sort hint even when truncated.
    expect(wrapper.find('[data-testid="sort-hint"]').exists()).toBe(false)

    // Clicking again switches to DESC, then clears sorts.
    await wrapper.findAll('.el-table__header th')[1].trigger('click')
    await vi.advanceTimersByTimeAsync(500)
    await flushPromises()
    expect(api.previewChart.mock.calls[2][0].spec.sorts).toEqual([{ fieldId: 102, direction: 'DESC' }])

    await wrapper.findAll('.el-table__header th')[1].trigger('click')
    await vi.advanceTimersByTimeAsync(500)
    await flushPromises()
    expect(api.previewChart.mock.calls[3][0].spec.sorts).toEqual([])
  })

  it('aggregate table in editor: clicking a measure header writes fieldId + aggregation into spec sorts', async () => {
    vi.useFakeTimers()
    api.previewChart.mockResolvedValue(tableAggregate)

    await mountEditor({ datasetId: 1 })
    await wrapper.get('[data-test="type-TABLE"] input').setValue(true)
    await wrapper.get('[data-test="mode-AGGREGATE"] input').setValue(true)
    expect(texts('[data-test="preview-missing-item"]')).toEqual(['至少需要 1 个「维度」或「度量」'])
    await vi.advanceTimersByTimeAsync(1000)
    expect(api.previewChart).not.toHaveBeenCalled()

    await addByMenu(101, 'dimensions')
    await addByMenu(104, 'measures')
    await addByMenu(105, 'measures')

    await vi.advanceTimersByTimeAsync(500)
    await flushPromises()
    expect(api.previewChart).toHaveBeenCalledTimes(1)

    await wrapper.findAll('.el-table__header th')[1].trigger('click')
    await vi.advanceTimersByTimeAsync(500)
    await flushPromises()
    expect(api.previewChart).toHaveBeenCalledTimes(2)
    expect(api.previewChart.mock.calls[1][0].spec.sorts).toEqual([
      { fieldId: 104, aggregation: 'SUM', direction: 'ASC' },
    ])
  })

  it('from dashboard (/charts/new?dashboardId=10): preserves dashboardId when picking dataset and redirects back after save (US-62)', async () => {
    await mountEditor({ dashboardId: 10 })
    expect(wrapper.find('[data-test="dashboard-return-notice"]').exists()).toBe(true)
    expect(wrapper.get('[data-test="back-to-list"]').text()).toContain('返回仪表盘')

    // Picking a dataset preserves dashboardId in query string.
    wrapper.findComponent(ElSelect).vm.$emit('update:modelValue', 1)
    await flushPromises()
    expect(ui.replace).toHaveBeenCalledWith({
      path: '/charts/new',
      query: { datasetId: '1', dashboardId: '10' },
    })

    // Back button returns to the dashboard edit mode.
    await wrapper.get('[data-test="back-to-list"]').trigger('click')
    expect(ui.push).toHaveBeenCalledWith({ path: '/dashboards/10', query: { mode: 'edit' } })
  })

  it('from dashboard with datasetId: saving a new chart redirects to /dashboards/:id?mode=edit with a navigation token (US-62)', async () => {
    await mountEditor({ datasetId: 1, dashboardId: 10 })
    await wrapper.get('[data-test="chart-name-input"]').setValue('新销售柱图')
    await addByMenu(101, 'dimensions')
    await addByMenu(104, 'measures')
    await flushPromises()

    await wrapper.get('[data-test="save"]').trigger('click')
    await flushPromises()

    expect(api.createChart).toHaveBeenCalledTimes(1)
    expect(ui.replace).toHaveBeenCalledWith({
      path: '/dashboards/10',
      query: { mode: 'edit' },
      state: { chartReturn: expect.any(String) },
    })
  })
})

describe('view SQL (#374, US-94)', () => {
  const button = () => wrapper.get('[data-test="view-sql"]')
  const inDialog = (name: string) => document.body.querySelector<HTMLElement>(`[data-test="${name}"]`)
  /** Closing only hides the dialog (v-show on the overlay); its DOM stays. */
  const dialogOpen = () => {
    const overlay = inDialog('view-sql-dialog')?.closest<HTMLElement>('.el-overlay')
    return overlay != null && overlay.style.display !== 'none'
  }

  it('sends the current unsaved spec', async () => {
    await mountEditor({ datasetId: 1 })
    // Incomplete spec: nothing to generate yet.
    expect(button().attributes('disabled')).toBeDefined()
    expect(wrapper.get('[data-test="view-sql-reason"]').text()).toBe('完成图表配置后可查看 SQL')

    await addByMenu(101, 'dimensions')
    await addByMenu(104, 'measures')
    expect(button().attributes('disabled')).toBeUndefined()
    expect(wrapper.find('[data-test="view-sql-reason"]').exists()).toBe(false)

    await button().trigger('click')
    await flushPromises()
    expect(api.previewChartSql).toHaveBeenCalledTimes(1)
    const [body, signal] = api.previewChartSql.mock.calls[0]
    expect((body as ChartPreviewRequest).spec).toMatchObject({
      datasetId: 1,
      chartType: 'BAR',
      dimensions: [{ fieldId: 101 }],
      measures: [{ fieldId: 104 }],
    })
    expect(signal).toBeInstanceOf(AbortSignal)
    expect(document.body.querySelector('[data-test="view-sql-text"]')?.textContent).toBe(generatedSql.sql)
  })

  it('is available to a non-owner EDITOR in read-only mode', async () => {
    await mountEditor({ chartId: 7 }, { ...currentUsers.EDITOR, id: 99 })
    expect(wrapper.find('[data-test="readonly-notice"]').exists()).toBe(true)
    expect(button().attributes('disabled')).toBeUndefined()
  })

  // The chart fixture's fields belong to dataset 1; keep its ID so the spec stays valid and only `kind` differs.
  const asOrders = (ds: typeof sqlOrdersDatasetForEditor) => ({ ...ds, id: 1, fields: ordersDataset.fields })

  it('is disabled with the reason for an EDITOR on a SQL dataset', async () => {
    api.getDataset.mockResolvedValue(asOrders(sqlOrdersDatasetForEditor))
    await mountEditor({ chartId: 7 }, currentUsers.EDITOR)
    expect(button().attributes('disabled')).toBeDefined()
    expect(wrapper.get('[data-test="view-sql-reason"]').text()).toBe('SQL 数据集的查询语句只有管理员能查看')

    await button().trigger('click')
    expect(api.previewChartSql).not.toHaveBeenCalled()
  })

  it('is enabled for an ADMIN on a SQL dataset', async () => {
    api.getDataset.mockResolvedValue(asOrders(sqlOrdersDataset))
    await mountEditor({ chartId: 7 }, currentUsers.ADMIN)
    expect(button().attributes('disabled')).toBeUndefined()
    await button().trigger('click')
    await flushPromises()
    expect(api.previewChartSql).toHaveBeenCalledWith({ spec: savedBarChart.spec }, expect.any(AbortSignal))
  })

  it('is hidden from VIEWER and before a dataset is chosen', async () => {
    await mountEditor({ chartId: 7 }, currentUsers.VIEWER)
    expect(wrapper.find('[data-test="view-sql"]').exists()).toBe(false)
    wrapper.unmount()
    await mountEditor({}, currentUsers.ADMIN)
    expect(wrapper.find('[data-test="view-sql"]').exists()).toBe(false)
  })

  it('closes the dialog and requests the SQL again when reopened', async () => {
    await mountEditor({ chartId: 7 })
    await button().trigger('click')
    await flushPromises()
    expect(dialogOpen()).toBe(true)

    inDialog('view-sql-close')?.click()
    await flushPromises()
    expect(dialogOpen()).toBe(false)

    await button().trigger('click')
    await flushPromises()
    expect(dialogOpen()).toBe(true)
    expect(api.previewChartSql).toHaveBeenCalledTimes(2)
  })

  it('closes the dialog when switching to another chart', async () => {
    await mountEditor({ chartId: 7 })
    await button().trigger('click')
    await flushPromises()
    expect(dialogOpen()).toBe(true)

    api.getChart.mockResolvedValue(savedTableChart)
    await wrapper.setProps({ chartId: savedTableChart.id })
    await flushPromises()
    expect(wrapper.get<HTMLInputElement>('[data-test="chart-name-input"]').element.value).toBe(savedTableChart.name)
    expect(dialogOpen()).toBe(false)
  })
})

describe('no usage grant for the datasource (US-95)', () => {
  const refused = new ApiError(403, { code: 'DATASOURCE_NOT_GRANTED', message: '你没有这个数据源的使用授权，请联系管理员' })
  const nameInput = () => wrapper.get('[data-test="chart-name-input"]').element as HTMLInputElement

  it('opening a chart: stays, says why, and leads to the chart itself', async () => {
    api.getDataset.mockRejectedValue(refused)
    await mountEditor({ chartId: 7 })
    expect(ui.handleApiError).not.toHaveBeenCalled()
    expect(ui.replace).not.toHaveBeenCalled()
    expect(wrapper.get('[data-test="not-granted"]').text()).toContain(NOT_GRANTED_NOTICE)
    expect(wrapper.get('h1').text()).toBe('编辑图表「各区域销售额」')
    expect(wrapper.find('[data-test="editor-loading"]').exists()).toBe(false)
    expect(wrapper.find('[data-test="save"]').exists()).toBe(false)
    await wrapper.get('[data-test="not-granted-open-view"]').trigger('click')
    expect(ui.push).toHaveBeenCalledWith('/charts/7')
  })

  it('opening someone else\'s chart: gives one reason, not two', async () => {
    api.getChart.mockResolvedValue(savedTableChart)
    api.getDataset.mockRejectedValue(refused)
    await mountEditor({ chartId: 8 })
    expect(wrapper.find('[data-test="not-granted"]').exists()).toBe(true)
    expect(wrapper.find('[data-test="readonly-notice"]').exists()).toBe(false)
  })

  it('forgets it when another chart is opened', async () => {
    api.getDataset.mockRejectedValueOnce(refused)
    await mountEditor({ chartId: 8 })
    await wrapper.setProps({ chartId: 7 })
    await flushPromises()
    expect(wrapper.find('[data-test="not-granted"]').exists()).toBe(false)
    expect(nameInput().value).toBe('各区域销售额')
  })

  it.each([
    ['', undefined, '/charts/new'],
    [' for a dashboard', 10, { path: '/charts/new', query: { dashboardId: '10' } }],
  ])('a new chart%s: stays, and another dataset can be picked', async (_name, dashboardId, target) => {
    api.getDataset.mockRejectedValue(refused)
    await mountEditor({ datasetId: 1, dashboardId })
    expect(wrapper.get('[data-test="not-granted"]').text()).toContain(NOT_GRANTED_NOTICE)
    expect(ui.handleApiError).not.toHaveBeenCalled()
    expect(ui.replace).not.toHaveBeenCalled()
    await wrapper.get('[data-test="not-granted-pick-dataset"]').trigger('click')
    expect(ui.replace).toHaveBeenCalledWith(target)
  })

  it('revoked before saving: says so next to the button and keeps the draft, which can be saved later', async () => {
    await mountEditor({ chartId: 7 })
    await nameInput().focus()
    await wrapper.get('[data-test="chart-name-input"]').setValue('改过的名称')
    await addByMenu(105, 'measures')
    api.updateChart.mockRejectedValueOnce(refused)
    await wrapper.get('[data-test="save"]').trigger('click')
    await flushPromises()

    expect(wrapper.get('[data-test="config-panel"] [data-test="not-granted"]').text()).toContain(NOT_GRANTED_NOTICE)
    expect(ui.handleApiError).not.toHaveBeenCalled()
    expect(ui.replace).not.toHaveBeenCalled()
    expect(nameInput().value).toBe('改过的名称')
    expect(zoneNames('measures')).toEqual(['金额', '数量'])

    await wrapper.get('[data-test="save"]').trigger('click')
    await flushPromises()
    expect(api.updateChart.mock.lastCall![1]).toMatchObject({ name: '改过的名称', version: savedBarChart.version })
    expect(wrapper.find('[data-test="not-granted"]').exists()).toBe(false)
  })

  it('revoked before a preview: the reason is in the chart area and the draft stays', async () => {
    vi.useFakeTimers()
    api.previewChart.mockRejectedValue(refused)
    await mountEditor({ chartId: 7 })
    await vi.advanceTimersByTimeAsync(500)
    await flushPromises()
    expect(wrapper.get('[data-testid="chart-error"]').text()).toContain('你没有这个数据源的使用授权')
    expect(zoneNames('dimensions')).toEqual(['区域'])
    expect(ui.handleApiError).not.toHaveBeenCalled()
    expect(ui.replace).not.toHaveBeenCalled()
  })

  it('says next to the save button who will see the data, unless nothing can be saved', async () => {
    await mountEditor({ datasetId: 1 }, currentUsers.ADMIN)
    const notice = wrapper.get('[data-test="config-panel"] [data-test="publish-notice"]')
    expect(notice.text()).toBe(CHART_PUBLISH_NOTICE)
    expect(notice.find('.el-alert__close-btn').exists()).toBe(false)
    wrapper.unmount()
    api.getChart.mockResolvedValue(savedTableChart)
    await mountEditor({ chartId: 8 })
    expect(wrapper.find('[data-test="publish-notice"]').exists()).toBe(false)
  })
})

describe('visibility (#643, US-98)', () => {
  const dialog = () => wrapper.findComponent(VisibilityDialog)
  const button = () => wrapper.find('[data-test="set-visibility"]')
  const rename = (name: string) => wrapper.get('input[data-test="chart-name-input"]').setValue(name)
  async function click(test: string): Promise<void> {
    await wrapper.get(`[data-test="${test}"]`).trigger('click')
    await flushPromises()
  }

  it('is for a saved chart, and for ADMIN and the EDITOR who owns it', async () => {
    await mountEditor({ datasetId: 1 })
    expect(button().exists()).toBe(false)
    wrapper.unmount()
    await mountEditor({ chartId: 7 })
    expect(button().exists()).toBe(true)
    wrapper.unmount()
    await mountEditor({ chartId: 7 }, { ...currentUsers.EDITOR, id: 99 })
    expect(button().exists()).toBe(false)
  })

  it('a change keeps the draft, and the next save sends the new version', async () => {
    await mountEditor({ chartId: 7 })
    await rename('改过的名称')
    await click('set-visibility')
    dialog().vm.$emit('saved', { settings: { visibility: 'SPECIFIC_USERS', users: [{}], version: 4 }, previousVersion: 3 })
    await flushPromises()
    expect(dialog().exists()).toBe(false)
    expect(wrapper.get('[data-test="visibility"]').text()).toBe('指定 1 人')
    await click('save')
    expect(api.updateChart).toHaveBeenLastCalledWith(7, expect.objectContaining({ name: '改过的名称', version: 4 }))
  })

  it('somebody saved the chart before the change: the next save conflicts instead of overwriting that', async () => {
    await mountEditor({ chartId: 7 })
    await click('set-visibility')
    dialog().vm.$emit('saved', { settings: { visibility: 'ALL_USERS', users: [], version: 6 }, previousVersion: 5 })
    await flushPromises()
    await click('save')
    expect(api.updateChart).toHaveBeenLastCalledWith(7, expect.objectContaining({ version: 3 }))
  })

  it('cannot be opened while a save is under way', async () => {
    let finish!: (chart: typeof savedBarChart) => void
    api.updateChart.mockReturnValueOnce(new Promise((resolve) => { finish = resolve }))
    await mountEditor({ chartId: 7 })
    await click('save')
    expect(api.updateChart).toHaveBeenCalledOnce()
    expect(button().attributes('disabled')).toBeDefined()
    finish({ ...savedBarChart, version: 4 })
    await flushPromises()
    expect(button().attributes('disabled')).toBeUndefined()
  })

  it('without a datasource grant the owner can still open it, to narrow the range', async () => {
    api.getDataset.mockRejectedValue(new ApiError(403, { code: 'DATASOURCE_NOT_GRANTED', message: 'x' }))
    await mountEditor({ chartId: 7 })
    expect(wrapper.get('[data-test="not-granted"]').text()).toContain(NOT_GRANTED_NOTICE)
    expect(button().attributes('disabled')).toBeUndefined()
  })

  it('refused: said, and the draft stays', async () => {
    const refused = new ApiError(403, { code: 'RESOURCE_NOT_VISIBLE', message: 'x' })
    await mountEditor({ chartId: 7 })
    await rename('草稿')
    await click('set-visibility')
    dialog().vm.$emit('refused', refused)
    await flushPromises()
    expect(ui.handleApiError).toHaveBeenCalledWith(refused)
    expect(wrapper.get<HTMLInputElement>('input[data-test="chart-name-input"]').element.value).toBe('草稿')
  })

  it('a chart that is not visible says so in place, with a way back', async () => {
    api.getChart.mockRejectedValue(new ApiError(403, { code: 'RESOURCE_NOT_VISIBLE', message: '你没有权限查看这张图表' }))
    await mountEditor({ chartId: 7 })
    expect(wrapper.get('[data-test="not-visible"]').text()).toContain('无权查看此图表')
    expect(wrapper.get('.chart-editor__title').text()).toBe('编辑图表')
    expect(ui.handleApiError).not.toHaveBeenCalled()
    expect(ui.replace).not.toHaveBeenCalled()
    await click('not-visible-back')
    expect(ui.push).toHaveBeenCalledWith('/charts')
  })
})
