<script setup lang="ts">
// Dashboard view / edit page (PRD US-60～63, US-35, US-47, US-73, AC-01; all roles, 架构 §3.2):
// `/dashboards/:id` (view mode by default; `?mode=edit` for owner or ADMIN).
// - Independent per-chart fetching via DashboardChartCard (AbortController + ChartContainer).
// - Edit mode reuses DashboardGrid (12-col drag/resize), AddChartDialog, FilterConfigDialog,
//   useUnsavedGuard ("有未保存的修改"), and useConflictReload (409 VERSION_CONFLICT).
// - Consumes a one-time return from `/charts/new?dashboardId=<id>` (US-62).
// - Auto-recovers when chart data returns `ignoredFilterIds` or stale-filterId 400 (with loop guard).
// - "查看 SQL" on each card (US-94, 架构 §3.4): sends every filter that has a value, so the dialog can
//   name those not applying to the chart. Its response or error never triggers the auto-recovery above.
// - Clicking a chart filters the others (US-64, 架构 §3.4): the selections live here only, one per source
//   chart. In edit mode they are set aside: nothing can be clicked and no request carries them.
// - Saving filters or cross filters without a usage grant (US-95, 架构 §3.6): the refused ones are listed
//   by position and name, and the draft is kept.
import { computed, getCurrentInstance, onBeforeUnmount, reactive, ref, shallowReactive, shallowRef, watch } from 'vue'
import { onBeforeRouteUpdate, useRoute, useRouter } from 'vue-router'
import { ElAlert, ElButton, ElInput, ElMessage, ElTag } from 'element-plus'
import { getChart, getChartSql } from '../../api/endpoints/charts'
import {
  deleteDashboard,
  getDashboard,
  getDashboardChartSql,
  updateDashboard,
} from '../../api/endpoints/dashboards'
import { isAbortError, isApiError } from '../../api/errors'
import type {
  CellValue,
  ChartSummary,
  CrossFilterInput,
  CrossFilterSelection,
  Dashboard,
  DashboardChartSummary,
  DashboardCrossFilter,
  DashboardFilter,
  DashboardFilterId,
  DashboardLayoutItem,
  FilterValueInput,
  Id,
} from '../../api/types'
import { chartTypes, sameSelections } from '../../charts/index'
import ChartExportButton from '../../components/chart/ChartExportButton.vue'
import ViewSqlDialog, { type ViewSqlRequest } from '../../components/chart/ViewSqlDialog.vue'
import {
  activeFilterValues,
  AddChartDialog,
  appendChartToLayout,
  areFiltersEqual,
  areLayoutsEqual,
  chartFilterValuesForChart,
  cloneFilters,
  cloneLayout,
  CrossFilterBar,
  CrossFilterDialog,
  crossFiltersForChart,
  crossFiltersForSql,
  DashboardChartCard,
  DashboardGrid,
  describeSelections,
  FilterBar,
  FilterConfigDialog,
  initialFilterValueMap,
  isCrossFilterActive,
  layoutForSave,
  locateSaveErrors,
  MAX_CROSS_FILTER_SOURCES,
  pruneExcludedChartIds,
  reconcileFilterValueMap,
  reconcileSelections,
  removeChartFromLayout,
  validateLayout,
  type ChartFrame,
  type ChartSelection,
  type CrossFilterTag,
  type StaleFiltersEvent,
} from '../../components/dashboard'
import { useUnsavedGuard } from '../../components/sql/useUnsavedGuard'
import { useConflictReload } from '../../composables/useConflictReload'
import { useFieldErrors } from '../../composables/useFieldErrors'
import { takeReturnedChart } from '../../router/chartReturn'
import { useAuthStore } from '../../stores/auth'
import { DASHBOARD_PUBLISH_NOTICE } from '../../utils/datasourceAccess'
import { formatDateTime } from '../../utils/format'
import { handleApiError, showErrorToast } from '../../utils/handleError'
import { checkDescription, checkName, DESCRIPTION_MAX, NAME_MAX } from '../datasources/validation'
import { confirmDeleteDashboard, explainDashboardDeleteError } from './dashboardLabels'

function chartTypeLabel(chartId: Id): string {
  const type = chartSummaryMap.value.get(chartId)?.chartType
  if (!type) return ''
  return chartTypes.has(type) ? chartTypes.get(type).label : type
}

const props = defineProps<{ dashboardId: number }>()

const LIST_ROUTE = '/dashboards'

type MetaErrorPath = 'name' | 'description'

const route = useRoute()
const router = useRouter()
const auth = useAuthStore()
const { fieldErrors: serverErrors, onFieldErrors, clearFieldErrors } = useFieldErrors(
  (p): p is MetaErrorPath => p === 'name' || p === 'description',
)

const dashboard = shallowRef<Dashboard | null>(null)
const loading = ref(false)
const saving = ref(false)
const deleting = ref(false)
const isEditing = ref(false)
const saveError = ref<string | null>(null)
/** What the backend refused in the last save, one line per filter or chart. Kept while it is being fixed. */
const refusedItems = ref<string[]>([])

// Editable drafts (only used while `isEditing` is true).
const draftName = ref('')
const draftDescription = ref('')
const draftLayout = ref<DashboardLayoutItem[]>([])
const draftFilters = ref<DashboardFilter[]>([])
/** Summaries of charts added in edit mode before saving, keyed by chartId. */
const draftChartMap = reactive(new Map<Id, DashboardChartSummary>())

// Runtime filter values (in memory only; never persisted to URL, PRD US-63).
const filterValues = shallowRef(new Map<DashboardFilterId, CellValue[]>())

