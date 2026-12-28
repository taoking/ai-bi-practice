<script setup lang="ts">
// Global filter configuration dialog for dashboard edit mode (PRD US-63, openapi.yaml `DashboardFilter`).
// Supports up to 10 filters: SELECT (STRING/INTEGER/DECIMAL/BOOLEAN; BOOLEAN strictly single-select)
// and DATE_RANGE (DATE/DATETIME), dataset & field binding, chart scope (`excludedChartIds`),
// and optional `defaultValues`.
// - No usage grant for a filter's datasource (US-95, 架构 §3.6): its dataset cannot be read, so the
//   binding is locked and the dialog says why. Renaming, excluding charts and deleting still work: the
//   owner needs them to save the dashboard after adding a chart on that dataset.
// - Charts the user may not see (US-98) have no dataset here, so nobody can tell whether a filter applies to them.
//   They are not listed, and those excluded before stay excluded, whatever else is changed.
import { computed, onBeforeUnmount, reactive, ref, shallowRef, watch } from 'vue'
import {
  ElButton,
  ElCheckbox,
  ElCheckboxGroup,
  ElDatePicker,
  ElDialog,
  ElInput,
  ElOption,
  ElRadioButton,
  ElRadioGroup,
  ElSelect,
  ElSwitch,
  ElTag,
} from 'element-plus'
import { getDataset, listDatasetFieldValues, listDatasets } from '../../api/endpoints/datasets'
import { isAbortError } from '../../api/errors'
import type {
  CellValue,
  DashboardChartSummary,
  DashboardFilter,
  DashboardFilterId,
  DashboardFilterType,
  Dataset,
  DatasetField,
  DatasetSummary,
  DataType,
  Id,
  ScalarValue,
} from '../../api/types'
import { normalizeSearch } from '../../composables/useList'
import { usePickerState } from '../../composables/usePickerState'
import { describeCandidateError } from '../../utils/candidateError'
import { GRANTED_ONLY_NOTICE, isNotGranted } from '../../utils/datasourceAccess'
import { DATA_TYPE_LABELS } from '../../utils/format'
import { handleApiError } from '../../utils/handleError'
import { NAME_MAX } from '../../views/datasources/validation'
import type { ChartError } from '../chart/ChartContainer.vue'
import ErrorNotice from '../common/ErrorNotice.vue'
import NotGrantedNotice from '../common/NotGrantedNotice.vue'
import { isChartHidden } from './access'
import {
  canFilterBeMultiple,
  cloneFilters,
  DASHBOARD_MAX_FILTERS,
  defaultFilterTypeForDataType,
  formatFilterOptionLabel,
  generateFilterId,
  isFieldCompatibleWithFilterType,
  normalizeFilterValues,
  parseSelectValueForType,
  pruneExcludedChartIds,
  validateDashboardFilter,
} from './filters'

const DATASET_PAGE_SIZE = 100
const CANDIDATE_DEBOUNCE_MS = 250
const MAX_VALUES_Q = 64

interface FilterDraft extends DashboardFilter {
  multiple: boolean
  excludedChartIds: Id[]
  defaultValues: CellValue[]
}

const props = defineProps<{
  visible: boolean
  filters: DashboardFilter[]
  charts: DashboardChartSummary[]
  layoutChartIds: ReadonlySet<Id>
}>()

const emit = defineEmits<{
  save: [filters: DashboardFilter[]]
  close: []
}>()

const drafts = ref<FilterDraft[]>([])
const selectedId = ref<DashboardFilterId | null>(null)
const validationErrors = ref(new Map<DashboardFilterId, string[]>())
const defaultInputWarning = ref<string | null>(null)

// Datasets list and cached full Dataset definitions (for fields).
const datasets = shallowRef<DatasetSummary[]>([])
const datasetsLoading = ref(false)
const picker = usePickerState('数据集')
const { showGrantedOnly, noDataText } = picker
const datasetCache = reactive<Record<number, Dataset>>({})
const datasetLoadingIds = reactive(new Set<number>())
/** Datasets the user may not use, as answered since the dialog was opened. */
const notGrantedIds = reactive(new Set<number>())

let datasetListController: AbortController | null = null
const datasetDetailControllers = new Map<number, AbortController>()

// Default-value candidate search for currently selected filter (US-35).
const candidates = ref<ScalarValue[]>([])
const candidatesLoading = ref(false)
const candidatesTruncated = ref(false)
const candidatesError = ref<ChartError | null>(null)
let candidateTimer: ReturnType<typeof setTimeout> | null = null
let candidateController: AbortController | null = null

