<script setup lang="ts">
// Report data source & fixed filter panel (PRD US-96, US-95, CR-008 §3.4, #537).
// Sprint 1 supports at most 1 source (`MAX_SOURCES = 1`) and up to 20 fixed filters per source.
// Reuses `FilterControl.vue` (chart filter operator & typed value controls + candidate values),
// `usePickerState` (`GRANTED_ONLY_NOTICE` for EDITOR with no granted datasets), and
// `NotGrantedNotice` when a source's dataset returns 403 `DATASOURCE_NOT_GRANTED`.
import { computed, onBeforeUnmount, ref, shallowRef, watch } from 'vue'
import { ElButton, ElInput, ElMessageBox, ElOption, ElSelect } from 'element-plus'
import { listDatasets } from '../api/endpoints/datasets'
import { isAbortError } from '../api/errors'
import type {
  Dataset,
  DatasetField,
  DatasetSummary,
  FilterOperator,
  ReportFilter,
  ReportSource,
  ReportTemplate,
  ScalarValue,
} from '../api/types'
import ErrorNotice from '../components/common/ErrorNotice.vue'
import NotGrantedNotice from '../components/common/NotGrantedNotice.vue'
import { OPERATOR_LABELS, operatorsFor } from '../components/editor/fieldZoneState'
import FilterControl from '../components/editor/FilterControl.vue'
import { withFilterOperator, withFilterValues } from '../components/editor/filterState'
import { normalizeSearch } from '../composables/useList'
import { usePickerState } from '../composables/usePickerState'
import { GRANTED_ONLY_NOTICE } from '../utils/datasourceAccess'
import { handleApiError } from '../utils/handleError'
import type { ReportViewError } from './renderError'
import {
  countCellsUsingSource,
  MAX_SOURCE_FILTERS,
  MAX_SOURCE_NAME_LENGTH,
  MAX_SOURCES,
  selectableFieldsFor,
  usableReportFields,
  validateSourceName,
} from './templateOps'

const DATASET_PAGE_SIZE = 100

const props = withDefaults(
  defineProps<{
    template: ReportTemplate
    readonly: boolean
    datasetsById: ReadonlyMap<number, Dataset>
    datasetLoadingIds: ReadonlySet<number>
    datasetNotGrantedIds: ReadonlySet<number>
    datasetErrors: ReadonlyMap<number, ReportViewError>
    /** Changes when switching between reports so transient add-source form state resets cleanly. */
    sessionKey?: string | number
  }>(),
  { sessionKey: '' },
)

const emit = defineEmits<{
  'add-source': [payload: { name: string; datasetId: number }]
  'rename-source': [sourceId: string, name: string]
  'change-dataset': [sourceId: string, datasetId: number]
  'remove-source': [sourceId: string]
  'update-filters': [sourceId: string, filters: ReportFilter[]]
  'retry-dataset': [datasetId: number]
}>()

// ---- Dataset picker (on-demand search, shared GRANTED_ONLY_NOTICE via usePickerState) ----

const datasets = shallowRef<DatasetSummary[]>([])
const datasetsLoading = ref(false)
const datasetsLoaded = ref(false)
const picker = usePickerState('数据集')
const { showGrantedOnly, noDataText } = picker
let lastQuery = ''
let searchController: AbortController | null = null

onBeforeUnmount(() => {
  searchController?.abort()
  searchController = null
})

async function searchDatasets(q = ''): Promise<void> {
  searchController?.abort()
  const c = new AbortController()
  searchController = c
  datasetsLoading.value = true
  try {
    const query = normalizeSearch(q)
    const page = await listDatasets(
      { page: 1, size: DATASET_PAGE_SIZE, sort: 'name,asc', ...(query ? { q: query } : {}) },
      c.signal,
    )
    if (searchController !== c) return
    datasets.value = page.items
    datasetsLoaded.value = true
    lastQuery = query
    picker.succeeded(query, page.total)
  } catch (e) {
    if (searchController !== c || isAbortError(e)) return
    picker.failed()
    handleApiError(e)
  } finally {
    if (searchController === c) datasetsLoading.value = false
  }
}