// What is selected on each source chart, in the order of the clicks (in memory only, US-64).
const chartSelections = shallowRef<ReadonlyMap<Id, ChartSelection>>(new Map())

/** What each card shows now. Raw values: chart results can be large. */
const chartFrames = shallowReactive(new Map<Id, ChartFrame>())

// Per-chart manual refresh counters.
const chartRefreshKeys = reactive<Record<number, number>>({})

// Modal visibility.
const addChartOpen = ref(false)
const filterConfigOpen = ref(false)
/** The chart whose cross filter dialog is open. */
const crossFilterChartId = ref<Id | null>(null)
const viewSqlRequest = shallowRef<ViewSqlRequest | null>(null)

let loadController: AbortController | null = null
let disposed = false

// Anti-infinite-loop state for the auto-reload after the filter or cross filter configuration changed.
let staleReloadController: AbortController | null = null
let staleReloadedVersion: number | null = null

const canEdit = computed(() => dashboard.value !== null && auth.can('dashboard.edit', dashboard.value))
const canViewSql = computed(() => auth.can('chart.viewSql'))
const canDelete = computed(() => dashboard.value !== null && auth.can('dashboard.delete', dashboard.value))
const canChangeDraft = computed(() => isEditing.value && canEdit.value && !saving.value)

const activeLayout = computed<DashboardLayoutItem[]>(() =>
  isEditing.value ? draftLayout.value : (dashboard.value?.layout ?? []),
)

const persistedChartIds = computed<ReadonlySet<Id>>(
  () => new Set((dashboard.value?.layout ?? []).map((item) => item.chartId)),
)

const chartSummaryMap = computed<Map<Id, DashboardChartSummary>>(() => {
  const map = new Map<Id, DashboardChartSummary>()
  for (const c of dashboard.value?.charts ?? []) {
    map.set(c.id, c)
  }
  if (isEditing.value) {
    for (const [id, c] of draftChartMap.entries()) {
      if (!map.has(id)) map.set(id, c)
    }
  }
  return map
})

// Older servers omit accessible for every visible chart.
function canAccessChart(chartId: Id): boolean {
  return chartSummaryMap.value.get(chartId)?.accessible !== false
}

const activeCharts = computed<DashboardChartSummary[]>(() => {
  const map = chartSummaryMap.value
  const out: DashboardChartSummary[] = []
  for (const item of activeLayout.value) {
    const summary = map.get(item.chartId)
    if (summary) out.push(summary)
  }
  return out
})

const activeLayoutChartIds = computed<ReadonlySet<Id>>(
  () => new Set(activeLayout.value.map((i) => i.chartId)),
)

const hasDraftFilterChanges = computed(() =>
  isEditing.value && dashboard.value !== null && !areFiltersEqual(draftFilters.value, dashboard.value.filters),
)

/** Saving publishes the values of the filter fields and any slice of the charts (US-95). Stopped cross
 * filters count: they may come back by themselves. */
const publishesConditions = computed(
  () => isEditing.value && (draftFilters.value.length > 0 || draftLayout.value.some((item) => item.crossFilter)),
)

const isDirty = computed(() => {
  if (!isEditing.value || !dashboard.value) return false
  const saved = dashboard.value
  if (draftName.value.trim() !== saved.name) return true
  const draftDesc = draftDescription.value.trim() || null
  const savedDesc = saved.description ?? null
  if (draftDesc !== savedDesc) return true
  if (!areLayoutsEqual(draftLayout.value, saved.layout)) return true
  return hasDraftFilterChanges.value
})

const localNameError = computed(() => (isEditing.value ? checkName(draftName.value) : null))
const localDescriptionError = computed(() =>
  isEditing.value ? checkDescription(draftDescription.value.trim()) : null,
)
const nameError = computed(() => localNameError.value ?? serverErrors.value.name)
const descriptionError = computed(() => localDescriptionError.value ?? serverErrors.value.description)

watch([draftName, draftDescription], () => {
  clearFieldErrors()
  saveError.value = null
})

const unsavedGuard = useUnsavedGuard({ dirty: isDirty })

// Guard same-route query transitions (e.g. browser Back leaving `?mode=edit` while dirty).
const instance = getCurrentInstance()
if (instance?.appContext.config.globalProperties.$router) {
  onBeforeRouteUpdate(async (to, from) => {
    const leavingEdit = from.query.mode === 'edit' && to.query.mode !== 'edit'
    const switchingDashboard = to.params.id !== from.params.id
    if (leavingEdit || switchingDashboard) {
      return unsavedGuard.confirmCanLeave()
    }
    return true
  })
}

function initDraftsFrom(d: Dashboard): void {
  draftName.value = d.name
  draftDescription.value = d.description ?? ''
  draftLayout.value = cloneLayout(d.layout)
  draftFilters.value = cloneFilters(d.filters)
  draftChartMap.clear()
  for (const c of d.charts) {
    draftChartMap.set(c.id, c)
  }
  crossFilterChartId.value = null
  clearFieldErrors()
  saveError.value = null
  refusedItems.value = []
}

function applyDashboard(loaded: Dashboard, options: { resetFilterValues?: boolean; bumpRefresh?: boolean } = {}): void {
  const prevFilters = dashboard.value?.filters ?? []
  dashboard.value = loaded
  if (options.resetFilterValues) {
    filterValues.value = initialFilterValueMap(loaded.filters)
  } else {
    filterValues.value = reconcileFilterValueMap(prevFilters, loaded.filters, filterValues.value)
  }
  chartSelections.value = reconcileSelections(chartSelections.value, loaded.layout)
  if (isEditing.value) {
    initDraftsFrom(loaded)
  }
  if (options.bumpRefresh) {
    bumpAllChartsRefresh(loaded.layout)
  }
}

