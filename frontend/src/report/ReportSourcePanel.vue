<script setup lang="ts">
// Report data source & filter panel (PRD US-96, US-95, CR-008 §3.4, #537, #565, #592).
// Lists all sources (up to 10); the active one is edited below the list: name, dataset, links to `GROUP` cells of
// other sources and up to 20 filters. A filter compares with fixed
// values, or takes its value from a report parameter (`parameterId`), for dates with an optional `dateOffset`.
// Reuses `FilterControl.vue` (chart filter operator & typed value controls + candidate values),
// `usePickerState` (`GRANTED_ONLY_NOTICE` for EDITOR with no granted datasets), and
// `NotGrantedNotice` when a source's dataset returns 403 `DATASOURCE_NOT_GRANTED`.
import { computed, nextTick, ref, watch } from 'vue'
import { ElButton, ElInput, ElMessageBox, ElOption, ElSelect } from 'element-plus'
import type {
  Dataset,
  DatasetField,
  FilterOperator,
  ReportCell,
  ReportDateOffset,
  ReportFilter,
  ReportParameter,
  ReportSource,
  ReportTemplate,
  ScalarValue,
} from '../api/types'
import ErrorNotice from '../components/common/ErrorNotice.vue'
import NotGrantedNotice from '../components/common/NotGrantedNotice.vue'
import { OPERATOR_LABELS, operatorsFor } from '../components/editor/fieldZoneState'
import FilterControl from '../components/editor/FilterControl.vue'
import { withFilterOperator, withFilterValues } from '../components/editor/filterState'
import { GRANTED_ONLY_NOTICE } from '../utils/datasourceAccess'
import {
  allowedOffsetUnits,
  bindFilterToParameter,
  parameterOperatorLabel,
  parameterOperators,
  parametersOf,
} from './parameterOps'
import type { ReportViewError } from './renderError'
import { parseStoredScalar, storedNumberError } from './storedNumbers'
import DateOffsetInput from './DateOffsetInput.vue'
import { sortCellsByPosition } from './gridModel'
import type { LinkToReview } from './linkReview'
import { linksOf, linksOfSource, lostLinksText } from './lostLinks'
import { lostReferencesOfSource, lostReferencesText } from './lostReferences'
import type { TemplateParentAnalysis } from './parents'
import ReportLinkField from './ReportLinkField.vue'
import { linkProblem, neededLinks } from './sourceLinks'
import { MAX_SOURCES } from './sourceLimits'
import {
  countCellsUsingSource,
  MAX_SOURCE_FILTERS,
  MAX_SOURCE_NAME_LENGTH,
  selectableFieldsFor,
  uniqueSourceName,
  usableReportFields,
  validateSourceName,
  type DatasetFieldsLookup,
} from './templateOps'
import { useDatasetSearch } from './useDatasetSearch'

const props = withDefaults(
  defineProps<{
    template: ReportTemplate
    readonly: boolean
    parentAnalysis: TemplateParentAnalysis
    datasetsById: ReadonlyMap<number, Dataset>
    datasetLoadingIds: ReadonlySet<number>
    datasetNotGrantedIds: ReadonlySet<number>
    datasetErrors: ReadonlyMap<number, ReportViewError>
    /** Links to check because their group got another field. */
    reviewLinks?: readonly LinkToReview[]
    /** Changes when switching between reports so transient add-source form state resets cleanly. */
    sessionKey?: string | number
  }>(),
  { reviewLinks: () => [], sessionKey: '' },
)

const fieldsLookup: DatasetFieldsLookup = (datasetId) => props.datasetsById.get(datasetId)?.fields

const emit = defineEmits<{
  /** `template` is about to be looked at for a question: put what is still being edited into it. */
  'before-question': []
  'add-source': [payload: { name: string; datasetId: number }]
  'rename-source': [sourceId: string, name: string]
  'change-dataset': [sourceId: string, datasetId: number]
  'remove-source': [sourceId: string]
  'update-filters': [sourceId: string, filters: ReportFilter[]]
  /** `null` removes the link. */
  'set-link': [sourceId: string, cellId: string, fieldId: number | null]
  'retry-dataset': [datasetId: number]
}>()

