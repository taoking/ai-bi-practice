<script setup lang="ts">
// Operator picker and value input(s) for one chart-level filter (PRD US-35, US-40, US-52).
// Lists only the operators allowed for the field's data type; string `IN`/`NOT_IN` uses a
// remote-searchable multi-select backed by `GET /api/datasets/{id}/fields/{fieldId}/values` with
// `allow-create` so manual input always stays available (e.g. when candidates are truncated or
// unavailable). Numeric `IN` keeps comma-separated manual input.
import { computed, onBeforeUnmount, ref, watch } from 'vue'
import { ElButton, ElDatePicker, ElInput, ElOption, ElSelect } from 'element-plus'
import { listDatasetFieldValues } from '../../api/endpoints/datasets'
import { isAbortError } from '../../api/errors'
import type { DatasetField, DataType, Filter, FilterOperator, ScalarValue } from '../../api/types'
import { describeCandidateError } from '../../utils/candidateError'
import type { ChartError } from '../chart/ChartContainer.vue'
import ErrorNotice from '../common/ErrorNotice.vue'
import { OPERATOR_LABELS, operatorsFor } from './fieldZoneState'
import {
  filterValueKind,
  formatListValues,
  formatScalarValue,
  isDateOnlyValue,
  parseBetweenInputs,
  parseListInput,
  parseScalarInput,
} from './filterState'

/** Debounce for remote candidate search (`q`, US-35). */
const CANDIDATE_SEARCH_DEBOUNCE_MS = 250
/** Max length of `ValuesQ` in openapi.yaml. */
const MAX_VALUES_Q = 64

const props = withDefaults(
  defineProps<{
    filter: Filter
    field?: DatasetField
    /** Dataset ID for fetching string `IN`/`NOT_IN` candidate values (US-35). */
    datasetId?: number
    readonly?: boolean
    /** Turns typed text into a value; reports pass one that refuses to round numbers (#565). */
    parse?: (raw: string, dataType: DataType) => ScalarValue | null
  }>(),
  // A function prop's default is the function itself, not a factory.
  { field: undefined, datasetId: undefined, readonly: false, parse: parseScalarInput },
)

const emit = defineEmits<{
  operator: [operator: FilterOperator]
  values: [values: ScalarValue[]]
}>()

const dataType = computed<DataType>(() => props.field?.dataType ?? 'STRING')
const fieldLabel = computed(() => props.field?.displayName ?? `字段 ${props.filter.fieldId}`)
const allowedOperators = computed<readonly FilterOperator[]>(() =>
  props.field ? operatorsFor(props.field) : [],
)
const kind = computed(() => filterValueKind(props.filter.operator))
const values = computed<readonly ScalarValue[]>(() => props.filter.values ?? [])
const isStringList = computed(() => kind.value === 'list' && dataType.value === 'STRING')
const canFetchCandidates = computed(
  () => isStringList.value && props.datasetId !== undefined && !props.readonly,
)

// ---- String IN / NOT_IN candidate dropdown (US-35, US-52) ----

const candidates = ref<string[]>([])
const candidatesLoading = ref(false)
const candidatesTruncated = ref(false)
const candidatesError = ref<ChartError | null>(null)
const candidatesLoaded = ref(false)
let lastQuery = ''
let searchTimer: ReturnType<typeof setTimeout> | null = null
let candidatesController: AbortController | null = null

const stringListValues = computed<string[]>(() => values.value.map((v) => String(v)))

const stringListOptions = computed<string[]>(() => {
  const seen = new Set<string>()
  const out: string[] = []
  for (const v of candidates.value) {
    if (!seen.has(v)) {
      seen.add(v)
      out.push(v)
    }
  }
  for (const v of stringListValues.value) {
    if (!seen.has(v)) {
      seen.add(v)
      out.push(v)
    }
  }
  return out
})

function cancelCandidateFetch(): void {
  if (searchTimer !== null) {
    clearTimeout(searchTimer)
    searchTimer = null
  }
  candidatesController?.abort()
  candidatesController = null
  candidatesLoading.value = false
}

function resetCandidates(): void {
  cancelCandidateFetch()
  candidates.value = []
  candidatesTruncated.value = false
  candidatesError.value = null
  candidatesLoaded.value = false
  lastQuery = ''
}

watch(
  () => [props.datasetId, props.filter.fieldId, isStringList.value] as const,
  () => resetCandidates(),
)

onBeforeUnmount(() => cancelCandidateFetch())

