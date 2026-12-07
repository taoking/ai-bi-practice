<script setup lang="ts">
// Independent chart fetcher & renderer inside a dashboard grid card (PRD US-60, US-47, US-63).
// - Initial load and refresh read the saved spec and data, then publish one render snapshot.
//   Filter changes only replace the data request, keeping any spec read already in progress.
//   Newly added unsaved cards preview via `GET /api/charts/{chartId}/data`.
// - Single-card errors never affect sibling cards.
// - Root sets `data-no-drag` so interacting with ECharts / DataTable never triggers GridStack drag.
import { computed, onBeforeUnmount, ref, shallowRef, watch } from 'vue'
import { getChart, getChartData } from '../../api/endpoints/charts'
import { getDashboardChartData } from '../../api/endpoints/dashboards'
import { isAbortError, isApiError } from '../../api/errors'
import type { ChartSpec, DashboardFilterId, FilterValueInput, Id, QueryResult } from '../../api/types'
import ChartContainer, { type ChartError } from '../chart/ChartContainer.vue'
import ErrorNotice from '../common/ErrorNotice.vue'
import { isStaleFilterIdError } from './filters'

export interface StaleFiltersEvent {
  reason: 'ignored' | 'deleted'
  filterIds?: DashboardFilterId[]
}

const props = withDefaults(
  defineProps<{
    dashboardId: Id
    chartId: Id
    filterValues: FilterValueInput[]
    /** True when the chart is persisted in this dashboard on the backend; false for unsaved draft additions. */
    persisted?: boolean
    /** Bump to force a manual refresh. */
    refreshKey?: number
  }>(),
  { persisted: true, refreshKey: 0 },
)

const emit = defineEmits<{
  'stale-filters': [event: StaleFiltersEvent]
}>()

const rendered = shallowRef<{ spec: ChartSpec; result: QueryResult } | null>(null)
const error = ref<ChartError | null>(null)
const loading = ref(false)

let pendingSpec: { controller: AbortController; result: Promise<ChartSpec> } | null = null
let dataController: AbortController | null = null

const filterPayloadKey = computed(() => JSON.stringify(props.filterValues))

function toChartError(e: unknown, fallbackMessage: string): ChartError | null {
  if (isAbortError(e)) return null
  if (isApiError(e)) {
    if (e.code === 'UNAUTHENTICATED') return null
    return { message: e.message, requestId: e.requestId }
  }
  console.error(fallbackMessage, e)
  return { message: fallbackMessage }
}

function fetchSpec(chartId: Id): Promise<ChartSpec> {
  pendingSpec?.controller.abort()
  const controller = new AbortController()
  const result = getChart(chartId, controller.signal).then((chart) => chart.spec)
  pendingSpec = { controller, result }
  return result
}

async function fetchFrame(reloadSpec: boolean): Promise<void> {
  dataController?.abort()
  const c = new AbortController()
  dataController = c
  loading.value = true
  error.value = null

  const { chartId, dashboardId, persisted, filterValues } = props
  const currentSpec = reloadSpec ? undefined : pendingSpec?.result ?? rendered.value?.spec
  const [spec, data] = await Promise.allSettled([
    currentSpec ?? fetchSpec(chartId),
    persisted
      ? getDashboardChartData(dashboardId, chartId, { filterValues }, c.signal)
      : getChartData(chartId, c.signal),
  ])
  if (dataController !== c) return
  dataController = null
  loading.value = false

  if (persisted) {
    if (data.status === 'fulfilled' && data.value.ignoredFilterIds?.length) {
      emit('stale-filters', { reason: 'ignored', filterIds: data.value.ignoredFilterIds })
    } else if (data.status === 'rejected' && isStaleFilterIdError(data.reason)) {
      emit('stale-filters', { reason: 'deleted' })
    }
  }
  if (spec.status === 'rejected') {
    pendingSpec = null
    rendered.value = null
    error.value = toChartError(spec.reason, '图表配置加载失败')
    return
  }
  if (data.status === 'rejected') {
    error.value = toChartError(data.reason, '图表数据加载失败')
    return
  }

  pendingSpec = null
  rendered.value = { spec: spec.value, result: data.value }
}

watch(
  () => [props.dashboardId, props.chartId, props.persisted, filterPayloadKey.value, props.refreshKey] as const,
  ([, chartId, , , refreshKey], previous) => {
    const chartChanged = chartId !== previous?.[1]
    if (chartChanged) rendered.value = null
    void fetchFrame(chartChanged || refreshKey !== previous?.[4])
  },
  { immediate: true },
)

onBeforeUnmount(() => {
  pendingSpec?.controller.abort()
  dataController?.abort()
  pendingSpec = null
  dataController = null
})
</script>

<template>
  <div
    class="dashboard-chart-card"
    data-no-drag
    :data-test="`dashboard-chart-card-${chartId}`"
  >
    <ChartContainer
      v-if="rendered"
      :spec="rendered.spec"
      :result="rendered.result"
      :loading="loading"
      :error="error"
      table-sort-mode="client"
    />
    <div
      v-else-if="error"
      class="dashboard-chart-card__fallback"
      data-render-state="error"
      data-testid="chart-container"
    >
      <ErrorNotice
        :message="error.message"
        :request-id="error.requestId"
      />
    </div>
    <div
      v-else
      class="dashboard-chart-card__fallback dashboard-chart-card__loading"
      data-render-state="loading"
      data-testid="chart-container"
    >
      加载中…
    </div>
  </div>
</template>

<style scoped>
.dashboard-chart-card {
  display: flex;
  flex: 1 1 0;
  flex-direction: column;
  width: 100%;
  height: 100%;
  min-height: 0;
  padding: 8px 12px;
  box-sizing: border-box;
  overflow: hidden;
}

.dashboard-chart-card__fallback {
  display: flex;
  flex: 1;
  align-items: center;
  justify-content: center;
  padding: 16px;
}

.dashboard-chart-card__loading {
  color: var(--el-text-color-secondary);
}
</style>
