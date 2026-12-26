<script setup lang="ts">
// Value control of one report parameter (openapi.yaml `ReportParameterValues`): single / multi select with
// or without candidates, date range, month. Used by the parameter bar and for fixed defaults in the designer.
// Text of the wrong type is emitted as it is; `checkParameterValue` reports it.
import { computed, ref, watch } from 'vue'
import { ElDatePicker, ElInput, ElOption, ElSelect } from 'element-plus'
import type { CellValue, ReportParameterType, ReportParameterValueType, ScalarValue } from '../api/types'
import ErrorNotice from '../components/common/ErrorNotice.vue'
import { formatFilterOptionLabel } from '../components/dashboard/filters'
import { useCandidateValues, type CandidateLoader } from '../composables/useCandidateValues'
import { isEmptyParameterValue, parseTypedScalar, valueTypeOf, type ReportParameterValue } from './parameterValues'

const props = withDefaults(
  defineProps<{
    type: ReportParameterType
    valueType?: ReportParameterValueType
    value: ReportParameterValue
    /** Name for assistive technology. */
    label: string
    /** Absent: free input, no candidates. */
    loadCandidates?: CandidateLoader
    /** Changes when the candidates come from somewhere else; what was loaded is dropped then. */
    candidateKey?: string
    disabled?: boolean
  }>(),
  { valueType: undefined, loadCandidates: undefined, candidateKey: '', disabled: false },
)

const emit = defineEmits<{ change: [value: ReportParameterValue] }>()

const valueType = computed(() => valueTypeOf(props))
const multiple = computed(() => props.type === 'MULTI_SELECT')
const isBoolean = computed(() => valueType.value === 'BOOLEAN')
const hasCandidates = computed(() => props.loadCandidates !== undefined && !isBoolean.value)

const candidates = useCandidateValues(() => (hasCandidates.value ? props.loadCandidates : undefined))
watch([() => props.candidateKey, () => props.type, valueType, hasCandidates], () => candidates.reset())

// ---- Selects ----

const selected = computed<ScalarValue[]>(() => {
  const raw: readonly CellValue[] = Array.isArray(props.value) ? props.value : [props.value]
  return raw.filter((v): v is ScalarValue => v !== null)
})
const options = computed<ScalarValue[]>(() =>
  isBoolean.value ? [true, false] : [...new Set([...candidates.values.value, ...selected.value])],
)

/** Typed entries (`allow-create`) arrive as strings; candidates already have the right type. */
function toTyped(v: ScalarValue): ScalarValue | null {
  if (valueType.value === 'STRING' || typeof v !== 'string') return v
  return parseTypedScalar(v, valueType.value)
}

function onSelect(next: ScalarValue | ScalarValue[] | null | undefined): void {
  if (Array.isArray(next)) {
    emit('change', [...new Set(next.map(toTyped).filter((v): v is ScalarValue => v !== null))])
  } else {
    emit('change', next === null || next === undefined ? null : toTyped(next))
  }
}

// ---- Free text ----

const draft = ref('')
watch(
  () => [props.value, valueType.value] as const,
  () => {
    const current = selected.value[0] ?? null
    // Keep "1." or "007" while it is being typed.
    if (parseTypedScalar(draft.value, valueType.value) !== current) draft.value = current === null ? '' : String(current)
  },
  { immediate: true },
)

function onText(raw: string): void {
  draft.value = raw
  emit('change', parseTypedScalar(raw, valueType.value))
}

// ---- Dates ----

const range = computed<[string | null, string | null]>(() => {
  const v: readonly CellValue[] = Array.isArray(props.value) ? props.value : []
  return [typeof v[0] === 'string' ? v[0] : null, typeof v[1] === 'string' ? v[1] : null]
})

function onRange(index: 0 | 1, picked: string | null | undefined): void {
  const next: [string | null, string | null] = [...range.value]
  next[index] = picked || null
  emit('change', isEmptyParameterValue(next) ? null : next)
}

const month = computed(() => (typeof props.value === 'string' ? props.value : undefined))
</script>