function bumpAllChartsRefresh(layout: readonly DashboardLayoutItem[] = activeLayout.value): void {
  for (const item of layout) {
    chartRefreshKeys[item.chartId] = (chartRefreshKeys[item.chartId] ?? 0) + 1
  }
}

function bumpChartRefresh(chartId: Id): void {
  chartRefreshKeys[chartId] = (chartRefreshKeys[chartId] ?? 0) + 1
}

function filterValuesForChart(chartId: Id): FilterValueInput[] {
  const summary = chartSummaryMap.value.get(chartId)
  if (!summary) return []
  // The data endpoint resolves values against the saved dashboard, even in edit mode.
  return chartFilterValuesForChart(dashboard.value?.filters ?? [], filterValues.value, summary)
}

// ---- Cross filtering (US-64) ----

/** The selections in effect: none in edit mode. */
const activeSelections = computed<ChartSelection[]>(() =>
  isEditing.value ? [] : [...chartSelections.value.values()],
)

/** Some chart can be clicked: the bar has its place even before the first click. */
const showCrossFilterBar = computed(
  () => !isEditing.value && (dashboard.value?.layout ?? []).some((item) => isCrossFilterActive(item.crossFilter)),
)

const crossFilterTags = computed<CrossFilterTag[]>(() =>
  activeSelections.value.map(({ sourceChartId, selections, label }) => {
    const frame = chartFrames.get(sourceChartId)
    const name = chartSummaryMap.value.get(sourceChartId)?.name ?? `图表 #${sourceChartId}`
    return {
      sourceChartId,
      text: `${label}（来自：${name}）`,
      missing:
        frame !== undefined &&
        chartTypes.has(frame.spec.chartType) &&
        !chartTypes.showsSelection(frame.spec, frame.result, selections),
    }
  }),
)

function crossFiltersOf(chartId: Id): CrossFilterInput[] {
  return crossFiltersForChart(activeSelections.value, dashboard.value?.layout ?? [], chartSummaryMap.value, chartId)
}

function selectionOf(chartId: Id): CrossFilterSelection[] | null {
  return isEditing.value ? null : (chartSelections.value.get(chartId)?.selections ?? null)
}

function onChartFrame(chartId: Id, frame: ChartFrame | null): void {
  if (frame) chartFrames.set(chartId, frame)
  else chartFrames.delete(chartId)
}

/** Selects a part of a chart instead of the one selected before; the same part again cancels it. */
function onPointSelect(sourceChartId: Id, selections: CrossFilterSelection[]): void {
  if (isEditing.value) return
  const current = chartSelections.value.get(sourceChartId)
  if (current && sameSelections(current.selections, selections)) {
    clearSelections([sourceChartId])
    return
  }
  if (!current && chartSelections.value.size >= MAX_CROSS_FILTER_SOURCES) {
    ElMessage.warning(`最多在 ${MAX_CROSS_FILTER_SOURCES} 张图表上同时选择，请先取消一个`)
    return
  }
  const label = describeSelections(selections, chartFrames.get(sourceChartId)?.result.columns ?? [])
  chartSelections.value = new Map(chartSelections.value).set(sourceChartId, { sourceChartId, selections, label })
}

/** Whether there was anything to clear. */
function clearSelections(sourceChartIds: readonly Id[]): boolean {
  const next = new Map(chartSelections.value)
  const cleared = sourceChartIds.filter((id) => next.delete(id)).length > 0
  if (cleared) chartSelections.value = next
  return cleared
}

const crossFilterChart = computed<DashboardChartSummary | null>(() =>
  canChangeDraft.value && crossFilterChartId.value !== null
    ? (chartSummaryMap.value.get(crossFilterChartId.value) ?? null)
    : null,
)

const crossFilterDraft = computed<DashboardCrossFilter | null>(
  () => draftLayout.value.find((item) => item.chartId === crossFilterChartId.value)?.crossFilter ?? null,
)

function crossFilterButton(item: DashboardLayoutItem): { text: string; type?: 'primary' | 'warning' } {
  if (!item.crossFilter) return { text: '联动' }
  return item.crossFilter.stale ? { text: '联动：已停用', type: 'warning' } : { text: '联动：开', type: 'primary' }
}

function openCrossFilter(chartId: Id): void {
  if (canChangeDraft.value) crossFilterChartId.value = chartId
}

const savedCrossFilter = computed<DashboardCrossFilter | null>(
  () => dashboard.value?.layout.find((item) => item.chartId === crossFilterChartId.value)?.crossFilter ?? null,
)

function onCrossFilterUpdate(crossFilter: DashboardCrossFilter | null): void {
  const chartId = crossFilterChartId.value
  if (!canChangeDraft.value || chartId === null) return
  draftLayout.value = draftLayout.value.map((item) => (item.chartId === chartId ? { ...item, crossFilter } : item))
}

async function stripEditQuery(): Promise<void> {
  await unsavedGuard.runWithoutGuard(() =>
    router.replace({ path: `/dashboards/${props.dashboardId}`, query: {} }),
  )
}

/** Shows why a save failed; whether it was about filters or charts that were sent. */
function showSaveError(e: unknown, sent: { layout: DashboardLayoutItem[]; filters: DashboardFilter[] }): boolean {
  handleApiError(e, {
    onFieldErrors: (errors, err) => {
      const { located, rest } = locateSaveErrors(
        errors,
        sent,
        (id) => chartSummaryMap.value.get(id)?.name ?? `图表 #${id}`,
      )
      refusedItems.value = located
      onFieldErrors(rest, err)
    },
  })
  return refusedItems.value.length > 0
}

