<script setup lang="ts">
// Draws what a chart type module's `render` returned, by output kind (not by chart type: the
// container got the output from the registry). Emits `rendered` when the view is drawn, or
// `unsupported` for a kind with no view yet (`kpi` until #101).
import { watch } from 'vue'
import type { ChartRenderOutput } from '../../charts/index'
import DataTable from './DataTable.vue'
import EChart from './EChart.vue'

const props = defineProps<{
  output: ChartRenderOutput
  /** The result was cut at the row limit (US-25). */
  truncated: boolean
}>()

const emit = defineEmits<{ rendered: []; unsupported: [] }>()

/** Output kinds this component draws. */
const KINDS: readonly ChartRenderOutput['kind'][] = ['echarts', 'table']

// Every new output, not just a new kind: the container resets its state for each output.
watch(
  () => props.output,
  (output) => {
    if (!KINDS.includes(output.kind)) emit('unsupported')
  },
  { immediate: true },
)
</script>

<template>
  <EChart
    v-if="output.kind === 'echarts'"
    :option="output.option"
    @rendered="emit('rendered')"
  />
  <DataTable
    v-else-if="output.kind === 'table'"
    :columns="output.columns"
    :rows="output.rows"
    :page-size="output.pageSize"
    :truncated="truncated"
    @rendered="emit('rendered')"
  />
</template>