async function fetchCandidates(q: string): Promise<void> {
  if (!canFetchCandidates.value || props.datasetId === undefined) return
  cancelCandidateFetch()
  const c = new AbortController()
  candidatesController = c
  candidatesLoading.value = true
  candidatesError.value = null
  try {
    const res = await listDatasetFieldValues(
      props.datasetId,
      props.filter.fieldId,
      q ? { q } : {},
      c.signal,
    )
    if (candidatesController !== c) return
    const seen = new Set<string>()
    const next: string[] = []
    for (const v of res.values) {
      const s = String(v)
      if (!seen.has(s)) {
        seen.add(s)
        next.push(s)
      }
    }
    candidates.value = next
    candidatesTruncated.value = res.truncated
    candidatesLoaded.value = true
    lastQuery = q
  } catch (e) {
    if (candidatesController !== c || isAbortError(e)) return
    candidatesError.value = describeCandidateError(e)
  } finally {
    if (candidatesController === c) {
      candidatesLoading.value = false
      candidatesController = null
    }
  }
}

function onDropdownVisibleChange(visible: boolean): void {
  if (!visible || !canFetchCandidates.value) return
  if (!candidatesLoaded.value || lastQuery !== '') {
    void fetchCandidates('')
  }
}

function onCandidateSearch(raw: string): void {
  if (!canFetchCandidates.value) return
  if (searchTimer !== null) {
    clearTimeout(searchTimer)
    searchTimer = null
  }
  const q = raw.trim().slice(0, MAX_VALUES_Q)
  searchTimer = setTimeout(() => {
    searchTimer = null
    void fetchCandidates(q)
  }, CANDIDATE_SEARCH_DEBOUNCE_MS)
}

function onStringListChange(next: string[]): void {
  const seen = new Set<string>()
  const out: string[] = []
  for (const item of next) {
    if (item === '' || seen.has(item)) continue
    seen.add(item)
    out.push(item)
  }
  emit('values', out)
}

// ---- DATETIME whole-day vs exact-timestamp mode ----

// DATETIME supports YYYY-MM-DD (whole day) or YYYY-MM-DDTHH:mm:ss (exact timestamp);
// preserve the format of an already-saved filter without silently rewriting it.
const datetimeDateOnly = ref(
  dataType.value === 'DATETIME' && values.value.length > 0 && values.value.every((v) => isDateOnlyValue(v)),
)

watch(
  () => [props.filter.fieldId, dataType.value, values.value] as const,
  ([, type, vals]) => {
    if (type !== 'DATETIME') {
      datetimeDateOnly.value = false
      return
    }
    if (vals.length > 0) {
      if (vals.every((v) => isDateOnlyValue(v))) datetimeDateOnly.value = true
      else if (vals.every((v) => typeof v === 'string' && v.includes('T'))) datetimeDateOnly.value = false
    }
  },
)

function toggleDatetimeMode(): void {
  datetimeDateOnly.value = !datetimeDateOnly.value
  singleDraft.value = ''
  betweenStartDraft.value = ''
  betweenEndDraft.value = ''
  if (values.value.length > 0) emit('values', [])
}

const datePickerType = computed(() =>
  dataType.value === 'DATETIME' && !datetimeDateOnly.value ? 'datetime' : 'date',
)
const dateDisplayFormat = computed(() =>
  datePickerType.value === 'datetime' ? 'YYYY-MM-DD HH:mm:ss' : 'YYYY-MM-DD',
)
const dateValueFormat = computed(() =>
  datePickerType.value === 'datetime' ? 'YYYY-MM-DDTHH:mm:ss' : 'YYYY-MM-DD',
)

// Local drafts so typing trailing commas / decimal points / minus signs, or picking the end
// date before the start date (or clearing the start date) in BETWEEN, does not jump or overwrite.
const singleDraft = ref(formatScalarValue(values.value[0]))
const listDraft = ref(formatListValues(values.value))
const betweenStartDraft = ref(formatScalarValue(values.value[0]))
const betweenEndDraft = ref(formatScalarValue(values.value[1]))

function sameValues(a: readonly ScalarValue[], b: readonly ScalarValue[]): boolean {
  return a.length === b.length && a.every((v, i) => v === b[i])
}

watch(
  () => [props.filter.fieldId, props.filter.operator, values.value, dataType.value] as const,
  ([fieldId, , vals, type], old) => {
    const fieldChanged = old !== undefined && fieldId !== old[0]
    const parsedSingle = props.parse(singleDraft.value, type)
    if (fieldChanged || !sameValues(parsedSingle === null ? [] : [parsedSingle], vals)) {
      singleDraft.value = formatScalarValue(vals[0])
    }
    if (fieldChanged || !sameValues(parseListInput(listDraft.value, type, props.parse), vals)) {
      listDraft.value = formatListValues(vals)
    }
    if (fieldChanged || !sameValues(parseBetweenInputs(betweenStartDraft.value, betweenEndDraft.value, type, props.parse), vals)) {
      betweenStartDraft.value = formatScalarValue(vals[0])
      betweenEndDraft.value = formatScalarValue(vals[1])
    }
  },
)

