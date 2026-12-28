<script setup lang="ts">
// Settings of one report parameter in the designer (openapi.yaml `ReportParameter`, PRD US-96, #565):
// name, type, required, where the options come from, default value.
import { computed, ref, watch } from 'vue'
import { ElButton, ElInput, ElOption, ElSelect, ElSwitch } from 'element-plus'
import { listDatasetFieldValues } from '../api/endpoints/datasets'
import type {
  Dataset,
  DatasetField,
  ReportParameter,
  ReportParameterType,
  ReportParameterValueType,
  ReportRelativePreset,
} from '../api/types'
import ErrorNotice from '../components/common/ErrorNotice.vue'
import NotGrantedNotice from '../components/common/NotGrantedNotice.vue'
import { useAuthStore } from '../stores/auth'
import { GRANTED_ONLY_NOTICE } from '../utils/datasourceAccess'
import { DATA_TYPE_LABELS } from '../utils/format'
import { calendarDay, isKnownTimeZone } from '../utils/serverTimeZone'
import {
  allowedValueTypes,
  effectiveValueType,
  isOptionField,
  isSelectType,
  MAX_PARAMETER_NAME_LENGTH,
  PARAMETER_TYPE_LABELS,
  PARAMETER_TYPES,
  validateParameterName,
  type ParameterPatch,
} from './parameterOps'
import {
  checkParameterValue,
  formatParameterValue,
  isEmptyParameterValue,
  RELATIVE_PRESET_LABELS,
  RELATIVE_PRESETS_BY_TYPE,
  resolveRelativePreset,
  type ReportParameterValue,
} from './parameterValues'
import type { ReportViewError } from './renderError'
import ReportParameterInput from './ReportParameterInput.vue'
import { storedNumberError } from './storedNumbers'
import { usableReportFields, type DatasetFieldsLookup } from './templateOps'
import { useDatasetSearch } from './useDatasetSearch'

const props = defineProps<{
  parameter: ReportParameter
  parameters: readonly ReportParameter[]
  readonly: boolean
  datasetsById: ReadonlyMap<number, Dataset>
  datasetLoadingIds: ReadonlySet<number>
  datasetNotGrantedIds: ReadonlySet<number>
  datasetErrors: ReadonlyMap<number, ReportViewError>
}>()

const emit = defineEmits<{
  update: [patch: ParameterPatch]
  remove: []
  'load-dataset': [datasetId: number, force: boolean]
}>()

const auth = useAuthStore()

const fieldsLookup: DatasetFieldsLookup = (datasetId) => props.datasetsById.get(datasetId)?.fields

// ---- Name ----

const nameDraft = ref('')
watch(
  () => props.parameter.name,
  (name) => {
    if (nameDraft.value.trim() !== name) nameDraft.value = name
  },
  { immediate: true },
)
const nameError = computed(() => validateParameterName(nameDraft.value, props.parameters, props.parameter.id))

function onNameInput(value: string): void {
  nameDraft.value = value
  if (nameError.value === null && value.trim() !== props.parameter.name) emit('update', { name: value })
}

function onNameBlur(): void {
  nameDraft.value = props.parameter.name
}

// ---- Type ----

const valueType = computed(() => effectiveValueType(props.parameter, fieldsLookup))

function onTypeChange(type: ReportParameterType): void {
  if (type === props.parameter.type) return
  optionMode.value = isSelectType(type) ? optionMode.value : 'FREE'
  pendingDatasetId.value = undefined
  emit('update', { type })
}

// ---- Options ----

const { datasetsLoading, showGrantedOnly, noDataText, searchDatasets, ensureDatasets, datasetOptions } =
  useDatasetSearch()

type OptionMode = 'FREE' | 'DATASET'
const optionMode = ref<OptionMode>('FREE')
/** Picked, but not in the template yet: an option source needs the field as well. */
const pendingDatasetId = ref<number>()
const candidateKey = computed(() => {
  const source = props.parameter.optionSource
  return source ? `${source.datasetId}:${source.fieldId}` : ''
})
// By key, not by object: every edit of the template makes new objects.
watch(
  candidateKey,
  (key) => {
    pendingDatasetId.value = undefined
    if (key !== '') optionMode.value = 'DATASET'
  },
  { immediate: true },
)