<template>
  <div
    class="param-input"
    data-test="param-input"
  >
    <el-date-picker
      v-if="type === 'MONTH'"
      class="param-input__month"
      size="small"
      type="month"
      format="YYYY-MM"
      value-format="YYYY-MM"
      clearable
      placeholder="选择月份"
      :disabled="disabled"
      :model-value="month"
      :aria-label="label"
      data-test="param-month"
      @update:model-value="(v: string | null) => emit('change', v || null)"
    />

    <div
      v-else-if="type === 'DATE_RANGE'"
      class="param-input__dates"
    >
      <el-date-picker
        class="param-input__date"
        size="small"
        type="date"
        format="YYYY-MM-DD"
        value-format="YYYY-MM-DD"
        clearable
        placeholder="开始日期"
        :disabled="disabled"
        :model-value="range[0] ?? undefined"
        :aria-label="`${label}开始日期`"
        data-test="param-date-start"
        @update:model-value="(v: string | null) => onRange(0, v)"
      />
      <span class="param-input__sep">至</span>
      <el-date-picker
        class="param-input__date"
        size="small"
        type="date"
        format="YYYY-MM-DD"
        value-format="YYYY-MM-DD"
        clearable
        placeholder="结束日期"
        :disabled="disabled"
        :model-value="range[1] ?? undefined"
        :aria-label="`${label}结束日期`"
        data-test="param-date-end"
        @update:model-value="(v: string | null) => onRange(1, v)"
      />
    </div>

    <template v-else-if="multiple || isBoolean || hasCandidates">
      <el-select
        class="param-input__select"
        size="small"
        clearable
        filterable
        :allow-create="!isBoolean"
        :default-first-option="!isBoolean"
        :reserve-keyword="false"
        :multiple="multiple"
        :remote="hasCandidates"
        :remote-method="hasCandidates ? candidates.search : undefined"
        :remote-show-suffix="hasCandidates"
        :loading="candidates.loading.value"
        :empty-values="[null, undefined]"
        :value-on-clear="() => undefined"
        :disabled="disabled"
        :model-value="multiple ? selected : selected[0]"
        :placeholder="isBoolean ? '请选择' : hasCandidates ? '选择或输入' : '输入后回车添加'"
        :no-data-text="hasCandidates ? '暂无候选值，可直接输入后回车添加' : '输入后回车添加'"
        no-match-text="无匹配候选值，按回车直接添加"
        :aria-label="label"
        data-test="param-select"
        @visible-change="candidates.onVisibleChange"
        @update:model-value="onSelect"
      >
        <el-option
          v-for="opt in options"
          :key="`${typeof opt}:${String(opt)}`"
          :value="opt"
          :label="formatFilterOptionLabel(opt)"
          data-test="param-option"
        />
      </el-select>
      <!-- Error first: a failed search keeps the previous, possibly truncated, list. -->
      <div
        v-if="candidates.error.value"
        class="param-input__hint param-input__hint--error"
        data-test="param-candidates-error"
      >
        <error-notice
          :message="candidates.error.value.message"
          :request-id="candidates.error.value.requestId"
        />
        可直接输入后回车添加
      </div>
      <span
        v-else-if="candidates.truncated.value"
        class="param-input__hint"
        data-test="param-candidates-truncated"
      >
        候选值过多，仅显示前 {{ candidates.values.value.length }} 项，可输入关键词搜索或直接输入后回车添加
      </span>
    </template>

    <el-input
      v-else
      class="param-input__text"
      size="small"
      clearable
      :placeholder="valueType === 'STRING' ? '输入文字' : '输入数字'"
      :disabled="disabled"
      :model-value="draft"
      :aria-label="label"
      data-test="param-text"
      @update:model-value="onText"
    />
  </div>
</template>

<style scoped>
.param-input {
  display: flex;
  flex-direction: column;
  gap: 2px;
  min-width: 0;
}

.param-input__select,
.param-input__text,
.param-input__month {
  width: 210px;
  max-width: 100%;
}

.param-input__dates {
  display: flex;
  align-items: center;
  gap: 6px;
}

.param-input__dates :deep(.el-date-editor.param-input__date) {
  width: 132px;
  min-width: 0;
}

.param-input__sep {
  font-size: 12px;
  color: var(--el-text-color-secondary);
}

.param-input__hint {
  max-width: 280px;
  font-size: 11px;
  line-height: 1.4;
  color: var(--el-text-color-secondary);
}

.param-input__hint--error {
  color: var(--el-color-danger);
}
</style>