/**
 * Handles US-62 return from `/charts/new?dashboardId=<id>`: appends the newly created chart
 * at the bottom and auto-saves the dashboard once with its current `version`.
 */
async function handleAppendNewChart(loaded: Dashboard, chartId: Id): Promise<void> {
  const appended = appendChartToLayout(loaded.layout, chartId)
  if (!appended.ok) {
    ElMessage.warning(appended.message)
    return
  }
  draftLayout.value = appended.layout
  saving.value = true
  const body = {
    name: loaded.name,
    description: loaded.description ?? null,
    layout: layoutForSave(appended.layout),
    filters: loaded.filters,
    version: loaded.version,
  }
  try {
    const saved = await updateDashboard(loaded.id, body)
    if (disposed || props.dashboardId !== loaded.id) return
    cancelStaleFilterReload()
    applyDashboard(saved)
    ElMessage.success('已创建图表并添加到仪表盘')
  } catch (e) {
    if (disposed || props.dashboardId !== loaded.id) return
    if (isApiError(e) && e.code === 'VERSION_CONFLICT') {
      // Keep the appended item in the unsaved draft and let ConflictDialog guide recovery.
      handleApiError(e)
      return
    }
    const kept = showSaveError(e, body) && (await keepRefusedChart(chartId))
    if (kept || disposed || props.dashboardId !== loaded.id) return
    if (refusedItems.value.length > 0) {
      // The list goes by the draft, which loses the chart: say once why it was not added.
      showErrorToast({
        message: `新图表没有加到仪表盘。${refusedItems.value.join('；')}`,
        requestId: isApiError(e) ? e.requestId : undefined,
      })
      refusedItems.value = []
    }
    draftLayout.value = cloneLayout(loaded.layout)
  } finally {
    saving.value = false
  }
}

/** The refused chart stays in the draft if its summary can be read: the dialogs need it to exclude the chart. */
async function keepRefusedChart(chartId: Id): Promise<boolean> {
  try {
    addDraftChart(await getChart(chartId))
    return true
  } catch (e) {
    handleApiError(e)
    return false
  }
}

async function load(options: { resetFilterValues?: boolean; bumpRefresh?: boolean } = {}): Promise<void> {
  loadController?.abort()
  cancelStaleFilterReload()
  const c = new AbortController()
  loadController = c
  loading.value = true
  saveError.value = null
  clearFieldErrors()

  const id = props.dashboardId
  const wantsEdit = route.query.mode === 'edit'
  const appendChartId = wantsEdit ? takeReturnedChart(id) : undefined

  try {
    const loaded = await getDashboard(id, c.signal)
    if (disposed || loadController !== c) return

    const mayEdit = auth.can('dashboard.edit', loaded)

    if (wantsEdit) {
      if (mayEdit) {
        isEditing.value = true
        applyDashboard(loaded, {
          resetFilterValues: options.resetFilterValues ?? true,
          bumpRefresh: options.bumpRefresh,
        })
        if (appendChartId !== undefined && loaded.id === id && route.query.mode === 'edit') {
          await handleAppendNewChart(loaded, appendChartId)
        }
      } else {
        isEditing.value = false
        applyDashboard(loaded, {
          resetFilterValues: options.resetFilterValues ?? true,
          bumpRefresh: options.bumpRefresh,
        })
        await stripEditQuery()
        ElMessage.warning(
          appendChartId !== undefined
            ? '无权编辑该仪表盘，图表已保存至图表列表'
            : '无权编辑该仪表盘，已切换为查看模式',
        )
      }
    } else {
      isEditing.value = false
      applyDashboard(loaded, {
        resetFilterValues: options.resetFilterValues ?? true,
        bumpRefresh: options.bumpRefresh,
      })
    }
  } catch (e) {
    if (disposed || loadController !== c || isAbortError(e)) return
    if (isApiError(e) && e.code === 'UNAUTHENTICATED') return
    handleApiError(e)
    void unsavedGuard.runWithoutGuard(() => router.replace(LIST_ROUTE))
  } finally {
    if (loadController === c) loading.value = false
  }
}

async function reloadFromServer(): Promise<void> {
  await load({ resetFilterValues: false, bumpRefresh: true })
}

// PRD §2.7 / US-73: "重新加载（放弃我的修改）" reloads the latest server dashboard.
useConflictReload(() => reloadFromServer())

watch(
  () => props.dashboardId,
  () => {
    dashboard.value = null
    viewSqlRequest.value = null
    chartSelections.value = new Map()
    isEditing.value = false
    draftChartMap.clear()
    void load({ resetFilterValues: true })
  },
  { immediate: true },
)

// React to in-page `?mode=edit` changes after initial load.
watch(
  () => route.query.mode,
  (mode) => {
    const current = dashboard.value
    if (!current || loading.value) return
    if (mode === 'edit') {
      if (!auth.can('dashboard.edit', current)) {
        void stripEditQuery()
        ElMessage.warning('无权编辑该仪表盘，已切换为查看模式')
        return
      }
      if (!isEditing.value) {
        initDraftsFrom(current)
        isEditing.value = true
      }
    } else if (isEditing.value) {
      isEditing.value = false
      draftChartMap.clear()
    }
  },
)

onBeforeUnmount(() => {
  disposed = true
  loadController?.abort()
  loadController = null
  cancelStaleFilterReload()
})