function onSingleInput(raw: string): void {
  singleDraft.value = raw
  const parsed = props.parse(raw, dataType.value)
  emit('values', parsed === null ? [] : [parsed])
}

function onListInput(raw: string): void {
  listDraft.value = raw
  emit('values', parseListInput(raw, dataType.value, props.parse))
}

function onBetweenInput(which: 'start' | 'end', raw: string): void {
  if (which === 'start') betweenStartDraft.value = raw
  else betweenEndDraft.value = raw
  emit('values', parseBetweenInputs(betweenStartDraft.value, betweenEndDraft.value, dataType.value, props.parse))
}

function onBooleanChange(v: boolean | '' | undefined): void {
  emit('values', typeof v === 'boolean' ? [v] : [])
}

function onDateSingleChange(v: string | null): void {
  emit('values', v ? [v] : [])
}

function onDateBetweenChange(which: 'start' | 'end', v: string | null): void {
  if (which === 'start') betweenStartDraft.value = v ?? ''
  else betweenEndDraft.value = v ?? ''
  emit('values', parseBetweenInputs(betweenStartDraft.value, betweenEndDraft.value, dataType.value, props.parse))
}

const isNumeric = computed(() => dataType.value === 'INTEGER' || dataType.value === 'DECIMAL')
const isDateLike = computed(() => dataType.value === 'DATE' || dataType.value === 'DATETIME')
const boolValue = computed<boolean | ''>(() => (typeof values.value[0] === 'boolean' ? values.value[0] : ''))
</script>