const optionDatasetId = computed(() => pendingDatasetId.value ?? props.parameter.optionSource?.datasetId)
const optionFieldId = computed(() =>
  pendingDatasetId.value === undefined ? props.parameter.optionSource?.fieldId : undefined,
)
const datasetSelectOptions = computed(() => {
  const id = optionDatasetId.value
  return datasetOptions(id, id === undefined ? undefined : props.datasetsById.get(id)?.name)
})
const optionDataset = computed(() =>
  optionDatasetId.value === undefined ? undefined : props.datasetsById.get(optionDatasetId.value),
)
const optionDatasetLoading = computed(
  () => optionDatasetId.value !== undefined && props.datasetLoadingIds.has(optionDatasetId.value),
)
const optionDatasetNotGranted = computed(
  () => optionDatasetId.value !== undefined && props.datasetNotGrantedIds.has(optionDatasetId.value),
)
const optionDatasetError = computed(() =>
  optionDatasetId.value === undefined ? undefined : props.datasetErrors.get(optionDatasetId.value),
)

const optionFields = computed<DatasetField[]>(() => {
  const fields = optionDataset.value?.fields ?? []
  const usable = usableReportFields(fields).filter((f) => isOptionField(props.parameter.type, f))
  const current = fields.find((f) => f.id === optionFieldId.value)
  return current && !usable.includes(current) ? [current, ...usable] : usable
})
const optionFieldMissing = computed(
  () => optionFieldId.value !== undefined && !optionFields.value.some((f) => f.id === optionFieldId.value),
)

function onOptionModeChange(mode: OptionMode): void {
  optionMode.value = mode
  pendingDatasetId.value = undefined
  if (mode === 'FREE' && props.parameter.optionSource) emit('update', { optionSource: null })
}

function onOptionDatasetChange(datasetId: number): void {
  if (datasetId === props.parameter.optionSource?.datasetId) {
    pendingDatasetId.value = undefined
    return
  }
  pendingDatasetId.value = datasetId
  emit('load-dataset', datasetId, props.datasetErrors.has(datasetId))
}

function onOptionFieldChange(fieldId: number): void {
  const datasetId = optionDatasetId.value
  if (datasetId !== undefined) emit('update', { optionSource: { datasetId, fieldId } })
}

// ---- Default value ----

type DefaultMode = 'NONE' | 'FIXED' | 'RELATIVE'
/** "固定值" stays chosen while its value is still, or again, empty: an empty default cannot be stored. */
const fixedChosen = ref(false)
watch([() => props.parameter.type, valueType], () => {
  fixedChosen.value = false
})
const defaultMode = computed<DefaultMode>(
  () => props.parameter.defaultValue?.mode ?? (fixedChosen.value ? 'FIXED' : 'NONE'),
)
const fixedValue = computed<ReportParameterValue>(() =>
  props.parameter.defaultValue?.mode === 'FIXED' ? props.parameter.defaultValue.value : null,
)
const relativePreset = computed(() =>
  props.parameter.defaultValue?.mode === 'RELATIVE' ? props.parameter.defaultValue.preset : undefined,
)
const presets = computed(() => RELATIVE_PRESETS_BY_TYPE[props.parameter.type] ?? [])
const fixedError = computed(
  () =>
    checkParameterValue({ type: props.parameter.type, valueType: valueType.value }, fixedValue.value) ??
    storedNumberError([fixedValue.value].flat(), valueType.value),
)

function presetHint(preset: ReportRelativePreset): string {
  const timeZone = auth.serverTimeZone
  const rule = `按服务器时区（${timeZone}）计算`
  if (!isKnownTimeZone(timeZone)) return rule
  const value = resolveRelativePreset(props.parameter.type, preset, calendarDay(timeZone, new Date()))
  return `${rule}，现在是 ${formatParameterValue(value)}`
}

function onDefaultModeChange(mode: DefaultMode): void {
  fixedChosen.value = mode === 'FIXED'
  if (mode === 'RELATIVE') emit('update', { defaultValue: { mode: 'RELATIVE', preset: presets.value[0] } })
  else if (props.parameter.defaultValue) emit('update', { defaultValue: null })
}

function onFixedChange(value: ReportParameterValue): void {
  fixedChosen.value = true
  emit('update', {
    defaultValue: value === null || isEmptyParameterValue(value) ? null : { mode: 'FIXED', value },
  })
}