// ---- Edit mode actions ----

function enterEdit(): void {
  if (!dashboard.value || !canEdit.value || saving.value) return
  initDraftsFrom(dashboard.value)
  isEditing.value = true
  void router.replace({ path: `/dashboards/${dashboard.value.id}`, query: { mode: 'edit' } })
}

async function exitEdit(): Promise<void> {
  if (!canChangeDraft.value) return
  const ok = await unsavedGuard.confirmCanLeave()
  if (!ok || !canChangeDraft.value) return
  isEditing.value = false
  draftChartMap.clear()
  clearFieldErrors()
  saveError.value = null
  refusedItems.value = []
  await stripEditQuery()
}

function onLayoutUpdate(next: DashboardLayoutItem[]): void {
  if (!canChangeDraft.value) return
  draftLayout.value = next
}

function onRemoveChart(chartId: Id): void {
  if (!canChangeDraft.value) return
  draftLayout.value = removeChartFromLayout(draftLayout.value, chartId)
  draftFilters.value = pruneExcludedChartIds(
    draftFilters.value,
    new Set(draftLayout.value.map((i) => i.chartId)),
  )
}

function addDraftChart(chart: ChartSummary): void {
  draftChartMap.set(chart.id, {
    id: chart.id,
    accessible: true,
    visibility: chart.visibility,
    name: chart.name,
    chartType: chart.chartType,
    datasetId: chart.datasetId,
    ownerId: chart.ownerId,
    ownerName: chart.ownerName,
  })
}

function onAddExistingChart(chart: ChartSummary): void {
  if (!canChangeDraft.value) return
  const res = appendChartToLayout(draftLayout.value, chart.id)
  if (!res.ok) {
    ElMessage.warning(res.message)
    return
  }
  addDraftChart(chart)
  draftLayout.value = res.layout
  ElMessage.success(`已添加「${chart.name}」`)
}

function openAddChart(): void {
  if (canChangeDraft.value) addChartOpen.value = true
}

function openFilterConfig(): void {
  if (canChangeDraft.value) filterConfigOpen.value = true
}

function openCreateChart(): void {
  if (!dashboard.value || !canChangeDraft.value) return
  void router.push({ path: '/charts/new', query: { dashboardId: String(dashboard.value.id) } })
}

function onSaveFilters(nextFilters: DashboardFilter[]): void {
  if (!canChangeDraft.value) return
  draftFilters.value = cloneFilters(nextFilters)
  filterConfigOpen.value = false
}

async function save(): Promise<void> {
  const current = dashboard.value
  if (!current || !canChangeDraft.value) return
  if (localNameError.value || localDescriptionError.value) return

  const layoutErrors = validateLayout(draftLayout.value)
  if (layoutErrors.length > 0) {
    saveError.value = layoutErrors[0].message
    return
  }

  const name = draftName.value.trim()
  const description = draftDescription.value.trim()
  const filtersChanged = hasDraftFilterChanges.value
  const sanitizedFilters = pruneExcludedChartIds(
    draftFilters.value,
    new Set(draftLayout.value.map((i) => i.chartId)),
  )

  saving.value = true
  addChartOpen.value = false
  filterConfigOpen.value = false
  crossFilterChartId.value = null
  saveError.value = null
  refusedItems.value = []
  clearFieldErrors()
  const body = {
    name,
    description: description === '' ? null : description,
    layout: layoutForSave(draftLayout.value),
    filters: sanitizedFilters,
    version: current.version,
  }
  try {
    const saved = await updateDashboard(current.id, body)
    if (disposed || props.dashboardId !== current.id) return
    cancelStaleFilterReload()
    isEditing.value = false
    draftChartMap.clear()
    applyDashboard(saved, { bumpRefresh: filtersChanged })
    await stripEditQuery()
    ElMessage.success('已保存')
  } catch (e) {
    if (disposed || props.dashboardId !== current.id) return
    showSaveError(e, body)
    if (isApiError(e) && e.code === 'NOT_FOUND') {
      void unsavedGuard.runWithoutGuard(() => router.replace(LIST_ROUTE))
    }
  } finally {
    saving.value = false
  }
}

async function removeDashboard(): Promise<void> {
  const current = dashboard.value
  if (!current || deleting.value || !canDelete.value) return
  if (!(await confirmDeleteDashboard(current.name))) return
  deleting.value = true
  try {
    await deleteDashboard(current.id)
    ElMessage.success(`已删除「${current.name}」`)
    void unsavedGuard.runWithoutGuard(() => router.push(LIST_ROUTE))
  } catch (e) {
    if (explainDashboardDeleteError(e) === 'gone') {
      void unsavedGuard.runWithoutGuard(() => router.push(LIST_ROUTE))
    }
  } finally {
    deleting.value = false
  }
}

// ---- Auto-recovery from a changed configuration: filters (ignoredFilterIds / 400 VALIDATION_FAILED /
// 404 DASHBOARD_FILTER) and cross filters (ignoredCrossFilterChartIds / 400 VALIDATION_FAILED) ----

function cancelStaleFilterReload(): void {
  staleReloadController?.abort()
  staleReloadController = null
  staleReloadedVersion = null
}

function recoverStaleFilters(_event?: StaleFiltersEvent | DashboardFilterId): void {
  void _event
  void reloadChangedConfig('筛选配置已变化，正在刷新仪表盘')
}