function onPickerVisibleChange(visible: boolean): void {
  if (!visible) return
  if ((!datasetsLoaded.value || lastQuery !== '') && !datasetsLoading.value) {
    void searchDatasets('')
  }
}

// ---- Add source form (when no source configured yet) ----

const addingSource = ref(false)
const newSourceName = ref('')
const newSourceDatasetId = ref<number | undefined>(undefined)

watch(
  () => props.sessionKey,
  () => {
    addingSource.value = false
    newSourceName.value = ''
    newSourceDatasetId.value = undefined
  },
)

const newSourceNameError = computed(() => {
  if (!addingSource.value) return null
  if (newSourceName.value === '') return null
  return validateSourceName(newSourceName.value, props.template.sources)
})

const canConfirmAddSource = computed(
  () =>
    !props.readonly &&
    props.template.sources.length < MAX_SOURCES &&
    newSourceDatasetId.value !== undefined &&
    validateSourceName(newSourceName.value, props.template.sources) === null,
)

function openAddSource(): void {
  if (props.readonly || props.template.sources.length >= MAX_SOURCES) return
  addingSource.value = true
  newSourceName.value = ''
  newSourceDatasetId.value = undefined
  if ((!datasetsLoaded.value || lastQuery !== '') && !datasetsLoading.value) {
    void searchDatasets('')
  }
}

function cancelAddSource(): void {
  addingSource.value = false
  newSourceName.value = ''
  newSourceDatasetId.value = undefined
}

function onNewDatasetPicked(datasetId: number | undefined): void {
  newSourceDatasetId.value = datasetId
  if (datasetId !== undefined && newSourceName.value.trim() === '') {
    const found = datasets.value.find((d) => d.id === datasetId)
    if (found) {
      newSourceName.value = found.name.slice(0, MAX_SOURCE_NAME_LENGTH)
    }
  }
}

function confirmAddSource(): void {
  if (!canConfirmAddSource.value || newSourceDatasetId.value === undefined) return
  emit('add-source', { name: newSourceName.value.trim(), datasetId: newSourceDatasetId.value })
  cancelAddSource()
}

// ---- Existing source editing ----

const activeSource = computed<ReportSource | undefined>(() => props.template.sources[0])
const nameDraft = ref('')

watch(
  () => [activeSource.value?.id, activeSource.value?.name] as const,
  ([, name]) => {
    nameDraft.value = name ?? ''
  },
  { immediate: true },
)

const activeNameError = computed(() => {
  const source = activeSource.value
  if (!source) return null
  return validateSourceName(nameDraft.value, props.template.sources, source.id)
})

function onNameInput(val: string): void {
  nameDraft.value = val
  const source = activeSource.value
  if (!source || props.readonly) return
  if (validateSourceName(val, props.template.sources, source.id) === null && val.trim() !== source.name) {
    emit('rename-source', source.id, val)
  }
}

function onNameBlur(): void {
  const source = activeSource.value
  if (!source) return
  if (validateSourceName(nameDraft.value, props.template.sources, source.id) !== null) {
    nameDraft.value = source.name
  }
}

const datasetOptionsForActive = computed<Array<{ id: number; name: string }>>(() => {
  const seen = new Set<number>()
  const out: Array<{ id: number; name: string }> = []
  for (const item of datasets.value) {
    seen.add(item.id)
    out.push({ id: item.id, name: item.name })
  }
  const source = activeSource.value
  if (source && !seen.has(source.datasetId)) {
    const loaded = props.datasetsById.get(source.datasetId)
    out.unshift({
      id: source.datasetId,
      name: loaded ? loaded.name : `数据集 #${source.datasetId}`,
    })
  }
  return out
})