function cancelCandidates(): void {
  if (candidateTimer !== null) {
    clearTimeout(candidateTimer)
    candidateTimer = null
  }
  candidateController?.abort()
  candidateController = null
  candidatesLoading.value = false
}

function resetCandidates(): void {
  cancelCandidates()
  candidates.value = []
  candidatesTruncated.value = false
  candidatesError.value = null
  defaultInputWarning.value = null
}

function cancelAllRequests(): void {
  datasetListController?.abort()
  datasetListController = null
  datasetsLoading.value = false
  for (const c of datasetDetailControllers.values()) c.abort()
  datasetDetailControllers.clear()
  datasetLoadingIds.clear()
  cancelCandidates()
}

onBeforeUnmount(() => cancelAllRequests())

function toDraft(f: DashboardFilter): FilterDraft {
  return {
    id: f.id,
    name: f.name,
    type: f.type,
    multiple: f.type === 'SELECT' ? Boolean(f.multiple) : false,
    datasetId: f.datasetId,
    fieldId: f.fieldId,
    excludedChartIds: [...(f.excludedChartIds ?? [])],
    defaultValues: [...(f.defaultValues ?? [])],
  }
}

async function loadDatasetList(q = ''): Promise<void> {
  datasetListController?.abort()
  const c = new AbortController()
  datasetListController = c
  datasetsLoading.value = true
  try {
    const query = normalizeSearch(q)
    const page = await listDatasets(
      { page: 1, size: DATASET_PAGE_SIZE, sort: 'name,asc', ...(query ? { q: query } : {}) },
      c.signal,
    )
    if (datasetListController !== c) return
    datasets.value = page.items
    picker.succeeded(query, page.total)
  } catch (e) {
    if (datasetListController !== c || isAbortError(e)) return
    picker.failed()
    handleApiError(e)
  } finally {
    if (datasetListController === c) datasetsLoading.value = false
  }
}

async function ensureDatasetLoaded(datasetId: number): Promise<void> {
  if (!Number.isInteger(datasetId) || datasetId < 1) return
  if (datasetCache[datasetId] || datasetLoadingIds.has(datasetId) || notGrantedIds.has(datasetId)) return
  const c = new AbortController()
  datasetDetailControllers.set(datasetId, c)
  datasetLoadingIds.add(datasetId)
  try {
    const ds = await getDataset(datasetId, c.signal)
    if (datasetDetailControllers.get(datasetId) !== c) return
    datasetCache[datasetId] = ds
  } catch (e) {
    if (datasetDetailControllers.get(datasetId) !== c || isAbortError(e)) return
    if (isNotGranted(e)) notGrantedIds.add(datasetId)
    else handleApiError(e)
  } finally {
    if (datasetDetailControllers.get(datasetId) === c) {
      datasetDetailControllers.delete(datasetId)
      datasetLoadingIds.delete(datasetId)
    }
  }
}

watch(
  () => props.visible,
  (open) => {
    if (!open) {
      cancelAllRequests()
      return
    }
    drafts.value = cloneFilters(props.filters).map(toDraft)
    selectedId.value = drafts.value[0]?.id ?? null
    validationErrors.value.clear()
    // Read again every time: a grant may have been given or taken away since.
    notGrantedIds.clear()
    for (const id of Object.keys(datasetCache)) delete datasetCache[Number(id)]
    resetCandidates()
    picker.reset()
    void loadDatasetList()
    const ids = new Set<number>()
    for (const f of drafts.value) {
      if (f.datasetId > 0) ids.add(f.datasetId)
    }
    for (const c of props.charts) {
      if (c.datasetId !== null && c.datasetId > 0) ids.add(c.datasetId)
    }
    for (const id of ids) void ensureDatasetLoaded(id)
  },
  { immediate: true },
)

const activeFilter = computed<FilterDraft | null>(
  () => drafts.value.find((f) => f.id === selectedId.value) ?? null,
)

const activeDataset = computed<Dataset | null>(() => {
  const f = activeFilter.value
  return f && f.datasetId > 0 ? datasetCache[f.datasetId] ?? null : null
})

const notGranted = computed(() => activeFilter.value !== null && notGrantedIds.has(activeFilter.value.datasetId))
/** Dataset, field and type stay as they are. A new filter with no field yet can take another dataset. */
const bindingLocked = computed(() => notGranted.value && (activeFilter.value?.fieldId ?? 0) > 0)