function recoverStaleCrossFilters(sourceChartIds: Id[]): void {
  // A chart's dimensions can change without a new dashboard version, so the version must not block
  // this reload. It cannot loop: it takes a selection that was still there, and those come from clicks.
  const cleared = clearSelections(sourceChartIds)
  void reloadChangedConfig('联动配置已变化，已取消相关的选择，正在刷新仪表盘', cleared)
}

async function reloadChangedConfig(notice: string, sameVersionAgain = false): Promise<void> {
  const current = dashboard.value
  if (!current || staleReloadController || saving.value) return

  if (isEditing.value && isDirty.value) {
    ElMessage.warning('筛选配置已在服务端变化，请保存或重新加载仪表盘')
    return
  }

  // Loop guard: allow at most one automatic reload per dashboard version.
  if (!sameVersionAgain && staleReloadedVersion === current.version) {
    return
  }

  const c = new AbortController()
  staleReloadController = c
  staleReloadedVersion = current.version
  ElMessage.info(notice)
  try {
    const loaded = await getDashboard(current.id, c.signal)
    if (disposed || staleReloadController !== c || dashboard.value !== current) return
    if (isDirty.value || saving.value) {
      staleReloadedVersion = null
      return
    }
    if (loaded.version !== current.version) {
      staleReloadedVersion = null
    }
    applyDashboard(loaded, { bumpRefresh: true })
  } catch (e) {
    if (disposed || staleReloadController !== c || dashboard.value !== current || isAbortError(e)) return
    staleReloadedVersion = null
    handleApiError(e)
  } finally {
    if (staleReloadController === c) staleReloadController = null
  }
}

function backToList(): void {
  if (saving.value) return
  void router.push(LIST_ROUTE)
}

function openViewSql(chartId: Id): void {
  const current = dashboard.value
  if (!current || !canViewSql.value) return
  const chartName = chartSummaryMap.value.get(chartId)?.name ?? undefined
  if (!persistedChartIds.value.has(chartId)) {
    // Not on the saved dashboard yet: same source as the card's data request.
    viewSqlRequest.value = { chartName, load: (signal) => getChartSql(chartId, signal) }
    return
  }
  const values = activeFilterValues(current.filters, filterValues.value)
  const crossFilters = crossFiltersForSql(activeSelections.value, chartId)
  const body = { filterValues: values, ...(crossFilters.length > 0 ? { crossFilters } : {}) }
  viewSqlRequest.value = {
    chartName,
    filters: current.filters,
    charts: current.charts,
    load: (signal) => getDashboardChartSql(current.id, chartId, body, signal),
  }
}

function openChartDetail(chartId: Id): void {
  void router.push(`/charts/${chartId}`)
}
</script>