async function onChangeDataset(nextDatasetId: number): Promise<void> {
  const source = activeSource.value
  if (!source || props.readonly || nextDatasetId === source.datasetId) return
  const usage = countCellsUsingSource(props.template, source.id)
  const filterCount = source.filters?.length ?? 0
  if (usage.count > 0 || filterCount > 0) {
    const parts: string[] = []
    if (filterCount > 0) parts.push(`清空该来源的 ${filterCount} 条固定筛选条件`)
    if (usage.count > 0) {
      const previewCoords = usage.coords.slice(0, 6).join('、')
      const suffix = usage.coords.length > 6 ? ` 等 ${usage.count} 个格子` : `（共 ${usage.count} 个格子）`
      parts.push(`清空引用该来源的绑定格 ${previewCoords}${suffix}`)
    }
    try {
      await ElMessageBox.confirm(
        `切换数据集将${parts.join('，并')}。确定继续吗？`,
        '切换数据集',
        { confirmButtonText: '确定切换', cancelButtonText: '取消', type: 'warning' },
      )
    } catch {
      return
    }
  }
  emit('change-dataset', source.id, nextDatasetId)
}

async function onRemoveSource(source: ReportSource): Promise<void> {
  if (props.readonly) return
  const usage = countCellsUsingSource(props.template, source.id)
  if (usage.count > 0) {
    const previewCoords = usage.coords.slice(0, 8).join('、')
    const suffix = usage.coords.length > 8 ? ` 等共 ${usage.count} 个绑定格` : `（共 ${usage.count} 个绑定格）`
    try {
      await ElMessageBox.confirm(
        `来源「${source.name}」正被格子 ${previewCoords}${suffix} 引用。删除该来源将同时清空这些绑定格，并把引用它们的左父格改回自动。确定删除吗？`,
        '删除数据来源',
        { confirmButtonText: '确定删除', cancelButtonText: '取消', type: 'warning' },
      )
    } catch {
      return
    }
  }
  emit('remove-source', source.id)
}

// ---- Filters editing ----

const activeDataset = computed<Dataset | undefined>(() =>
  activeSource.value ? props.datasetsById.get(activeSource.value.datasetId) : undefined,
)
const activeFields = computed<readonly DatasetField[]>(() => activeDataset.value?.fields ?? [])
const usableFields = computed<DatasetField[]>(() => usableReportFields(activeFields.value))
const activeLoading = computed(() =>
  activeSource.value ? props.datasetLoadingIds.has(activeSource.value.datasetId) : false,
)
const activeNotGranted = computed(() =>
  activeSource.value ? props.datasetNotGrantedIds.has(activeSource.value.datasetId) : false,
)
const activeDatasetError = computed(() =>
  activeSource.value ? props.datasetErrors.get(activeSource.value.datasetId) : undefined,
)

const activeFilters = computed<readonly ReportFilter[]>(() => activeSource.value?.filters ?? [])
const canAddFilter = computed(
  () =>
    !props.readonly &&
    activeSource.value !== undefined &&
    activeFilters.value.length < MAX_SOURCE_FILTERS &&
    usableFields.value.length > 0,
)

const newFilterFieldId = ref<number | undefined>(undefined)

function fieldById(fieldId: number): DatasetField | undefined {
  return activeFields.value.find((f) => f.id === fieldId)
}

function addFilterForField(fieldId: number | undefined): void {
  const source = activeSource.value
  if (!source || fieldId === undefined || props.readonly) return
  if (activeFilters.value.length >= MAX_SOURCE_FILTERS) return
  const field = fieldById(fieldId)
  if (!field) return
  const operator = operatorsFor(field)[0]
  if (!operator) return
  const next: ReportFilter[] = [...activeFilters.value, { fieldId: field.id, operator, values: [] }]
  emit('update-filters', source.id, next)
  newFilterFieldId.value = undefined
}

function onFilterFieldChange(index: number, nextFieldId: number): void {
  const source = activeSource.value
  if (!source || props.readonly) return
  const nextField = fieldById(nextFieldId)
  if (!nextField) return
  const allowed = operatorsFor(nextField)
  if (allowed.length === 0) return
  const next = activeFilters.value.map((f, i): ReportFilter => {
    if (i !== index) return f
    const operator = allowed.includes(f.operator) ? f.operator : allowed[0]
    return { fieldId: nextFieldId, operator, values: [] }
  })
  emit('update-filters', source.id, next)
}

function onFilterOperatorChange(index: number, operator: FilterOperator): void {
  const source = activeSource.value
  if (!source || props.readonly) return
  const next = activeFilters.value.map((f, i) => (i === index ? withFilterOperator(f, operator) : f))
  emit('update-filters', source.id, next)
}