const availableFields = computed<DatasetField[]>(() => {
  const ds = activeDataset.value
  const f = activeFilter.value
  if (!ds) return []
  return ds.fields.filter(
    (field) =>
      field.dataType !== 'UNKNOWN' &&
      (!field.hidden || (f !== null && field.id === f.fieldId)),
  )
})

const activeField = computed<DatasetField | null>(() => {
  const f = activeFilter.value
  const ds = activeDataset.value
  if (!f || !ds) return null
  return ds.fields.find((field) => field.id === f.fieldId) ?? null
})

const activeDataType = computed<DataType | undefined>(() => activeField.value?.dataType)

const typeAllowed = (type: DashboardFilterType): boolean =>
  activeDataType.value === undefined || isFieldCompatibleWithFilterType(activeDataType.value, type)

const canToggleMultiple = computed(() => {
  const f = activeFilter.value
  if (!f || f.type !== 'SELECT') return false
  return activeDataType.value ? canFilterBeMultiple(activeDataType.value, f.type) : true
})

const isBooleanField = computed(() => activeDataType.value === 'BOOLEAN')

/** Charts on the dashboard that share the active filter's dataset. */
const matchingCharts = computed<DashboardChartSummary[]>(() => {
  const f = activeFilter.value
  if (!f || f.datasetId < 1) return []
  return props.charts.filter((c) => c.datasetId === f.datasetId)
})

const hiddenChartIds = computed<ReadonlySet<Id>>(() => new Set(props.charts.filter(isChartHidden).map((c) => c.id)))

const includedChartIds = computed<Id[]>({
  get() {
    const f = activeFilter.value
    if (!f) return []
    const excluded = new Set(f.excludedChartIds)
    return matchingCharts.value.filter((c) => !excluded.has(c.id)).map((c) => c.id)
  },
  set(checkedIds: Id[]) {
    const f = activeFilter.value
    if (!f) return
    // Whatever is not offered stays as it is, above all the charts the user may not see.
    const matching = new Set(matchingCharts.value.map((c) => c.id))
    f.excludedChartIds = [
      ...f.excludedChartIds.filter((id) => !matching.has(id)),
      ...[...matching].filter((id) => !checkedIds.includes(id)),
    ]
  },
})

const canAddMore = computed(() => drafts.value.length < DASHBOARD_MAX_FILTERS)

/** Dataset options: merge searched list with cached datasets referenced by charts/filters. */
const datasetOptions = computed<Array<{ id: number; name: string; usedInDashboard: boolean }>>(() => {
  const dashboardDatasetIds = new Set(props.charts.map((c) => c.datasetId))
  const seen = new Set<number>()
  const out: Array<{ id: number; name: string; usedInDashboard: boolean }> = []
  for (const d of datasets.value) {
    seen.add(d.id)
    out.push({ id: d.id, name: d.name, usedInDashboard: dashboardDatasetIds.has(d.id) })
  }
  for (const ds of Object.values(datasetCache)) {
    if (!seen.has(ds.id)) {
      seen.add(ds.id)
      out.push({ id: ds.id, name: ds.name, usedInDashboard: dashboardDatasetIds.has(ds.id) })
    }
  }
  // The list leaves out datasets the user may not use: without a name, show at least the ID.
  const current = activeFilter.value?.datasetId ?? 0
  if (notGrantedIds.has(current) && !seen.has(current)) {
    out.push({ id: current, name: `数据集 #${current}`, usedInDashboard: dashboardDatasetIds.has(current) })
  }
  out.sort((a, b) => Number(b.usedInDashboard) - Number(a.usedInDashboard))
  return out
})

function addFilter(): void {
  if (!canAddMore.value) return
  const existingIds = drafts.value.map((f) => f.id)
  const defaultDatasetId =
    props.charts.find((c) => c.datasetId !== null && !notGrantedIds.has(c.datasetId))?.datasetId ??
    datasets.value[0]?.id ?? 0
  const ds = defaultDatasetId > 0 ? datasetCache[defaultDatasetId] : undefined
  const firstField = ds?.fields.find((f) => !f.hidden && f.dataType !== 'UNKNOWN')
  const inferredType: DashboardFilterType =
    firstField ? defaultFilterTypeForDataType(firstField.dataType) ?? 'SELECT' : 'SELECT'

  const draft: FilterDraft = {
    id: generateFilterId(existingIds),
    name: firstField ? firstField.displayName : `筛选器 ${drafts.value.length + 1}`,
    type: inferredType,
    multiple: false,
    datasetId: defaultDatasetId,
    fieldId: firstField?.id ?? 0,
    excludedChartIds: [],
    defaultValues: [],
  }
  drafts.value.push(draft)
  selectedId.value = draft.id
  if (defaultDatasetId > 0) void ensureDatasetLoaded(defaultDatasetId)
  resetCandidates()
}

