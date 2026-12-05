<script setup lang="ts">
// Operator picker and value input(s) for one chart-level filter (PRD US-40, US-52).
// Lists only the operators allowed for the field's data type; string `IN`/`NOT_IN` uses
// comma-separated manual input in Sprint 3 (US-35 candidate values arrive in Sprint 4).
import { computed, ref, watch } from 'vue'
import { ElButton, ElDatePicker, ElInput, ElOption, ElSelect } from 'element-plus'
import type { DatasetField, DataType, Filter, FilterOperator, ScalarValue } from '../../api/types'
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

const props = withDefaults(
  defineProps<{
    filter: Filter
    field?: DatasetField
    readonly?: boolean
  }>(),
  { field: undefined, readonly: false },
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
    const parsedSingle = parseScalarInput(singleDraft.value, type)
    if (fieldChanged || !sameValues(parsedSingle === null ? [] : [parsedSingle], vals)) {
      singleDraft.value = formatScalarValue(vals[0])
    }
    if (fieldChanged || !sameValues(parseListInput(listDraft.value, type), vals)) {
      listDraft.value = formatListValues(vals)
    }
    if (fieldChanged || !sameValues(parseBetweenInputs(betweenStartDraft.value, betweenEndDraft.value, type), vals)) {
      betweenStartDraft.value = formatScalarValue(vals[0])
      betweenEndDraft.value = formatScalarValue(vals[1])
    }
  },
)

function onSingleInput(raw: string): void {
  singleDraft.value = raw
  const parsed = parseScalarInput(raw, dataType.value)
  emit('values', parsed === null ? [] : [parsed])
}

function onListInput(raw: string): void {
  listDraft.value = raw
  emit('values', parseListInput(raw, dataType.value))
}

function onBetweenInput(which: 'start' | 'end', raw: string): void {
  if (which === 'start') betweenStartDraft.value = raw
  else betweenEndDraft.value = raw
  emit('values', parseBetweenInputs(betweenStartDraft.value, betweenEndDraft.value, dataType.value))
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
  emit('values', parseBetweenInputs(betweenStartDraft.value, betweenEndDraft.value, dataType.value))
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

      <!-- IN / NOT_IN (comma-separated manual input) -->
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