function onFilterValuesChange(index: number, values: ScalarValue[]): void {
  const source = activeSource.value
  if (!source || props.readonly) return
  const next = activeFilters.value.map((f, i) => (i === index ? withFilterValues(f, values) : f))
  emit('update-filters', source.id, next)
}

function removeFilterAt(index: number): void {
  const source = activeSource.value
  if (!source || props.readonly) return
  emit(
    'update-filters',
    source.id,
    activeFilters.value.filter((_, i) => i !== index),
  )
}

function formatFallbackFilter(filter: ReportFilter): string {
  const op = OPERATOR_LABELS[filter.operator] ?? filter.operator
  const vals = filter.values && filter.values.length > 0 ? ` ${filter.values.join(', ')}` : ''
  return `字段 #${filter.fieldId} ${op}${vals}`
}
</script>

<template>
  <section
    class="source-panel"
    data-test="source-panel"
  >
    <div class="source-panel__head">
      <h2 class="source-panel__title">
        数据来源
      </h2>
      <span class="source-panel__limit">
        {{ template.sources.length }} / {{ MAX_SOURCES }}
      </span>
    </div>

    <!-- Empty state -->
    <template v-if="!activeSource">
      <div
        v-if="!addingSource"
        class="source-panel__empty"
        data-test="source-empty"
      >
        <p class="source-panel__hint">
          尚未配置数据来源。纯文字报表可直接保存；需要绑定数据时请先添加数据来源。
        </p>
        <el-button
          type="primary"
          plain
          size="small"
          :disabled="readonly"
          data-test="add-source-btn"
          @click="openAddSource"
        >
          添加数据来源
        </el-button>
      </div>

      <div
        v-else
        class="source-panel__add-form"
        data-test="add-source-form"
      >
        <label class="source-panel__field">
          <span class="source-panel__label">数据集</span>
          <el-select
            :model-value="newSourceDatasetId"
            size="small"
            filterable
            remote
            reserve-keyword
            remote-show-suffix
            :remote-method="searchDatasets"
            :loading="datasetsLoading"
            :disabled="readonly"
            :no-data-text="noDataText"
            placeholder="搜索并选择数据集"
            aria-label="选择数据集"
            data-test="new-source-dataset-select"
            @visible-change="onPickerVisibleChange"
            @update:model-value="onNewDatasetPicked"
          >
            <el-option
              v-for="item in datasets"
              :key="item.id"
              :value="item.id"
              :label="item.name"
              :data-test="`dataset-option-${item.id}`"
            />
          </el-select>
          <p
            v-if="showGrantedOnly"
            class="source-panel__granted-hint"
            data-test="source-granted-only-notice"
          >
            {{ GRANTED_ONLY_NOTICE }}
          </p>
        </label>

        <label class="source-panel__field">
          <span class="source-panel__label">来源名称</span>
          <el-input
            v-model="newSourceName"
            size="small"
            :maxlength="MAX_SOURCE_NAME_LENGTH"
            :disabled="readonly"
            placeholder="例如：订单"
            aria-label="数据来源名称"
            data-test="new-source-name-input"
          />
          <span
            v-if="newSourceNameError"
            class="source-panel__error"
            data-test="new-source-name-error"
          >{{ newSourceNameError }}</span>
        </label>

        <div class="source-panel__actions">
          <el-button
            type="primary"
            size="small"
            :disabled="!canConfirmAddSource"
            data-test="confirm-add-source"
            @click="confirmAddSource"
          >
            确认添加
          </el-button>
          <el-button
            size="small"
            data-test="cancel-add-source"
            @click="cancelAddSource"
          >
            取消
          </el-button>
        </div>
      </div>
    </template>

    <!-- Active source -->
    <div
      v-else
      class="source-panel__card"
      :data-source-id="activeSource.id"
      data-test="active-source-card"
    >
      <label class="source-panel__field">
        <span class="source-panel__label">来源名称</span>
        <el-input
          :model-value="nameDraft"
          size="small"
          :maxlength="MAX_SOURCE_NAME_LENGTH"
          :disabled="readonly"
          placeholder="输入来源名称"
          aria-label="来源名称"
          data-test="source-name-input"
          @update:model-value="onNameInput"
          @blur="onNameBlur"
        />
        <span
          v-if="activeNameError"
          class="source-panel__error"
          data-test="source-name-error"
        >{{ activeNameError }}</span>
      </label>

      <label class="source-panel__field">
        <span class="source-panel__label">数据集</span>
        <el-select
          :model-value="activeSource.datasetId"
          size="small"
          filterable
          remote
          reserve-keyword
          remote-show-suffix
          :remote-method="searchDatasets"
          :loading="datasetsLoading"
          :disabled="readonly"
          :no-data-text="noDataText"
          placeholder="选择数据集"
          aria-label="来源数据集"
          data-test="source-dataset-select"
          @visible-change="onPickerVisibleChange"
          @update:model-value="onChangeDataset"
        >
          <el-option
            v-for="item in datasetOptionsForActive"
            :key="item.id"
            :value="item.id"
            :label="item.name"
          />
        </el-select>
        <p
          v-if="showGrantedOnly"
          class="source-panel__granted-hint"
          data-test="source-granted-only-notice"
        >
          {{ GRANTED_ONLY_NOTICE }}
        </p>
      </label>

      <p
        v-if="activeLoading"
        class="source-panel__hint"
        data-test="source-dataset-loading"
      >
        正在加载数据集字段…
      </p>

      <not-granted-notice
        v-else-if="activeNotGranted"
        data-test="source-not-granted"
      >
        <p class="source-panel__notice-text">
          无法读取数据集 #{{ activeSource.datasetId }} 的字段列表；你仍可查看来源基本信息或删除此来源。
        </p>
      </not-granted-notice>

      <div
        v-else-if="activeDatasetError"
        class="source-panel__dataset-error"
        data-test="source-dataset-error"
      >
        <error-notice
          :message="activeDatasetError.message"
          :request-id="activeDatasetError.requestId"
        />
        <el-button
          v-if="activeDatasetError.retryable"
          size="small"
          link
          type="primary"
          data-test="retry-source-dataset"
          @click="emit('retry-dataset', activeSource.datasetId)"
        >
          重试加载字段
        </el-button>
      </div>

      <!-- Fixed filters -->
      <div
        class="source-panel__filters"
        data-test="source-filters"
      >
        <div class="source-panel__filters-head">
          <span class="source-panel__label">
            固定筛选条件（{{ activeFilters.length }}/{{ MAX_SOURCE_FILTERS }}）
          </span>
        </div>

        <ul
          v-if="activeFilters.length > 0"
          class="source-panel__filter-list"
        >
          <li
            v-for="(filter, idx) in activeFilters"
            :key="`${filter.fieldId}-${idx}`"
            class="source-panel__filter-item"
            :data-filter-index="idx"
            data-test="source-filter-item"
          >
            <div class="source-panel__filter-top">
              <el-select
                v-if="activeDataset"
                class="source-panel__filter-field"
                size="small"
                :model-value="filter.fieldId"
                :disabled="readonly"
                aria-label="筛选字段"
                data-test="source-filter-field"
                @update:model-value="(fid: number) => onFilterFieldChange(idx, fid)"
              >
                <el-option
                  v-for="f in selectableFieldsFor(activeFields, filter.fieldId)"
                  :key="f.id"
                  :value="f.id"
                  :label="f.displayName"
                />
                <el-option
                  v-if="!selectableFieldsFor(activeFields, filter.fieldId).some((f) => f.id === filter.fieldId)"
                  :value="filter.fieldId"
                  :label="`字段 #${filter.fieldId}`"
                />
              </el-select>
              <span
                v-else
                class="source-panel__filter-fallback"
              >
                {{ formatFallbackFilter(filter) }}
              </span>
              <el-button
                link
                type="danger"
                size="small"
                :disabled="readonly"
                data-test="remove-source-filter"
                @click="removeFilterAt(idx)"
              >
                删除
              </el-button>
            </div>
            <filter-control
              v-if="activeDataset"
              :filter="filter"
              :field="fieldById(filter.fieldId)"
              :dataset-id="activeSource.datasetId"
              :readonly="readonly"
              @operator="(op) => onFilterOperatorChange(idx, op)"
              @values="(vals) => onFilterValuesChange(idx, vals)"
            />
          </li>
        </ul>

        <div
          v-if="activeDataset"
          class="source-panel__add-filter"
        >
          <el-select
            :model-value="newFilterFieldId"
            size="small"
            filterable
            clearable
            :disabled="!canAddFilter"
            :placeholder="
              activeFilters.length >= MAX_SOURCE_FILTERS
                ? `已达筛选上限（${MAX_SOURCE_FILTERS} 条）`
                : '选择字段添加固定筛选条件'
            "
            aria-label="添加固定筛选条件"
            data-test="add-source-filter-select"
            @update:model-value="addFilterForField"
          >
            <el-option
              v-for="f in usableFields"
              :key="f.id"
              :value="f.id"
              :label="f.displayName"
              :data-test="`filter-add-field-${f.id}`"
            />
          </el-select>
        </div>
      </div>

      <div class="source-panel__footer">
        <el-button
          type="danger"
          plain
          size="small"
          :disabled="readonly"
          data-test="remove-source-btn"
          @click="onRemoveSource(activeSource)"
        >
          删除来源
        </el-button>
      </div>
    </div>
  </section>