const candidateLoader = computed(() => {
  const source = props.parameter.optionSource
  if (!source) return undefined
  return (q: string, signal: AbortSignal) =>
    listDatasetFieldValues(source.datasetId, source.fieldId, q ? { q } : {}, signal)
})
</script>

<template>
  <li
    class="param-editor"
    :data-parameter-id="parameter.id"
    data-test="parameter-editor"
  >
    <div class="param-editor__top">
      <el-input
        :model-value="nameDraft"
        size="small"
        :maxlength="MAX_PARAMETER_NAME_LENGTH"
        :disabled="readonly"
        placeholder="参数名称"
        aria-label="参数名称"
        data-test="parameter-name"
        @update:model-value="onNameInput"
        @blur="onNameBlur"
      />
      <el-button
        link
        type="danger"
        size="small"
        :disabled="readonly"
        data-test="remove-parameter"
        @click="emit('remove')"
      >
        删除
      </el-button>
    </div>
    <span
      v-if="nameError"
      class="param-editor__error"
      data-test="parameter-name-error"
    >{{ nameError }}</span>

    <div class="param-editor__row">
      <label class="param-editor__field">
        <span class="param-editor__label">类型</span>
        <el-select
          :model-value="parameter.type"
          size="small"
          :disabled="readonly"
          aria-label="参数类型"
          data-test="parameter-type"
          @update:model-value="onTypeChange"
        >
          <el-option
            v-for="t in PARAMETER_TYPES"
            :key="t"
            :value="t"
            :label="PARAMETER_TYPE_LABELS[t]"
          />
        </el-select>
      </label>
      <label
        v-if="valueType"
        class="param-editor__field"
      >
        <span class="param-editor__label">值类型{{ parameter.optionSource ? '（随字段）' : '' }}</span>
        <el-select
          :model-value="valueType"
          size="small"
          :disabled="readonly || parameter.optionSource !== undefined"
          aria-label="参数值类型"
          data-test="parameter-value-type"
          @update:model-value="(v: ReportParameterValueType) => emit('update', { valueType: v })"
        >
          <el-option
            v-for="v in allowedValueTypes(parameter.type)"
            :key="v"
            :value="v"
            :label="DATA_TYPE_LABELS[v]"
          />
        </el-select>
      </label>
      <label class="param-editor__switch">
        <span class="param-editor__label">必填</span>
        <el-switch
          size="small"
          :model-value="parameter.required ?? false"
          :disabled="readonly"
          aria-label="必填"
          data-test="parameter-required"
          @update:model-value="(v: string | number | boolean) => emit('update', { required: v === true })"
        />
      </label>
    </div>

    <template v-if="isSelectType(parameter.type)">
      <label class="param-editor__field">
        <span class="param-editor__label">候选值</span>
        <el-select
          :model-value="optionMode"
          size="small"
          :disabled="readonly"
          aria-label="候选值来源"
          data-test="parameter-option-mode"
          @update:model-value="onOptionModeChange"
        >
          <el-option
            value="FREE"
            label="没有候选值，自由输入"
          />
          <el-option
            value="DATASET"
            label="数据集字段的取值"
          />
        </el-select>
      </label>
      <template v-if="optionMode === 'DATASET'">
        <div class="param-editor__row">
          <label class="param-editor__field">
            <span class="param-editor__label">数据集</span>
            <el-select
              :model-value="optionDatasetId"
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
              aria-label="候选值数据集"
              data-test="parameter-option-dataset"
              @visible-change="(v: boolean) => v && ensureDatasets()"
              @update:model-value="onOptionDatasetChange"
            >
              <el-option
                v-for="d in datasetSelectOptions"
                :key="`${d.id}:${d.name}`"
                :value="d.id"
                :label="d.name"
              />
            </el-select>
          </label>
          <label class="param-editor__field">
            <span class="param-editor__label">字段</span>
            <el-select
              :model-value="optionFieldId"
              size="small"
              filterable
              :loading="optionDatasetLoading"
              :disabled="readonly || !optionDataset"
              no-data-text="没有可用的字段"
              placeholder="选择字段"
              aria-label="候选值字段"
              data-test="parameter-option-field"
              @update:model-value="onOptionFieldChange"
            >
              <el-option
                v-for="f in optionFields"
                :key="f.id"
                :value="f.id"
                :label="`${f.displayName}（${DATA_TYPE_LABELS[f.dataType]}）`"
              />
              <el-option
                v-if="optionFieldMissing"
                :value="optionFieldId!"
                :label="`字段 #${optionFieldId}`"
              />
            </el-select>
          </label>
        </div>
        <p
          v-if="showGrantedOnly"
          class="param-editor__hint"
        >
          {{ GRANTED_ONLY_NOTICE }}
        </p>
        <not-granted-notice v-if="optionDatasetNotGranted" />
        <div
          v-else-if="optionDatasetError"
          class="param-editor__error"
          data-test="parameter-option-dataset-error"
        >
          <error-notice
            :message="optionDatasetError.message"
            :request-id="optionDatasetError.requestId"
          />
          <el-button
            size="small"
            link
            type="primary"
            data-test="parameter-option-dataset-retry"
            @click="emit('load-dataset', optionDatasetId!, true)"
          >
            重试加载字段
          </el-button>
        </div>
        <p
          v-else-if="optionFieldId === undefined"
          class="param-editor__hint param-editor__hint--warning"
          data-test="parameter-option-pending"
        >
          选好数据集和字段后才生效。
        </p>
        <p
          v-else
          class="param-editor__hint"
        >
          发布后，可见范围内的用户都能看到这个字段的全部取值。
        </p>
      </template>
    </template>

    <label class="param-editor__field">
      <span class="param-editor__label">默认值</span>
      <el-select
        :model-value="defaultMode"
        size="small"
        :disabled="readonly"
        aria-label="默认值方式"
        data-test="parameter-default-mode"
        @update:model-value="onDefaultModeChange"
      >
        <el-option
          value="NONE"
          label="没有默认值"
        />
        <el-option
          value="FIXED"
          label="固定值"
        />
        <el-option
          v-if="presets.length > 0"
          value="RELATIVE"
          label="相对日期"
        />
      </el-select>
    </label>
    <template v-if="defaultMode === 'FIXED'">
      <report-parameter-input
        :type="parameter.type"
        :value-type="valueType"
        :value="fixedValue"
        :label="`${parameter.name}的默认值`"
        :load-candidates="candidateLoader"
        :candidate-key="candidateKey"
        :disabled="readonly"
        @change="onFixedChange"
      />
      <span
        v-if="fixedError"
        class="param-editor__error"
        data-test="parameter-default-error"
      >{{ fixedError }}</span>
      <span
        v-else-if="isEmptyParameterValue(fixedValue)"
        class="param-editor__hint param-editor__hint--warning"
        data-test="parameter-default-empty"
      >还没有填，相当于没有默认值。</span>
    </template>
    <template v-else-if="defaultMode === 'RELATIVE' && relativePreset">
      <el-select
        :model-value="relativePreset"
        size="small"
        :disabled="readonly"
        aria-label="相对日期"
        data-test="parameter-default-preset"
        @update:model-value="(p: ReportRelativePreset) => emit('update', { defaultValue: { mode: 'RELATIVE', preset: p } })"
      >
        <el-option
          v-for="p in presets"
          :key="p"
          :value="p"
          :label="RELATIVE_PRESET_LABELS[p]"
        />
      </el-select>
      <span
        class="param-editor__hint"
        data-test="parameter-default-preset-hint"
      >{{ presetHint(relativePreset) }}</span>
    </template>
  </li>
</template>

<style scoped>
.param-editor {
  display: flex;
  flex-direction: column;
  gap: 6px;
  padding: 8px;
  border: 1px solid var(--el-border-color-lighter);
  border-radius: 4px;
  background: var(--el-bg-color);
}

.param-editor__top,
.param-editor__row {
  display: flex;
  align-items: flex-end;
  gap: 8px;
}

.param-editor__field {
  display: flex;
  flex: 1;
  flex-direction: column;
  gap: 2px;
  min-width: 0;
}

.param-editor__switch {
  display: flex;
  flex: none;
  flex-direction: column;
  gap: 2px;
}

.param-editor__label {
  font-size: 12px;
  color: var(--el-text-color-secondary);
}

.param-editor__hint {
  margin: 0;
  font-size: 11px;
  line-height: 1.4;
  color: var(--el-text-color-secondary);
}

.param-editor__hint--warning {
  color: var(--el-color-warning-dark-2);
}

.param-editor__error {
  font-size: 12px;
  color: var(--el-color-danger);
}
</style>
