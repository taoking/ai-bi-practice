<script setup lang="ts">
// One conditional format: what to compare with, and how the cell looks then (#671, openapi.yaml `ReportCondition`).
import { computed } from 'vue'
import { ElButton, ElCheckbox, ElInput, ElOption, ElOptionGroup, ElSelect } from 'element-plus'
import type { ReportCondition, ReportConditionOperator } from '../api/types'
import {
  CONDITION_KINDS,
  CONDITION_OPERATOR_LABELS,
  CONDITION_OPERATORS,
  conditionErrors,
  conditionMisfit,
  kindOf,
  kindsFor,
  valuesOf,
  withComparison,
  withEffect,
  withValue,
  type ConditionCellType,
  type ConditionKind,
} from './conditionOps'
import ReportColorInput from './ReportColorInput.vue'
import ReportConditionNumber from './ReportConditionNumber.vue'

const props = defineProps<{
  condition: ReportCondition
  index: number
  count: number
  cellType: ConditionCellType
  /** What the backend said about this one. */
  problems: readonly string[]
  /** Changes when the conditions are moved around: what is half typed belongs to another one then. */
  inputKey: string
  readonly: boolean
}>()

const emit = defineEmits<{ change: [condition: ReportCondition]; move: [to: number]; remove: [] }>()

const name = computed(() => `第 ${props.index + 1} 条`)
const kind = computed(() => kindOf(props.condition))
const errors = computed(() => conditionErrors(props.condition))
const misfit = computed(() => conditionMisfit(props.cellType, props.condition))
const allowed = computed(() => kindsFor(props.cellType))
const messages = computed(() =>
  [misfit.value, kind.value === 'text' ? errors.value.values[0] : null, errors.value.whole, ...props.problems].filter(Boolean),
)

const KIND_LABELS: Readonly<Record<ConditionKind, string>> = { number: '比较数字', text: '比较文字', empty: '有没有值' }
/** `等于` is in two groups, so the kind is part of the choice. */
const choiceOf = (of: ConditionKind, operator: ReportConditionOperator) => `${of}:${operator}`
const groups = computed(() =>
  CONDITION_KINDS.filter((k) => allowed.value.includes(k) || k === kind.value).map((k) => ({
    kind: k,
    label: allowed.value.includes(k) ? KIND_LABELS[k] : `${KIND_LABELS[k]}（这个格子不能用）`,
    // Of a kind that does not fit only the current one is there, to be shown.
    operators: CONDITION_OPERATORS[k].filter((o) => allowed.value.includes(k) || o === props.condition.operator),
  })),
)

function onChoose(choice: string): void {
  const [chosen, operator] = choice.split(':') as [ConditionKind, ReportConditionOperator]
  emit('change', withComparison(props.condition, chosen, operator))
}
</script>

<template>
  <li
    class="condition"
    :class="{ 'condition--wrong': messages.length > 0 }"
    role="group"
    :aria-label="`${name}条件`"
    data-test="condition-row"
  >
    <div class="condition__line">
      <strong>{{ name }}</strong>
      <span class="condition__spacer" />
      <el-button
        link
        size="small"
        :disabled="readonly || index === 0"
        :aria-label="`上移${name}`"
        data-test="condition-up"
        @click="emit('move', index - 1)"
      >
        上移
      </el-button>
      <el-button
        link
        size="small"
        :disabled="readonly || index === count - 1"
        :aria-label="`下移${name}`"
        data-test="condition-down"
        @click="emit('move', index + 1)"
      >
        下移
      </el-button>
      <el-button
        link
        size="small"
        type="danger"
        :disabled="readonly"
        :aria-label="`删除${name}`"
        data-test="condition-remove"
        @click="emit('remove')"
      >
        删除
      </el-button>
    </div>
    <div class="condition__line condition__line--top">
      <el-select
        :model-value="choiceOf(kind, condition.operator)"
        class="condition__operator"
        size="small"
        :disabled="readonly"
        :aria-label="`${name}的比较方式`"
        data-test="condition-operator"
        @update:model-value="onChoose"
      >
        <el-option-group
          v-for="group in groups"
          :key="group.kind"
          :label="group.label"
        >
          <el-option
            v-for="operator in group.operators"
            :key="operator"
            :value="choiceOf(group.kind, operator)"
            :label="CONDITION_OPERATOR_LABELS[operator]"
          />
        </el-option-group>
      </el-select>
      <template v-if="kind === 'number'">
        <template
          v-for="(_, i) in errors.values"
          :key="`${inputKey}:${i}`"
        >
          <span v-if="i > 0">～</span>
          <report-condition-number
            :value="valuesOf(condition)[i] ?? null"
            :label="errors.values.length > 1 ? `${name}的第 ${i + 1} 个值` : `${name}的值`"
            :readonly="readonly"
            @change="(v) => emit('change', withValue(condition, i, v))"
          />
        </template>
      </template>
      <el-input
        v-else-if="kind === 'text'"
        :model-value="String(valuesOf(condition)[0] ?? '')"
        size="small"
        placeholder="文字"
        :disabled="readonly"
        :aria-label="`${name}的值`"
        :aria-invalid="errors.values[0] !== null"
        data-test="condition-value"
        @update:model-value="(v: string) => emit('change', withValue(condition, 0, v))"
      />
    </div>
    <report-color-input
      :key="`${inputKey}:color`"
      label="字色"
      :value="condition.style.color"
      :readonly="readonly"
      data-test="condition-color"
      @change="(color) => emit('change', withEffect(condition, { color }))"
    />
    <report-color-input
      :key="`${inputKey}:background`"
      label="底色"
      :value="condition.style.backgroundColor"
      :readonly="readonly"
      data-test="condition-background"
      @change="(backgroundColor) => emit('change', withEffect(condition, { backgroundColor }))"
    />
    <el-checkbox
      size="small"
      :model-value="condition.style.bold === true"
      :disabled="readonly"
      data-test="condition-bold"
      @update:model-value="(v) => emit('change', withEffect(condition, { bold: v === true }))"
    >
      加粗
    </el-checkbox>
    <p
      v-for="message in messages"
      :key="message!"
      class="condition__error"
      role="alert"
      data-test="condition-error"
    >
      {{ message }}
    </p>
  </li>
</template>

<style scoped>
.condition {
  display: grid;
  gap: 6px;
  padding: 8px;
  border: 1px solid var(--el-border-color-lighter);
  border-radius: 4px;
}

.condition--wrong {
  border-color: var(--el-color-danger);
}

.condition__line {
  display: flex;
  align-items: center;
  gap: 6px;
}

.condition__line .el-button {
  margin: 0;
}

.condition__line--top {
  align-items: flex-start;
}

.condition__spacer {
  flex: 1;
}

.condition__operator {
  flex: none;
  width: 104px;
}

.condition__error {
  margin: 0;
  color: var(--el-color-danger);
}
</style>