// ---- Dataset picker (on-demand search, shared GRANTED_ONLY_NOTICE via usePickerState) ----

const { datasets, datasetsLoading, showGrantedOnly, noDataText, searchDatasets, ensureDatasets, datasetOptions } =
  useDatasetSearch()

function onPickerVisibleChange(visible: boolean): void {
  if (visible) ensureDatasets()
}

// ---- Add source form ----

const activeSourceId = ref<string | undefined>(undefined)
let addedSource = false
const addingSource = ref(false)
const newSourceName = ref('')
const newSourceDatasetId = ref<number | undefined>(undefined)

watch(
  () => props.sessionKey,
  () => {
    addingSource.value = false
    newSourceName.value = ''
    newSourceDatasetId.value = undefined
    activeSourceId.value = undefined
    addedSource = false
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
  ensureDatasets()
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
      newSourceName.value = uniqueSourceName(found.name, props.template.sources)
    }
  }
}

function confirmAddSource(): void {
  if (!canConfirmAddSource.value || newSourceDatasetId.value === undefined) return
  addedSource = true
  emit('add-source', { name: newSourceName.value.trim(), datasetId: newSourceDatasetId.value })
  cancelAddSource()
}

// ---- Existing source editing ----

const activeSource = computed<ReportSource | undefined>(
  () => props.template.sources.find((s) => s.id === activeSourceId.value) ?? props.template.sources[0],
)

// The one just added is the one to go on with.
watch(
  () => props.template.sources.length,
  (count, before) => {
    if (addedSource && count > before) activeSourceId.value = props.template.sources[count - 1].id
    addedSource = false
  },
)

function selectSource(sourceId: string): void {
  activeSourceId.value = sourceId
  cancelAddSource()
}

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

const datasetOptionsForActive = computed(() => {
  const id = activeSource.value?.datasetId
  return datasetOptions(id, id === undefined ? undefined : props.datasetsById.get(id)?.name)
})

