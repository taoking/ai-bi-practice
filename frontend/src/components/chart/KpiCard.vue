<script setup lang="ts">
// KPI card view (US-45): the measure's value, and with a target the target and the achievement
// rate (percent, one decimal). No value, a zero target or an empty result → "—". Emits
// `rendered` once the current output is in the DOM (US-47 `data-render-state`): for every new
// output object, even one with the same numbers (a refetch), like DataTable and EChart (PR #120).
import { computed, nextTick, onMounted, watch } from 'vue'
import type { ChartRenderOutput } from '../../charts/index'
import { EMPTY_CELL, formatCell, formatNumber } from '../../utils/format'

const props = defineProps<{ output: Extract<ChartRenderOutput, { kind: 'kpi' }> }>()

const emit = defineEmits<{ rendered: [] }>()

const valueText = computed(() => formatCell(props.output.value, { dataType: props.output.dataType }))
const targetText = computed(() => (props.output.target === undefined ? null : formatNumber(props.output.target)))
const rateText = computed(() => {
  const rate = props.output.rate
  return typeof rate === 'number' && Number.isFinite(rate) ? `${(rate * 100).toFixed(1)}%` : EMPTY_CELL
})

async function signalRendered(): Promise<void> {
  await nextTick()
  emit('rendered')
}

onMounted(() => void signalRendered())
// By reference: the container waits for a signal for each new output.
watch(
  () => props.output,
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
      {{ output.label }}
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