function removeFilter(id: DashboardFilterId): void {
  const idx = drafts.value.findIndex((f) => f.id === id)
  if (idx < 0) return
  drafts.value.splice(idx, 1)
  validationErrors.value.delete(id)
  if (selectedId.value === id) {
    selectedId.value = drafts.value[idx]?.id ?? drafts.value[idx - 1]?.id ?? null
  }
  resetCandidates()
}

function selectFilter(id: DashboardFilterId): void {
  selectedId.value = id
  resetCandidates()
  const f = drafts.value.find((item) => item.id === id)
  if (f && f.datasetId > 0) void ensureDatasetLoaded(f.datasetId)
}

function onDatasetChange(datasetId: number): void {
  const f = activeFilter.value
  if (!f) return
  f.datasetId = datasetId
  f.fieldId = 0
  // Harmless with another dataset, and still there when the user changes back.
  f.excludedChartIds = f.excludedChartIds.filter((id) => hiddenChartIds.value.has(id))
  f.defaultValues = []
  resetCandidates()
  void ensureDatasetLoaded(datasetId)
}

function onFieldChange(fieldId: number): void {
  const f = activeFilter.value
  const ds = activeDataset.value
  if (!f || !ds) return
  f.fieldId = fieldId
  const field = ds.fields.find((item) => item.id === fieldId)
  if (field) {
    const inferred = defaultFilterTypeForDataType(field.dataType)
    if (inferred) f.type = inferred
    if (!canFilterBeMultiple(field.dataType, f.type)) {
      f.multiple = false
    }
  }
  f.defaultValues = []
  resetCandidates()
}

function onTypeChange(type: DashboardFilterType): void {
  const f = activeFilter.value
  if (!f) return
  f.type = type
  if (type === 'DATE_RANGE') {
    f.multiple = false
  } else if (activeDataType.value === 'BOOLEAN') {
    f.multiple = false
  }
  f.defaultValues = []
  resetCandidates()
}

function onMultipleChange(multiple: boolean): void {
  const f = activeFilter.value
  if (!f) return
  if (activeDataType.value === 'BOOLEAN') {
    f.multiple = false
    return
  }
  f.multiple = multiple
  if (!multiple && f.defaultValues.length > 1) {
    f.defaultValues = f.defaultValues.slice(0, 1)
  }
}

// ---- Default value controls ----

async function fetchDefaultCandidates(q: string): Promise<void> {
  const f = activeFilter.value
  if (!f || f.type !== 'SELECT' || f.datasetId < 1 || f.fieldId < 1) return
  if (activeDataType.value === 'BOOLEAN') return
  cancelCandidates()
  const c = new AbortController()
  candidateController = c
  candidatesLoading.value = true
  candidatesError.value = null
  try {
    const res = await listDatasetFieldValues(f.datasetId, f.fieldId, q ? { q } : {}, c.signal)
    if (candidateController !== c) return
    candidates.value = res.values
    candidatesTruncated.value = res.truncated
  } catch (e) {
    if (candidateController !== c || isAbortError(e)) return
    candidatesError.value = describeCandidateError(e)
  } finally {
    if (candidateController === c) {
      candidatesLoading.value = false
      candidateController = null
    }
  }
}

function onDefaultDropdownVisible(visible: boolean): void {
  if (!visible) return
  if (candidates.value.length === 0) void fetchDefaultCandidates('')
}

function onDefaultSearch(raw: string): void {
  if (candidateTimer !== null) clearTimeout(candidateTimer)
  const q = raw.trim().slice(0, MAX_VALUES_Q)
  candidateTimer = setTimeout(() => {
    candidateTimer = null
    void fetchDefaultCandidates(q)
  }, CANDIDATE_DEBOUNCE_MS)
}

const defaultSelectOptions = computed<ScalarValue[]>(() => {
  const f = activeFilter.value
  if (!f) return []
  const seen = new Set<ScalarValue>()
  const out: ScalarValue[] = []
  for (const v of candidates.value) {
    if (!seen.has(v)) {
      seen.add(v)
      out.push(v)
    }
  }
  for (const v of f.defaultValues) {
    if (v !== null && !seen.has(v)) {
      seen.add(v)
      out.push(v)
    }
  }
  return out
})