<template>
  <section
    class="dashboard-view"
    data-test="dashboard-view"
    :data-mode="isEditing ? 'edit' : 'view'"
  >
    <header class="dashboard-view__head">
      <el-button
        link
        :disabled="saving"
        data-test="back"
        @click="backToList"
      >
        ← 仪表盘
      </el-button>

      <template v-if="dashboard">
        <template v-if="!isEditing">
          <h2
            class="dashboard-view__title"
            data-test="title"
          >
            {{ dashboard.name }}
          </h2>
          <span class="dashboard-view__spacer" />
          <el-button
            size="small"
            data-test="refresh-all"
            @click="bumpAllChartsRefresh()"
          >
            刷新
          </el-button>
          <el-button
            v-if="canEdit"
            type="primary"
            size="small"
            data-test="enter-edit"
            @click="enterEdit"
          >
            编辑
          </el-button>
          <el-button
            v-if="canDelete"
            type="danger"
            plain
            size="small"
            :loading="deleting"
            :disabled="deleting"
            data-test="delete-dashboard"
            @click="removeDashboard"
          >
            删除
          </el-button>
        </template>

        <template v-else>
          <el-tag
            type="warning"
            size="small"
            data-test="edit-badge"
          >
            编辑模式
          </el-tag>
          <span class="dashboard-view__spacer" />
          <el-button
            size="small"
            :disabled="!canChangeDraft"
            data-test="add-chart"
            @click="openAddChart"
          >
            添加图表
          </el-button>
          <el-button
            size="small"
            :disabled="!canChangeDraft"
            data-test="new-chart"
            @click="openCreateChart"
          >
            新建图表
          </el-button>
          <el-button
            size="small"
            :disabled="!canChangeDraft"
            data-test="config-filters"
            @click="openFilterConfig"
          >
            配置筛选器
          </el-button>
          <el-button
            size="small"
            :disabled="!canChangeDraft"
            data-test="exit-edit"
            @click="exitEdit"
          >
            退出编辑
          </el-button>
          <el-button
            type="primary"
            size="small"
            :loading="saving"
            :disabled="!canChangeDraft || Boolean(localNameError) || Boolean(localDescriptionError)"
            data-test="save-dashboard"
            @click="save"
          >
            保存
          </el-button>
        </template>
      </template>
    </header>

    <el-alert
      v-if="saveError"
      type="error"
      show-icon
      :title="saveError"
      data-test="save-error"
      @close="saveError = null"
    />

    <el-alert
      v-if="isEditing && refusedItems.length > 0"
      type="error"
      show-icon
      title="仪表盘没有保存，页面上的修改还在。请处理下面的问题后再保存："
      data-test="refused-items"
      @close="refusedItems = []"
    >
      <ul class="dashboard-view__refused">
        <li
          v-for="(text, i) in refusedItems"
          :key="i"
          data-test="refused-item"
        >
          {{ text }}
        </li>
      </ul>
    </el-alert>

    <el-alert
      v-if="publishesConditions"
      type="warning"
      :closable="false"
      show-icon
      :title="DASHBOARD_PUBLISH_NOTICE"
      data-test="publish-notice"
    />

    <p
      v-if="loading && !dashboard"
      class="dashboard-view__loading"
      data-test="loading"
    >
      加载中…
    </p>

    <template v-else-if="dashboard">
      <div
        v-if="isEditing"
        class="dashboard-view__edit-meta"
        data-test="edit-meta"
      >
        <label class="dashboard-view__meta-field">
          <span class="dashboard-view__meta-label">名称</span>
          <span class="dashboard-view__meta-control">
            <el-input
              :model-value="draftName"
              :disabled="!canChangeDraft"
              size="small"
              :maxlength="NAME_MAX"
              placeholder="输入仪表盘名称"
              aria-label="仪表盘名称"
              data-test="edit-name-input"
              @update:model-value="canChangeDraft && (draftName = $event)"
            />
            <span
              v-if="nameError"
              class="dashboard-view__field-error"
              data-test="error-name"
            >{{ nameError }}</span>
          </span>
        </label>
        <label class="dashboard-view__meta-field dashboard-view__meta-field--desc">
          <span class="dashboard-view__meta-label">描述</span>
          <span class="dashboard-view__meta-control">
            <el-input
              :model-value="draftDescription"
              :disabled="!canChangeDraft"
              size="small"
              :maxlength="DESCRIPTION_MAX"
              placeholder="描述（可选）"
              aria-label="仪表盘描述"
              data-test="edit-description-input"
              @update:model-value="canChangeDraft && (draftDescription = $event)"
            />
            <span
              v-if="descriptionError"
              class="dashboard-view__field-error"
              data-test="error-description"
            >{{ descriptionError }}</span>
          </span>
        </label>
      </div>

      <template v-else>
        <p
          v-if="dashboard.description"
          class="dashboard-view__description"
          data-test="description"
        >
          {{ dashboard.description }}
        </p>
        <dl
          class="dashboard-view__meta"
          data-test="meta"
        >
          <dt>所有者</dt>
          <dd data-test="meta-owner">
            {{ dashboard.ownerName }}
          </dd>
          <dt>更新时间</dt>
          <dd data-test="meta-updated">
            {{ formatDateTime(dashboard.updatedAt) }}
          </dd>
        </dl>
      </template>

      <el-alert
        v-if="hasDraftFilterChanges"
        type="info"
        :closable="false"
        show-icon
        title="筛选配置将在保存仪表盘后生效"
        data-test="draft-filter-notice"
      />
      <filter-bar
        v-model="filterValues"
        :dashboard-id="dashboard.id"
        :filters="dashboard.filters"
        :editable="canChangeDraft"
        @stale-filter="recoverStaleFilters"
        @configure="openFilterConfig"
      />

      <cross-filter-bar
        v-if="showCrossFilterBar"
        :tags="crossFilterTags"
        @remove="clearSelections([$event])"
      />

      <dashboard-grid
        :model-value="activeLayout"
        :editable="canChangeDraft"
        @update:model-value="onLayoutUpdate"
        @remove="onRemoveChart"
      >
        <template #empty>
          <div
            class="dashboard-view__empty"
            data-test="dashboard-empty"
          >
            <p>{{ isEditing ? '还没有图表，点击下方按钮添加或新建图表' : '该仪表盘还没有图表' }}</p>
            <div
              v-if="isEditing"
              class="dashboard-view__empty-actions"
            >
              <el-button
                type="primary"
                size="small"
                :disabled="!canChangeDraft"
                data-test="empty-add-chart"
                @click="openAddChart"
              >
                添加图表
              </el-button>
              <el-button
                size="small"
                :disabled="!canChangeDraft"
                data-test="empty-new-chart"
                @click="openCreateChart"
              >
                新建图表
              </el-button>
            </div>
            <el-button
              v-else-if="canEdit"
              type="primary"
              size="small"
              data-test="empty-enter-edit"
              @click="enterEdit"
            >
              进入编辑
            </el-button>
          </div>
        </template>

        <template #header="{ item, remove }">
          <div class="dashboard-view__card-title">
            <span
              class="dashboard-view__card-name"
              :data-test="`card-title-${item.chartId}`"
            >
              {{ chartSummaryMap.get(item.chartId)?.name ?? `图表 #${item.chartId}` }}
            </span>
            <el-tag
              v-if="chartSummaryMap.get(item.chartId)?.chartType"
              class="dashboard-view__card-type"
              size="small"
              type="info"
            >
              {{ chartTypeLabel(item.chartId) }}
            </el-tag>
            <el-tag
              v-if="isEditing && !persistedChartIds.has(item.chartId)"
              size="small"
              type="warning"
              :data-test="`card-unsaved-${item.chartId}`"
            >
              未保存
            </el-tag>
          </div>
          <div class="dashboard-view__card-actions">
            <template v-if="canAccessChart(item.chartId)">
              <el-button
                link
                size="small"
                :data-test="`card-refresh-${item.chartId}`"
                @click="bumpChartRefresh(item.chartId)"
              >
                刷新
              </el-button>
              <chart-export-button
                v-if="!isEditing"
                :key="dashboard.id"
                :chart-id="item.chartId"
                :dashboard-id="dashboard.id"
                :request="chartFrames.get(item.chartId)?.request"
              />
              <el-button
                v-if="canViewSql"
                link
                size="small"
                :data-test="`card-view-sql-${item.chartId}`"
                @click="openViewSql(item.chartId)"
              >
                查看 SQL
              </el-button>
              <el-button
                v-if="!isEditing"
                link
                size="small"
                type="primary"
                :data-test="`card-open-${item.chartId}`"
                @click="openChartDetail(item.chartId)"
              >
                详情
              </el-button>
              <el-button
                v-if="isEditing"
                link
                size="small"
                :type="crossFilterButton(item).type"
                :disabled="!canChangeDraft"
                :data-test="`card-cross-filter-${item.chartId}`"
                @click="openCrossFilter(item.chartId)"
              >
                {{ crossFilterButton(item).text }}
              </el-button>
            </template>
            <el-button
              v-if="isEditing"
              link
              size="small"
              type="danger"
              :disabled="!canChangeDraft"
              :data-test="`card-remove-${item.chartId}`"
              @click="remove"
            >
              移除
            </el-button>
          </div>
        </template>

        <template #content="{ item }">
          <span v-if="!canAccessChart(item.chartId)">无权查看</span>
          <dashboard-chart-card
            v-else
            :dashboard-id="dashboard.id"
            :chart-id="item.chartId"
            :filter-values="filterValuesForChart(item.chartId)"
            :cross-filters="crossFiltersOf(item.chartId)"
            :selectable="!isEditing && isCrossFilterActive(item.crossFilter)"
            :selected="selectionOf(item.chartId)"
            :cross-filter-stale="Boolean(item.crossFilter?.stale)"
            :persisted="persistedChartIds.has(item.chartId)"
            :refresh-key="chartRefreshKeys[item.chartId] ?? 0"
            @stale-filters="recoverStaleFilters"
            @stale-cross-filters="recoverStaleCrossFilters"
            @point-select="onPointSelect(item.chartId, $event)"
            @frame="onChartFrame(item.chartId, $event)"
          />
        </template>
      </dashboard-grid>

      <add-chart-dialog
        :visible="addChartOpen"
        :existing-chart-ids="activeLayoutChartIds"
        @add="onAddExistingChart"
        @close="addChartOpen = false"
      />

      <filter-config-dialog
        :visible="filterConfigOpen"
        :filters="draftFilters"
        :charts="activeCharts"
        :layout-chart-ids="activeLayoutChartIds"
        @save="onSaveFilters"
        @close="filterConfigOpen = false"
      />

      <cross-filter-dialog
        :chart="crossFilterChart"
        :cross-filter="crossFilterDraft"
        :saved-cross-filter="savedCrossFilter"
        :frame="crossFilterChart ? (chartFrames.get(crossFilterChart.id) ?? null) : null"
        :charts="activeCharts"
        @update="onCrossFilterUpdate"
        @close="crossFilterChartId = null"
      />

      <view-sql-dialog
        :request="viewSqlRequest"
        @close="viewSqlRequest = null"
      />
    </template>
  </section>
