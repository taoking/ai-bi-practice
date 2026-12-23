<script setup lang="ts">
// Draws what a chart type module's `render` returned, by output kind (not by chart type: the
// container got the output from the registry). Emits `rendered` when the view is drawn, or
// `unsupported` for a kind with no view (none today; kept for kinds a new module may bring).
import { watch } from 'vue'
import type { Sort } from '../../api/types'
import type { ChartPoint, ChartRenderOutput } from '../../charts/index'
import DataTable from './DataTable.vue'
import EChart from './EChart.vue'
import type { ChartInteraction } from './interaction'
import KpiCard from './KpiCard.vue'
import PivotTable from './PivotTable.vue'

type DrawableOutput = Exclude<ChartRenderOutput, { kind: 'error' }>

const props = withDefaults(
  defineProps<{
    output: DrawableOutput
    /** The result was cut at the row limit (US-25). */
    truncated: boolean
    /** Table header sorting mode (US-42): `client` (default) or `server` (editor). */
    tableSortMode?: 'client' | 'server'
    /** Primary spec sort for the table header arrow in `server` mode. */
    activeSort?: Sort | null
    /** Clicks and highlighting (US-64); `null` (default): the chart takes no clicks. */
    interaction?: ChartInteraction | null
  }>(),
  { tableSortMode: 'client', activeSort: null, interaction: null },
)

const emit = defineEmits<{
  rendered: []
  unsupported: []
  'table-sort-change': [sort: Sort | null]
  'point-click': [point: ChartPoint]
}>()

/** Output kinds this component draws. */
const KINDS: readonly string[] = ['echarts', 'table', 'kpi', 'pivot'] satisfies DrawableOutput['kind'][]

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
    :interaction="interaction"
    @rendered="emit('rendered')"
    @point-click="emit('point-click', $event)"
  />
  <DataTable
    v-else-if="output.kind === 'table'"
    :columns="output.columns"
    :rows="output.rows"
    :page-size="output.pageSize"
    :truncated="truncated"
    :sort-mode="tableSortMode"
    :active-sort="activeSort"
    :interaction="interaction"
    @rendered="emit('rendered')"
    @point-click="emit('point-click', $event)"
    @sort-change="emit('table-sort-change', $event)"
  />
  <KpiCard
    v-else-if="output.kind === 'kpi'"
    :output="output"
    @rendered="emit('rendered')"
  />
  <PivotTable
    v-else-if="output.kind === 'pivot'"
    :output="output"
    @rendered="emit('rendered')"
  />
</template>