const activeBoolDefault = computed<boolean | ''>(() => {
  const v = activeFilter.value?.defaultValues[0]
  return typeof v === 'boolean' ? v : ''
})

function onBoolDefaultChange(v: boolean | '' | undefined): void {
  const f = activeFilter.value
  if (!f) return
  f.defaultValues = typeof v === 'boolean' ? [v] : []
}

const activeSelectDefault = computed<ScalarValue | ScalarValue[] | undefined>(() => {
  const f = activeFilter.value
  if (!f) return undefined
  const vals = f.defaultValues.filter((v): v is ScalarValue => v !== null)
  return f.multiple ? vals : vals[0]
})

function coerceSelectedDefault(raw: ScalarValue): CellValue | null {
  const dt = activeDataType.value ?? 'STRING'
  if (typeof raw === 'string') return parseSelectValueForType(raw, dt)
  if (typeof raw === 'number') {
    if (dt === 'INTEGER') return Number.isSafeInteger(raw) ? raw : null
    if (dt === 'DECIMAL') return Number.isFinite(raw) ? raw : null
    if (dt === 'STRING') return String(raw)
    return null
  }
  if (typeof raw === 'boolean') {
    return dt === 'BOOLEAN' ? raw : null
  }
  return null
}

function onSelectDefaultChange(raw: ScalarValue | ScalarValue[] | null | undefined): void {
  const f = activeFilter.value
  if (!f) return
  defaultInputWarning.value = null
  const items = Array.isArray(raw) ? raw : raw === undefined || raw === null ? [] : [raw]
  const parsed: CellValue[] = []
  let hadInvalid = false
  for (const item of items) {
    const val = coerceSelectedDefault(item)
    if (val === null) {
      hadInvalid = true
    } else {
      parsed.push(val)
    }
  }
  if (hadInvalid) {
    defaultInputWarning.value = '已忽略不符合字段类型的默认值'
  }
  f.defaultValues = normalizeFilterValues(f, parsed)
}

function onDateDefaultChange(which: 'start' | 'end', value: string | null): void {
  const f = activeFilter.value
  if (!f) return
  const currentStart = typeof f.defaultValues[0] === 'string' ? f.defaultValues[0] : null
  const currentEnd = typeof f.defaultValues[1] === 'string' ? f.defaultValues[1] : null
  const start = which === 'start' ? value || null : currentStart
  const end = which === 'end' ? value || null : currentEnd
  if (start === null && end === null) {
    f.defaultValues = []
  } else {
    f.defaultValues = [start, end]
  }
}

// ---- Validation & save ----

function validateAll(): boolean {
  const nextErrors = new Map<DashboardFilterId, string[]>()
  const seenIds = new Set<string>()
  let firstInvalidId: DashboardFilterId | null = null

  for (const f of drafts.value) {
    const ds = datasetCache[f.datasetId]
    const field = ds?.fields.find((item) => item.id === f.fieldId)
    const errs = validateDashboardFilter(f, {
      existingIds: seenIds,
      fieldDataType: field?.dataType,
      layoutChartIds: props.layoutChartIds,
    })
    seenIds.add(f.id)
    if (errs.length > 0) {
      nextErrors.set(f.id, errs)
      if (firstInvalidId === null) firstInvalidId = f.id
    }
  }

  validationErrors.value = nextErrors
  if (firstInvalidId !== null) {
    // Candidates and their error belong to the filter that was selected.
    if (selectedId.value !== firstInvalidId) resetCandidates()
    selectedId.value = firstInvalidId
    return false
  }
  return true
}

function handleSave(): void {
  if (!validateAll()) return
  const cleaned = pruneExcludedChartIds(
    drafts.value.map((f) => ({
      id: f.id,
      name: f.name.trim(),
      type: f.type,
      multiple: f.type === 'SELECT' ? Boolean(f.multiple) : false,
      datasetId: f.datasetId,
      fieldId: f.fieldId,
      excludedChartIds: f.excludedChartIds,
      defaultValues: f.defaultValues,
    })),
    props.layoutChartIds,
  )
  emit('save', cleaned)
}
</script>

