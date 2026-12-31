<script setup lang="ts">
// A number a condition compares with (#671). What cannot be stored exactly stays here as it was typed, with the reason,
// and is `null` in the template until it is corrected.
import { computed, ref, watch } from 'vue'
import { ElInput } from 'element-plus'
import { conditionNumberError, parseConditionNumber, type ConditionValue } from './conditionOps'

const props = defineProps<{ value: ConditionValue; label: string; readonly: boolean }>()
const emit = defineEmits<{ change: [value: number | null] }>()

const textOf = (value: ConditionValue) => (value === null ? '' : String(value))
const draft = ref(textOf(props.value))
const error = computed(
  () => conditionNumberError(draft.value) ?? (typeof props.value === 'string' ? conditionNumberError('') : null),
)

// Not after its own change: `1.0` and `-` would be typed over.
watch(
  () => props.value,
  (value) => {
    if (value !== parseConditionNumber(draft.value)) draft.value = textOf(value)
  },
)

function onInput(raw: string): void {
  draft.value = raw
  const value = parseConditionNumber(raw)
  if (value !== props.value) emit('change', value)
}
</script>

<template>
  <span class="condition-number">
    <el-input
      :model-value="draft"
      size="small"
      placeholder="数字"
      :disabled="readonly"
      :aria-label="label"
      :aria-invalid="error !== null"
      data-test="condition-value"
      @update:model-value="onInput"
    />
    <span
      v-if="error"
      class="condition-number__error"
      role="alert"
      data-test="condition-value-error"
    >{{ error }}</span>
  </span>
</template>

<style scoped>
.condition-number {
  display: flex;
  flex: 1;
  flex-direction: column;
  min-width: 0;
}

.condition-number__error {
  margin-top: 2px;
  color: var(--el-color-danger);
}
</style>