async function onChangeDataset(nextDatasetId: number): Promise<void> {
  const source = activeSource.value
  if (!source || props.readonly || nextDatasetId === source.datasetId) return
  const usage = countCellsUsingSource(props.template, source.id)
  const filterCount = source.filters?.length ?? 0
  const links = linksOfSource(props.template, source.id)
  if (usage.count > 0 || filterCount > 0 || links.length > 0) {
    const parts: string[] = []
    if (filterCount > 0) parts.push(`清空该来源的 ${filterCount} 条筛选条件`)
    if (usage.count > 0) {
      const previewCoords = usage.coords.slice(0, 6).join('、')
      const suffix = usage.coords.length > 6 ? ` 等 ${usage.count} 个格子` : `（共 ${usage.count} 个格子）`
      parts.push(`清空引用该来源的绑定格 ${previewCoords}${suffix}`)
    }
    if (links.length > 0) parts.push(`删掉${lostLinksText(links)}`)
    const references = lostReferencesOfSource(props.template, source.id)
    if (references.length > 0) parts.push(lostReferencesText(references))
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
  emit('before-question')
  await nextTick()
  const usage = countCellsUsingSource(props.template, source.id)
  const links = linksOfSource(props.template, source.id)
  if (usage.count > 0 || links.length > 0) {
    const previewCoords = usage.coords.slice(0, 8).join('、')
    const suffix = usage.coords.length > 8 ? ` 等共 ${usage.count} 个绑定格` : `（共 ${usage.count} 个绑定格）`
    const cellsText =
      usage.count > 0
        ? `来源「${source.name}」正被格子 ${previewCoords}${suffix} 引用。删除该来源将同时清空这些绑定格，并把引用它们的父格改回自动。`
        : ''
    const linksText = links.length > 0 ? `${cellsText ? '还' : `删除来源「${source.name}」`}会删掉${lostLinksText(links)}。` : ''
    const references = lostReferencesOfSource(props.template, source.id)
    const formulasText = references.length > 0 ? `这样会${lostReferencesText(references)}。` : ''
    try {
      await ElMessageBox.confirm(
        `${cellsText}${linksText}${formulasText}确定删除吗？`,
        '删除数据来源',
        { confirmButtonText: '确定删除', cancelButtonText: '取消', type: 'warning' },
      )
    } catch {
      return
    }
  }
  emit('remove-source', source.id)
}

// ---- Links to groups of other sources (#592) ----

interface SourceLinkRow {
  cellId: string
  usedBy: readonly ReportCell[]
}

const needed = computed(() => neededLinks(props.template, props.parentAnalysis))

/** Those there are, by the place of the `GROUP` cell, and those still missing. */
function linkRowsOf(source: ReportSource): SourceLinkRow[] {
  const own = needed.value.filter((n) => n.sourceId === source.id)
  const cellIds = new Set([...linksOf(source).map((l) => l.cellId), ...own.map((n) => n.target.id)])
  const positions = new Map(sortCellsByPosition(props.template.cells).map((c, i) => [c.id, i]))
  return [...cellIds]
    .sort((a, b) => (positions.get(a) ?? Infinity) - (positions.get(b) ?? Infinity))
    .map((cellId) => ({ cellId, usedBy: own.find((n) => n.target.id === cellId)?.usedBy ?? [] }))
}

const linkRows = computed<SourceLinkRow[]>(() => (activeSource.value ? linkRowsOf(activeSource.value) : []))

const sourcesWithLinkProblem = computed(
  () =>
    new Set(
      props.template.sources
        .filter((source) =>
          linkRowsOf(source).some(
            ({ cellId, usedBy }) => linkProblem(props.template, source, cellId, usedBy, fieldsLookup) !== null,
          ),
        )
        .map((source) => source.id),
    ),
)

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
    const param = parameterOf(f)
    const paramOperators = param ? parameterOperators(param, nextField, fieldsLookup) : []
    if (param && paramOperators.length > 0) {
      return bindFilterToParameter({ ...f, fieldId: nextFieldId }, param, paramOperators)
    }
    const operator = allowed.includes(f.operator) ? f.operator : allowed[0]
    return { fieldId: nextFieldId, operator, values: [] }
  })
  emit('update-filters', source.id, next)
}

// ---- Filters with a parameter (#565) ----

const FIXED_VALUE = ''
const parameters = computed(() => parametersOf(props.template))

function parameterOf(filter: ReportFilter): ReportParameter | undefined {
  return filter.parameterId === undefined ? undefined : parameters.value.find((p) => p.id === filter.parameterId)
}

/** Parameters that fit the field of `filter`, plus the one it refers to now. */
function parameterOptionsFor(filter: ReportFilter): ReportParameter[] {
  const field = fieldById(filter.fieldId)
  return parameters.value.filter(
    (p) => p.id === filter.parameterId || (field && parameterOperators(p, field, fieldsLookup).length > 0),
  )
}

function filterParameterError(filter: ReportFilter): string | null {
  if (filter.parameterId === undefined) return null
  const param = parameterOf(filter)
  if (!param) return '引用的参数不存在，请重新选择'
  const field = fieldById(filter.fieldId)
  if (field && parameterOperators(param, field, fieldsLookup).length === 0) {
    return `参数「${param.name}」的类型与字段类型不符，请改用其他参数或字段`
  }
  return null
}

function filterNumberError(filter: ReportFilter): string | null {
  return storedNumberError(filter.values ?? [], fieldById(filter.fieldId)?.dataType)
}

function operatorOptionsFor(filter: ReportFilter): readonly FilterOperator[] {
  const param = parameterOf(filter)
  const allowed = param ? parameterOperators(param, fieldById(filter.fieldId), fieldsLookup) : []
  return allowed.includes(filter.operator) ? allowed : [filter.operator, ...allowed]
}