<template>
  <el-dialog
    :model-value="visible"
    title="配置全局筛选器"
    width="820px"
    :close-on-click-modal="false"
    destroy-on-close
    data-test="filter-config-dialog"
    @close="emit('close')"
  >
    <div class="filter-config">
      <aside class="filter-config__sidebar">
        <div class="filter-config__sidebar-head">
          <span class="filter-config__count">已配置 {{ drafts.length }}/{{ DASHBOARD_MAX_FILTERS }}</span>
          <el-button
            size="small"
            type="primary"
            plain
            :disabled="!canAddMore"
            data-test="add-filter"
            @click="addFilter"
          >
            + 添加筛选器
          </el-button>
        </div>

        <p
          v-if="!canAddMore"
          class="filter-config__limit"
          data-test="filter-limit-hint"
        >
          最多配置 {{ DASHBOARD_MAX_FILTERS }} 个筛选器
        </p>

        <ul
          v-if="drafts.length > 0"
          class="filter-config__list"
        >
          <li
            v-for="item in drafts"
            :key="item.id"
            class="filter-config__item"
            :class="{
              'filter-config__item--active': item.id === selectedId,
              'filter-config__item--error': (validationErrors.get(item.id)?.length ?? 0) > 0,
            }"
            :data-test="`filter-list-item-${item.id}`"
            @click="selectFilter(item.id)"
          >
            <div class="filter-config__item-info">
              <span class="filter-config__item-name">{{ item.name || '未命名筛选器' }}</span>
              <el-tag size="small">
                {{ item.type === 'SELECT' ? (item.multiple ? '多选下拉' : '单选下拉') : '日期范围' }}
              </el-tag>
            </div>
            <el-button
              link
              type="danger"
              size="small"
              :data-test="`delete-filter-${item.id}`"
              @click.stop="removeFilter(item.id)"
            >
              删除
            </el-button>
          </li>
        </ul>
        <p
          v-else
          class="filter-config__empty"
          data-test="filter-config-empty"
        >
          暂无筛选器，点击上方按钮添加。
        </p>
      </aside>

      <div class="filter-config__editor">
        <template v-if="activeFilter">
          <div
            v-if="(validationErrors.get(activeFilter.id)?.length ?? 0) > 0"
            class="filter-config__errors"
            data-test="filter-validation-errors"
          >
            <p
              v-for="err in validationErrors.get(activeFilter.id)"
              :key="err"
              class="filter-config__error-line"
            >
              {{ err }}
            </p>
          </div>

          <not-granted-notice v-if="notGranted">
            {{
              bindingLocked
                ? '不能改这个筛选器绑定的数据集、字段和类型，也不能取候选值。改名、取消勾选图表和删除不受影响。'
                : '请换一个数据集。'
            }}
          </not-granted-notice>

          <div class="filter-config__field">
            <label class="filter-config__label">名称</label>
            <el-input
              v-model="activeFilter.name"
              size="small"
              :maxlength="NAME_MAX"
              placeholder="如：区域、下单日期"
              data-test="filter-name-input"
            />
          </div>

          <div class="filter-config__field">
            <label class="filter-config__label">数据集</label>
            <p
              v-if="showGrantedOnly && !bindingLocked"
              class="filter-config__hint"
              data-test="granted-only"
            >
              {{ GRANTED_ONLY_NOTICE }}
            </p>
            <el-select
              size="small"
              filterable
              remote
              :remote-method="loadDatasetList"
              :loading="datasetsLoading"
              :disabled="bindingLocked"
              :model-value="activeFilter.datasetId || undefined"
              placeholder="选择数据集"
              :no-data-text="noDataText"
              data-test="filter-dataset-select"
              @update:model-value="onDatasetChange"
            >
              <el-option
                v-for="ds in datasetOptions"
                :key="ds.id"
                :value="ds.id"
                :label="ds.name"
              >
                <span>{{ ds.name }}</span>
                <span
                  v-if="ds.usedInDashboard"
                  class="filter-config__option-tag"
                >当前仪表盘使用</span>
              </el-option>
            </el-select>
          </div>

          <div class="filter-config__field">
            <label class="filter-config__label">字段</label>
            <el-select
              size="small"
              filterable
              :loading="datasetLoadingIds.has(activeFilter.datasetId)"
              :disabled="!activeDataset"
              :model-value="activeFilter.fieldId || undefined"
              placeholder="选择字段"
              no-data-text="该数据集暂无可用字段"
              data-test="filter-field-select"
              @update:model-value="onFieldChange"
            >
              <el-option
                v-for="field in availableFields"
                :key="field.id"
                :value="field.id"
                :label="`${field.displayName}（${DATA_TYPE_LABELS[field.dataType]}）`"
              />
              <el-option
                v-if="bindingLocked"
                :value="activeFilter.fieldId"
                :label="`字段 #${activeFilter.fieldId}`"
              />
            </el-select>
          </div>

          <div class="filter-config__field">
            <label class="filter-config__label">筛选器类型</label>
            <el-radio-group
              size="small"
              :model-value="activeFilter.type"
              data-test="filter-type-group"
              @update:model-value="(v) => onTypeChange(v as DashboardFilterType)"
            >
              <el-radio-button
                value="SELECT"
                :disabled="bindingLocked || !typeAllowed('SELECT')"
              >
                下拉选择
              </el-radio-button>
              <el-radio-button
                value="DATE_RANGE"
                :disabled="bindingLocked || !typeAllowed('DATE_RANGE')"
              >
                日期范围
              </el-radio-button>
            </el-radio-group>
          </div>

          <div
            v-if="activeFilter.type === 'SELECT'"
            class="filter-config__field"
          >
            <label class="filter-config__label">允许多选</label>
            <div class="filter-config__inline">
              <el-switch
                :model-value="activeFilter.multiple"
                :disabled="!canToggleMultiple"
                data-test="filter-multiple-switch"
                @update:model-value="(v) => onMultipleChange(Boolean(v))"
              />
              <span
                v-if="isBooleanField"
                class="filter-config__hint"
                data-test="boolean-single-hint"
              >
                布尔字段不支持多选（仅单选）
              </span>
            </div>
          </div>

          <div class="filter-config__field">
            <label class="filter-config__label">默认值（可选）</label>
            <div v-if="activeFilter.type === 'SELECT' && isBooleanField">
              <el-select
                size="small"
                clearable
                placeholder="不限"
                :model-value="activeBoolDefault"
                data-test="filter-default-bool"
                @update:model-value="onBoolDefaultChange"
              >
                <el-option
                  :value="true"
                  label="是"
                />
                <el-option
                  :value="false"
                  label="否"
                />
              </el-select>
            </div>
            <div v-else-if="activeFilter.type === 'SELECT'">
              <el-select
                class="filter-config__full"
                size="small"
                clearable
                :empty-values="[null, undefined]"
                :value-on-clear="() => undefined"
                filterable
                allow-create
                default-first-option
                remote
                remote-show-suffix
                :multiple="activeFilter.multiple"
                :remote-method="onDefaultSearch"
                :loading="candidatesLoading"
                :disabled="!activeField"
                :model-value="activeSelectDefault"
                placeholder="留空表示默认不过滤"
                data-test="filter-default-select"
                @visible-change="onDefaultDropdownVisible"
                @update:model-value="onSelectDefaultChange"
              >
                <el-option
                  v-for="opt in defaultSelectOptions"
                  :key="`${typeof opt}:${String(opt)}`"
                  :value="opt"
                  :label="formatFilterOptionLabel(opt)"
                />
              </el-select>
              <!-- Error first: a failed search keeps the previous, possibly truncated, list. -->
              <div
                v-if="candidatesError"
                class="filter-config__hint filter-config__hint--error"
                data-test="filter-default-error"
              >
                <ErrorNotice
                  :message="candidatesError.message"
                  :request-id="candidatesError.requestId"
                />
                可直接输入后回车添加
              </div>
              <span
                v-else-if="candidatesTruncated"
                class="filter-config__hint"
              >
                候选值过多，可输入关键词搜索或直接输入后回车
              </span>
              <span
                v-if="defaultInputWarning"
                class="filter-config__hint filter-config__hint--warn"
                data-test="filter-default-warning"
              >
                {{ defaultInputWarning }}
              </span>
            </div>
            <div
              v-else
              class="filter-config__dates"
            >
              <el-date-picker
                size="small"
                type="date"
                format="YYYY-MM-DD"
                value-format="YYYY-MM-DD"
                clearable
                placeholder="开始日期"
                :model-value="typeof activeFilter.defaultValues[0] === 'string' ? activeFilter.defaultValues[0] : undefined"
                data-test="filter-default-date-start"
                @update:model-value="(v: string | null) => onDateDefaultChange('start', v)"
              />
              <span class="filter-config__sep">至</span>
              <el-date-picker
                size="small"
                type="date"
                format="YYYY-MM-DD"
                value-format="YYYY-MM-DD"
                clearable
                placeholder="结束日期"
                :model-value="typeof activeFilter.defaultValues[1] === 'string' ? activeFilter.defaultValues[1] : undefined"
                data-test="filter-default-date-end"
                @update:model-value="(v: string | null) => onDateDefaultChange('end', v)"
              />
            </div>
          </div>

          <div class="filter-config__field">
            <label class="filter-config__label">作用图表范围</label>
            <div
              v-if="matchingCharts.length > 0"
              class="filter-config__scope"
              data-test="filter-scope-charts"
            >
              <el-checkbox-group v-model="includedChartIds">
                <el-checkbox
                  v-for="c in matchingCharts"
                  :key="c.id"
                  :value="c.id"
                  :data-test="`filter-scope-chart-${c.id}`"
                >
                  {{ c.name }}
                </el-checkbox>
              </el-checkbox-group>
              <span class="filter-config__hint">
                默认作用于使用相同数据集的全部图表，可取消勾选个别图表；其他数据集的图表不受影响。
              </span>
            </div>
            <p
              v-else
              class="filter-config__hint"
              data-test="filter-scope-empty"
            >
              当前仪表盘暂无{{ hiddenChartIds.size > 0 ? '你可查看的、' : '' }}使用该数据集的图表，后续添加同数据集图表将自动生效。
            </p>
            <p
              v-if="hiddenChartIds.size > 0"
              class="filter-config__hint"
              data-test="filter-scope-hidden"
            >
              你无权查看的图表不在这里列出，它们原来是否排除保持不变。
            </p>
          </div>
        </template>
        <p
          v-else
          class="filter-config__placeholder"
        >
          在左侧选择一个筛选器进行编辑，或点击「添加筛选器」。
        </p>
      </div>
    </div>

    <template #footer>
      <el-button
        data-test="filter-config-cancel"
        @click="emit('close')"
      >
        取消
      </el-button>
      <el-button
        type="primary"
        data-test="filter-config-confirm"
        @click="handleSave"
      >
        确定
      </el-button>
    </template>
  </el-dialog>
