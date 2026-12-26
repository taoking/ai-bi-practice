<script setup lang="ts">
// `dateOffset` of a filter with a date parameter (openapi.yaml `ReportDateOffset`): shifts the parameter's
// value, e.g. one month back. "不偏移" = no `dateOffset`.
import { computed, ref, watch } from 'vue'
import { ElInputNumber, ElOption, ElSelect } from 'element-plus'
import type { ReportDateOffset } from '../api/types'
import { MAX_OFFSET_AMOUNT, OFFSET_UNIT_LABELS } from './parameterOps'

type Direction = 'NONE' | 'BACK' | 'FORWARD'

const props = defineProps<{
  offset: ReportDateOffset | undefined
  units: readonly ReportDateOffset['unit'][]
  readonly: boolean
}>()

const emit = defineEmits<{ change: [offset: ReportDateOffset | null] }>()

const direction = computed<Direction>(() =>
  props.offset === undefined ? 'NONE' : props.offset.amount < 0 ? 'BACK' : 'FORWARD',
)
const unit = computed(() => props.offset?.unit ?? defaultUnit())
/** Also what the field goes back to when it is emptied. */
const amount = ref(1)
watch(
  () => props.offset,
  (offset) => {
    amount.value = offset ? Math.abs(offset.amount) : 1
  },
  { immediate: true },
)

function defaultUnit(): ReportDateOffset['unit'] {
  return props.units.includes('MONTH') ? 'MONTH' : props.units[0]
}

function update(nextDirection: Direction, nextAmount: number, nextUnit: ReportDateOffset['unit']): void {
  if (nextDirection === 'NONE') {
    emit('change', null)
    return
  }
  const back = nextDirection === 'BACK' && nextAmount !== 0 // no -0
  emit('change', { unit: nextUnit, amount: back ? -nextAmount : nextAmount })
}
</script>

<template>
  <div
    class="date-offset"
    data-test="date-offset"
  >
    <el-select
      class="date-offset__direction"
      size="small"
      :model-value="direction"
      :disabled="readonly"
      aria-label="时间偏移方向"
      data-test="date-offset-direction"
      @update:model-value="(d: Direction) => update(d, amount || 1, unit)"
    >
      <el-option
        value="NONE"
        label="不偏移"
      />
      <el-option
        value="BACK"
        label="往前"
      />
      <el-option
        value="FORWARD"
        label="往后"
      />
    </el-select>
    <template v-if="offset">
      <el-input-number
        class="date-offset__amount"
        size="small"
        :min="0"
        :max="MAX_OFFSET_AMOUNT"
        :step="1"
        step-strictly
        controls-position="right"
        :disabled="readonly"
        :model-value="amount"
        aria-label="时间偏移量"
        data-test="date-offset-amount"
        @update:model-value="(v: number | null | undefined) => update(direction, v ?? amount, unit)"
      />
      <el-select
        class="date-offset__unit"
        size="small"
        :model-value="unit"
        :disabled="readonly"
        aria-label="时间偏移单位"
        data-test="date-offset-unit"
        @update:model-value="(u: ReportDateOffset['unit']) => update(direction, amount, u)"
      >
        <el-option
          v-for="u in units"
          :key="u"
          :value="u"
          :label="OFFSET_UNIT_LABELS[u]"
        />
      </el-select>
    </template>
  </div>
</template>

<style scoped>
.date-offset {
  display: flex;
  align-items: center;
  gap: 6px;
}

.date-offset__direction,
.date-offset__unit {
  flex: 1;
  min-width: 0;
}

.date-offset__amount {
  width: 96px;
}
</style>