function replaceFilter(index: number, next: ReportFilter): void {
  const source = activeSource.value
  if (!source || props.readonly) return
  emit('update-filters', source.id, activeFilters.value.map((f, i) => (i === index ? next : f)))
}

function onFilterParameterChange(index: number, parameterId: string): void {
  const filter = activeFilters.value[index]
  if (!filter) return
  if (parameterId === FIXED_VALUE) {
    const field = fieldById(filter.fieldId)
    const allowed = field ? operatorsFor(field) : []
    const operator = allowed.length === 0 || allowed.includes(filter.operator) ? filter.operator : allowed[0]
    replaceFilter(index, { fieldId: filter.fieldId, operator, values: [] })
    return
  }
  const param = parameters.value.find((p) => p.id === parameterId)
  if (!param) return
  replaceFilter(
    index,
    bindFilterToParameter(filter, param, parameterOperators(param, fieldById(filter.fieldId), fieldsLookup)),
  )
}

function onParameterOperatorChange(index: number, operator: FilterOperator): void {
  const filter = activeFilters.value[index]
  if (filter) replaceFilter(index, { ...filter, operator })
}

function onOffsetChange(index: number, offset: ReportDateOffset | null): void {
  const filter = activeFilters.value[index]
  if (!filter) return
  const next: ReportFilter = { ...filter }
  delete next.dateOffset
  if (offset) next.dateOffset = offset
  replaceFilter(index, next)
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
  if (filter.parameterId !== undefined) {
    return `字段 #${filter.fieldId} ${op} 参数「${parameterOf(filter)?.name ?? filter.parameterId}」`
  }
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

    <ul
      v-if="template.sources.length > 1"
      class="source-panel__list"
      data-test="source-list"
    >
      <li
        v-for="s in template.sources"
        :key="s.id"
      >
        <button
          type="button"
          class="source-panel__item"
          :class="{ 'source-panel__item--active': !addingSource && s.id === activeSource?.id }"
          :aria-current="!addingSource && s.id === activeSource?.id ? 'true' : undefined"
          :title="s.name"
          :data-source-id="s.id"
          data-test="source-item"
          @click="selectSource(s.id)"
        >
          <span class="source-panel__item-name">{{ s.name }}</span>
          <span
            v-if="sourcesWithLinkProblem.has(s.id)"
            class="source-panel__item-warning"
            data-test="source-item-warning"
          >关联要处理</span>
        </button>
      </li>
    </ul>

    <!-- Empty state and add form -->
    <template v-if="!activeSource || addingSource">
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

    <el-button
      v-else
      class="source-panel__add"
      size="small"
      :disabled="readonly || template.sources.length >= MAX_SOURCES"
      :title="template.sources.length >= MAX_SOURCES ? `最多添加 ${MAX_SOURCES} 个数据来源` : undefined"
      data-test="add-source-btn"
      @click="openAddSource"
    >
      + 添加数据来源
    </el-button>

    <!-- Active source -->
    <div
      v-if="activeSource && !addingSource"
      :key="activeSource.id"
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
            :key="`${item.id}:${item.name}`"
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

      <div
        v-if="linkRows.length > 0"
        class="source-panel__filters"
        data-test="source-links"
      >
        <span class="source-panel__label">来源关联</span>
        <report-link-field
          v-for="row in linkRows"
          :key="row.cellId"
          :template="template"
          :source="activeSource"
          :cell-id="row.cellId"
          :used-by="row.usedBy"
          :review-links="reviewLinks"
          :datasets-by-id="datasetsById"
          :readonly="readonly"
          @change="(fieldId) => emit('set-link', activeSource!.id, row.cellId, fieldId)"
        />
      </div>

      <!-- Filters -->
      <div
        class="source-panel__filters"
        data-test="source-filters"
      >
        <div class="source-panel__filters-head">
          <span class="source-panel__label">
            筛选条件（{{ activeFilters.length }}/{{ MAX_SOURCE_FILTERS }}）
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
            <template v-if="activeDataset">
              <el-select
                v-if="parameters.length > 0 || filter.parameterId !== undefined"
                class="source-panel__filter-param"
                size="small"
                :model-value="filter.parameterId ?? FIXED_VALUE"
                :empty-values="[null, undefined]"
                :disabled="readonly"
                aria-label="筛选值来自"
                data-test="source-filter-parameter"
                @update:model-value="(id: string) => onFilterParameterChange(idx, id)"
              >
                <el-option
                  :value="FIXED_VALUE"
                  label="固定值"
                />
                <el-option
                  v-for="p in parameterOptionsFor(filter)"
                  :key="p.id"
                  :value="p.id"
                  :label="`参数：${p.name}`"
                  data-test="source-filter-parameter-option"
                />
                <el-option
                  v-if="filter.parameterId !== undefined && !parameterOf(filter)"
                  :value="filter.parameterId"
                  :label="`缺失参数 (${filter.parameterId})`"
                />
              </el-select>
              <span
                v-if="filterParameterError(filter)"
                class="source-panel__error"
                data-test="source-filter-parameter-error"
              >{{ filterParameterError(filter) }}</span>
            </template>

            <div
              v-if="activeDataset && filter.parameterId !== undefined"
              class="source-panel__filter-binding"
              data-test="source-filter-binding"
            >
              <el-select
                size="small"
                :model-value="filter.operator"
                :disabled="readonly"
                aria-label="筛选运算符"
                data-test="source-filter-parameter-operator"
                @update:model-value="(op: FilterOperator) => onParameterOperatorChange(idx, op)"
              >
                <el-option
                  v-for="op in operatorOptionsFor(filter)"
                  :key="op"
                  :value="op"
                  :label="parameterOperatorLabel(parameterOf(filter)?.type ?? 'SINGLE_SELECT', op)"
                />
              </el-select>
              <date-offset-input
                v-if="parameterOf(filter) && allowedOffsetUnits(parameterOf(filter)!.type).length > 0"
                :offset="filter.dateOffset"
                :units="allowedOffsetUnits(parameterOf(filter)!.type)"
                :readonly="readonly"
                @change="(o) => onOffsetChange(idx, o)"
              />
            </div>
            <filter-control
              v-else-if="activeDataset"
              :filter="filter"
              :field="fieldById(filter.fieldId)"
              :dataset-id="activeSource.datasetId"
              :readonly="readonly"
              :parse="parseStoredScalar"
              @operator="(op) => onFilterOperatorChange(idx, op)"
              @values="(vals) => onFilterValuesChange(idx, vals)"
            />
            <span
              v-if="filterNumberError(filter)"
              class="source-panel__error"
              role="alert"
              data-test="source-filter-number-error"
            >{{ filterNumberError(filter) }}</span>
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
                : '选择字段添加筛选条件'
            "
            aria-label="添加筛选条件"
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

.source-panel__list {
  display: flex;
  flex-direction: column;
  gap: 4px;
  margin: 0;
  padding: 0;
  list-style: none;
}

.source-panel__item {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
  width: 100%;
  padding: 5px 8px;
  border: 1px solid var(--el-border-color-lighter);
  border-radius: 4px;
  background: var(--el-bg-color);
  color: var(--el-text-color-regular);
  font: inherit;
  font-size: 13px;
  text-align: left;
  cursor: pointer;
}

.source-panel__item--active {
  border-color: var(--el-color-primary);
  background: var(--el-color-primary-light-9);
  color: var(--el-color-primary);
}

.source-panel__item-name {
  min-width: 0;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.source-panel__item-warning {
  flex: none;
  font-size: 12px;
  color: var(--el-color-danger);
}

.source-panel__add {
  align-self: flex-start;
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

.source-panel__filter-param {
  margin-top: 6px;
}

.source-panel__filter-binding {
  display: flex;
  flex-direction: column;
  gap: 6px;
  margin-top: 6px;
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