</template>

<style scoped>
.filter-config {
  display: grid;
  grid-template-columns: 240px minmax(0, 1fr);
  gap: 16px;
  min-height: 360px;
}

.filter-config__sidebar {
  display: flex;
  flex-direction: column;
  gap: 8px;
  padding-right: 14px;
  border-right: 1px solid var(--el-border-color-lighter);
}

.filter-config__sidebar-head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
}

.filter-config__count,
.filter-config__limit,
.filter-config__empty,
.filter-config__placeholder,
.filter-config__hint {
  margin: 0;
  font-size: 12px;
  color: var(--el-text-color-secondary);
}

.filter-config__hint--warn {
  color: var(--el-color-warning);
}

.filter-config__hint--error {
  color: var(--el-color-danger);
  overflow-wrap: anywhere;
}

.filter-config__list {
  display: flex;
  flex-direction: column;
  gap: 6px;
  margin: 0;
  padding: 0;
  list-style: none;
}

.filter-config__item {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 6px;
  padding: 8px 10px;
  border: 1px solid var(--el-border-color-lighter);
  border-radius: 4px;
  cursor: pointer;
}

.filter-config__item--active {
  border-color: var(--el-color-primary);
  background: var(--el-color-primary-light-9);
}

.filter-config__item--error {
  border-color: var(--el-color-danger);
}

