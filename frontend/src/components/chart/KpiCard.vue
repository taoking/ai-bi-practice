<script setup lang="ts">
// KPI card view (US-45): the measure's value, and with a target the target and the achievement
// rate (percent, one decimal). No value, a zero target or an empty result → "—". Emits
// `rendered` once the current numbers are in the DOM (US-47 `data-render-state`).
import { computed, nextTick, onMounted, watch } from 'vue'
import type { CellValue, DataType } from '../../api/types'
import { EMPTY_CELL, formatCell, formatNumber } from '../../utils/format'

const props = defineProps<{
  label: string
  value: CellValue
  dataType: DataType
  target?: number
  rate?: number | null
}>()

const emit = defineEmits<{ rendered: [] }>()

const valueText = computed(() => formatCell(props.value, { dataType: props.dataType }))
const targetText = computed(() => (props.target === undefined ? null : formatNumber(props.target)))
const rateText = computed(() =>
  typeof props.rate === 'number' && Number.isFinite(props.rate) ? `${(props.rate * 100).toFixed(1)}%` : EMPTY_CELL,
)

async function signalRendered(): Promise<void> {
  await nextTick()
  emit('rendered')
}

onMounted(() => void signalRendered())
watch(
  () => [props.label, props.value, props.dataType, props.target, props.rate],
  () => void signalRendered(),
  { flush: 'post' },
)
</script>

<template>
  <div
    class="kpi-card"
    data-testid="kpi-card"
  >
    <div class="kpi-card__label">
      {{ label }}
    </div>
    <div
      class="kpi-card__value"
      data-testid="kpi-value"
    >
      {{ valueText }}
    </div>
    <div
      v-if="targetText !== null"
      class="kpi-card__target"
    >
      <span>目标 <span data-testid="kpi-target">{{ targetText }}</span></span>
      <span>达成率 <span data-testid="kpi-rate">{{ rateText }}</span></span>
    </div>
  </div>
</template>

<style scoped>
.kpi-card {
  display: flex;
  flex-direction: column;
  align-items: center;
  justify-content: center;
  gap: 8px;
  height: 100%;
  padding: 16px;
  text-align: center;
}

.kpi-card__label {
  font-size: 14px;
  color: var(--el-text-color-secondary);
}

.kpi-card__value {
  font-size: 36px;
  font-weight: 600;
  line-height: 1.2;
  color: var(--el-text-color-primary);
  word-break: break-all;
}

.kpi-card__target {
  display: flex;
  gap: 16px;
  font-size: 13px;
  color: var(--el-text-color-regular);
}
</style>