</template>

<style scoped>
.dashboard-view {
  display: flex;
  flex-direction: column;
  gap: 12px;
}

.dashboard-view__head {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 10px;
}

.dashboard-view__title {
  margin: 0;
  font-size: 20px;
}

.dashboard-view__spacer {
  flex: 1;
}

.dashboard-view__refused {
  margin: 4px 0 0;
  padding-left: 18px;
}

.dashboard-view__loading {
  padding: 24px 0;
  color: var(--el-text-color-secondary);
}

.dashboard-view__description {
  margin: 0;
  color: var(--el-text-color-regular);
}

.dashboard-view__meta {
  display: flex;
  flex-wrap: wrap;
  gap: 6px 16px;
  margin: 0;
  font-size: 13px;
  color: var(--el-text-color-regular);
}

.dashboard-view__meta dt {
  color: var(--el-text-color-secondary);
}

.dashboard-view__meta dd {
  margin: 0 12px 0 0;
}

.dashboard-view__edit-meta {
  display: flex;
  flex-wrap: wrap;
  gap: 12px;
  align-items: flex-start;
  padding: 10px 12px;
  border: 1px solid var(--el-border-color-lighter);
  border-radius: 6px;
  background: var(--el-bg-color);
}

.dashboard-view__meta-field {
  display: flex;
  align-items: flex-start;
  gap: 8px;
  min-width: 260px;
}

.dashboard-view__meta-field--desc {
  flex: 1;
  min-width: 300px;
}

.dashboard-view__meta-label {
  flex: none;
  line-height: 24px;
  font-size: 13px;
  color: var(--el-text-color-secondary);
}

.dashboard-view__meta-control {
  display: flex;
  flex: 1;
  flex-direction: column;
}

.dashboard-view__field-error {
  margin-top: 2px;
  font-size: 12px;
  color: var(--el-color-danger);
}

.dashboard-view__empty {
  display: flex;
  flex-direction: column;
  align-items: center;
  gap: 12px;
}

.dashboard-view__empty p {
  margin: 0;
}

.dashboard-view__empty-actions {
  display: flex;
  gap: 8px;
}

.dashboard-view__card-title {
  display: flex;
  flex: 1 1 0;
  align-items: center;
  gap: 6px;
  min-width: 0;
  container-type: inline-size;
}

/* Narrow cards: keep room for the chart name rather than its type. */
@container (max-width: 140px) {
  .dashboard-view__card-type {
    display: none;
  }
}

.dashboard-view__card-name {
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
  font-size: 14px;
  font-weight: 500;
}

.dashboard-view__card-actions {
  display: flex;
  align-items: center;
  max-width: 75%;
  flex: 0 1 auto;
  flex-wrap: wrap;
  justify-content: flex-end;
  gap: 4px 8px;
}

.dashboard-view__card-actions .el-button + .el-button {
  margin-left: 0;
}
</style>