<template>
  <div
    class="filter-control"
    data-test="filter-control"
    @dragstart.stop.prevent
  >
    <el-select
      class="filter-control__operator"
      size="small"
      :model-value="filter.operator"
      :disabled="readonly || allowedOperators.length === 0"
      :aria-label="`${fieldLabel}的筛选运算符`"
      data-test="filter-operator-select"
      @update:model-value="(v: FilterOperator) => emit('operator', v)"
    >
      <el-option
        v-for="op in allowedOperators"
        :key="op"
        :value="op"
        :label="OPERATOR_LABELS[op]"
        :data-test="`op-${op}`"
      />
    </el-select>

    <template v-if="kind !== 'none'">
      <!-- BOOLEAN -->
      <el-select
        v-if="dataType === 'BOOLEAN'"
        class="filter-control__value"
        size="small"
        clearable
        placeholder="请选择"
        :disabled="readonly"
        :model-value="boolValue"
        :aria-label="`${fieldLabel}的筛选值`"
        data-test="filter-bool-select"
        @update:model-value="onBooleanChange"
      >
        <el-option
          :value="true"
          label="是"
          data-test="bool-true"
        />
        <el-option
          :value="false"
          label="否"
          data-test="bool-false"
        />
      </el-select>

      <!-- DATE / DATETIME -->
      <div
        v-else-if="isDateLike"
        class="filter-control__dates"
      >
        <template v-if="kind === 'single'">
          <el-date-picker
            class="filter-control__date"
            size="small"
            :type="datePickerType"
            :format="dateDisplayFormat"
            :value-format="dateValueFormat"
            :disabled="readonly"
            :model-value="formatScalarValue(values[0]) || undefined"
            :placeholder="datePickerType === 'datetime' ? '选择日期时间' : '选择日期'"
            data-test="filter-date-input"
            @update:model-value="onDateSingleChange"
          />
        </template>
        <template v-else-if="kind === 'between'">
          <el-date-picker
            class="filter-control__date"
            size="small"
            :type="datePickerType"
            :format="dateDisplayFormat"
            :value-format="dateValueFormat"
            :disabled="readonly"
            :model-value="betweenStartDraft || undefined"
            placeholder="开始"
            data-test="filter-between-start"
            @update:model-value="(v: string | null) => onDateBetweenChange('start', v)"
          />
          <span class="filter-control__sep">至</span>
          <el-date-picker
            class="filter-control__date"
            size="small"
            :type="datePickerType"
            :format="dateDisplayFormat"
            :value-format="dateValueFormat"
            :disabled="readonly"
            :model-value="betweenEndDraft || undefined"
            placeholder="结束"
            data-test="filter-between-end"
            @update:model-value="(v: string | null) => onDateBetweenChange('end', v)"
          />
        </template>
        <el-button
          v-if="dataType === 'DATETIME' && !readonly"
          link
          size="small"
          class="filter-control__mode"
          data-test="datetime-mode-toggle"
          @click="toggleDatetimeMode"
        >
          {{ datetimeDateOnly ? '按日期' : '含时间' }}
        </el-button>
      </div>

      <!-- BETWEEN for INTEGER / DECIMAL -->
      <div
        v-else-if="kind === 'between'"
        class="filter-control__between"
      >
        <el-input
          class="filter-control__num"
          size="small"
          :disabled="readonly"
          :model-value="betweenStartDraft"
          placeholder="最小值"
          :aria-label="`${fieldLabel}最小值`"
          data-test="filter-between-start"
          @update:model-value="(v: string) => onBetweenInput('start', v)"
        />
        <span class="filter-control__sep">至</span>
        <el-input
          class="filter-control__num"
          size="small"
          :disabled="readonly"
          :model-value="betweenEndDraft"
          placeholder="最大值"
          :aria-label="`${fieldLabel}最大值`"
          data-test="filter-between-end"
          @update:model-value="(v: string) => onBetweenInput('end', v)"
        />
      </div>

      <!-- STRING IN / NOT_IN: remote-searchable multi-select with manual entry (US-35, US-52) -->
      <div
        v-else-if="isStringList"
        class="filter-control__list-wrap"
      >
        <el-select
          class="filter-control__list-select"
          size="small"
          multiple
          filterable
          allow-create
          default-first-option
          remote-show-suffix
          :reserve-keyword="false"
          :remote="canFetchCandidates"
          :remote-method="canFetchCandidates ? onCandidateSearch : undefined"
          :loading="candidatesLoading"
          :disabled="readonly"
          :model-value="stringListValues"
          placeholder="选择或输入值"
          no-data-text="暂无候选值，可直接输入后回车添加"
          no-match-text="无匹配候选值，按回车直接添加"
          :aria-label="`${fieldLabel}的筛选值列表`"
          data-test="filter-list-select"
          @visible-change="onDropdownVisibleChange"
          @update:model-value="onStringListChange"
        >
          <el-option
            v-for="opt in stringListOptions"
            :key="opt"
            :value="opt"
            :label="opt"
            data-test="filter-candidate-option"
          />
        </el-select>
        <!-- Error first: a failed search keeps the previous, possibly truncated, list. -->
        <div
          v-if="candidatesError"
          class="filter-control__hint filter-control__hint--error"
          data-test="filter-candidates-error"
        >
          <ErrorNotice
            :message="candidatesError.message"
            :request-id="candidatesError.requestId"
          />
          可直接输入后回车添加
        </div>
        <p
          v-else-if="candidatesTruncated"
          class="filter-control__hint"
          data-test="filter-candidates-truncated"
        >
          候选值过多，仅显示前 {{ candidates.length }} 项，可输入关键词搜索或直接输入后回车添加
        </p>
      </div>

      <!-- Numeric IN (comma-separated manual input) -->
      <el-input
        v-else-if="kind === 'list'"
        class="filter-control__value"
        size="small"
        :disabled="readonly"
        :model-value="listDraft"
        placeholder="多个值用逗号分隔"
        :aria-label="`${fieldLabel}的筛选值列表`"
        data-test="filter-list-input"
        @update:model-value="onListInput"
      />

      <!-- Single STRING / INTEGER / DECIMAL -->
      <el-input
        v-else
        class="filter-control__value"
        size="small"
        :disabled="readonly"
        :model-value="singleDraft"
        :placeholder="isNumeric ? '输入数值' : '输入值'"
        :aria-label="`${fieldLabel}的筛选值`"
        data-test="filter-value-input"
        @update:model-value="onSingleInput"
      />
    </template>
  </div>
</template>

<style scoped>
.filter-control {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 6px;
  margin-top: 6px;
}

.filter-control__operator {
  flex: none;
  width: 96px;
}

.filter-control__value {
  flex: 1;
  min-width: 110px;
}

.filter-control__list-wrap {
  display: flex;
  flex: 1;
  flex-direction: column;
  gap: 2px;
  min-width: 140px;
}

.filter-control__list-select {
  width: 100%;
}

.filter-control__hint {
  margin: 0;
  font-size: 11px;
  line-height: 1.4;
  color: var(--el-text-color-secondary);
}

.filter-control__hint--error {
  overflow-wrap: anywhere;
  color: var(--el-color-warning);
}

.filter-control__between,
.filter-control__dates {
  display: flex;
  flex: 1;
  flex-wrap: wrap;
  align-items: center;
  gap: 4px;
  min-width: 140px;
}

.filter-control__num {
  flex: 1;
  min-width: 64px;
}

.filter-control__date {
  flex: 1;
  min-width: 120px;
}

.filter-control__sep {
  font-size: 12px;
  color: var(--el-text-color-secondary);
}

.filter-control__mode {
  font-size: 11px;
}
</style>