</template>

<style scoped>
.source-panel {
  display: flex;
  flex-direction: column;
  gap: 10px;
  padding: 12px 14px;
  border: 1px solid var(--el-border-color-lighter);
  border-radius: 4px;
  background: var(--el-fill-color-blank);
}

.source-panel__head {
  display: flex;
  align-items: center;
  justify-content: space-between;
}

.source-panel__title {
  margin: 0;
  font-size: 14px;
  font-weight: 600;
}

.source-panel__limit {
  font-size: 12px;
  color: var(--el-text-color-secondary);
}

.source-panel__empty,
.source-panel__add-form,
.source-panel__card {
  display: flex;
  flex-direction: column;
  gap: 10px;
}

.source-panel__field {
  display: flex;
  flex-direction: column;
  gap: 4px;
}

.source-panel__label {
  font-size: 12px;
  color: var(--el-text-color-secondary);
}

.source-panel__hint {
  margin: 0;
  font-size: 12px;
  line-height: 1.5;
  color: var(--el-text-color-secondary);
}

.source-panel__granted-hint {
  margin: 2px 0 0;
  font-size: 11px;
  line-height: 1.4;
  color: var(--el-color-warning-dark-2);
}

.source-panel__notice-text {
  margin: 4px 0 0;
  font-size: 12px;
  line-height: 1.5;
}