.filter-config__item-info {
  display: flex;
  flex-direction: column;
  align-items: flex-start;
  gap: 4px;
  min-width: 0;
}

.filter-config__item-name {
  overflow: hidden;
  max-width: 140px;
  text-overflow: ellipsis;
  white-space: nowrap;
  font-size: 13px;
}

.filter-config__editor {
  display: flex;
  flex-direction: column;
  gap: 12px;
}

.filter-config__errors {
  padding: 8px 10px;
  border-radius: 4px;
  background: var(--el-color-danger-light-9);
  color: var(--el-color-danger);
  font-size: 12px;
}

.filter-config__error-line {
  margin: 2px 0;
}

.filter-config__field {
  display: flex;
  flex-direction: column;
  gap: 4px;
}

.filter-config__label {
  font-size: 13px;
  font-weight: 500;
  color: var(--el-text-color-regular);
}

.filter-config__inline {
  display: flex;
  align-items: center;
  gap: 10px;
}

.filter-config__full {
  width: 100%;
}

.filter-config__option-tag {
  float: right;
  font-size: 11px;
  color: var(--el-color-primary);
}

.filter-config__dates {
  display: flex;
  align-items: center;
  gap: 8px;
}

.filter-config__sep {
  font-size: 12px;
  color: var(--el-text-color-secondary);
}

.filter-config__scope {
  display: flex;
  flex-direction: column;
  gap: 6px;
}
</style>