.source-panel__error {
  font-size: 12px;
  color: var(--el-color-danger);
}

.source-panel__dataset-error {
  display: flex;
  flex-direction: column;
  align-items: flex-start;
  gap: 4px;
  padding: 8px;
  border-radius: 4px;
  background: var(--el-color-danger-light-9);
}

.source-panel__actions {
  display: flex;
  gap: 8px;
}

.source-panel__filters {
  display: flex;
  flex-direction: column;
  gap: 8px;
  padding-top: 8px;
  border-top: 1px solid var(--el-border-color-lighter);
}

.source-panel__filters-head {
  display: flex;
  align-items: center;
  justify-content: space-between;
}

.source-panel__filter-list {
  display: flex;
  flex-direction: column;
  gap: 8px;
  margin: 0;
  padding: 0;
  list-style: none;
}

.source-panel__filter-item {
  padding: 8px;
  border: 1px solid var(--el-border-color-lighter);
  border-radius: 4px;
  background: var(--el-bg-color);
}

.source-panel__filter-top {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 6px;
}

.source-panel__filter-field {
  flex: 1;
  min-width: 0;
}

.source-panel__filter-fallback {
  font-size: 12px;
  color: var(--el-text-color-regular);
  word-break: break-all;
}

.source-panel__add-filter {
  width: 100%;
}

.source-panel__add-filter :deep(.el-select) {
  width: 100%;
}

.source-panel__footer {
  display: flex;
  justify-content: flex-end;
  padding-top: 4px;
}
</style>
