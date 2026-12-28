<script setup lang="ts">
// Independent chart fetcher & renderer inside a dashboard grid card (PRD US-60, US-47, US-63).
// - Initial load and refresh read the saved spec and data, then publish one render snapshot.
//   Filter changes only replace the data request, keeping any spec read already in progress.
//   Newly added unsaved cards preview via `GET /api/charts/{chartId}/data`.
// - A busy data source (`QUERY_BUSY`) is retried twice while the card keeps loading; a newer request or
//   unmounting ends the retries with the request.
// - Single-card errors never affect sibling cards. Not visible any more (US-98): the page finds out what is not.
// - Clicks to filter other charts (US-64): the page keeps the selections; the card passes clicks on,
//   and reports what it shows (`frame`) so the page can offer fields and label selections.
// - Root sets `data-no-drag` so interacting with ECharts / DataTable never triggers GridStack drag.
import { computed, onBeforeUnmount, ref, shallowRef, watch } from 'vue'
import { getChart, getChartData } from '../../api/endpoints/charts'
import { getDashboardChartData } from '../../api/endpoints/dashboards'
import { isAbortError, isApiError } from '../../api/errors'
import type {
  ChartSpec,
  CrossFilterInput,
  CrossFilterSelection,
  DashboardChartDataRequest,
  DashboardFilterId,
  FilterValueInput,
  Id,
} from '../../api/types'
import { isResourceNotVisible } from '../../utils/visibility'
import ChartContainer, { type ChartError } from '../chart/ChartContainer.vue'
import ErrorNotice from '../common/ErrorNotice.vue'
import { rejectedCrossFilterSources, type ChartFrame } from './crossFilters'
import { isStaleFilterIdError } from './filters'
import { retryWhenBusy } from './retryWhenBusy'

export interface StaleFiltersEvent {
  reason: 'ignored' | 'deleted'
  filterIds?: DashboardFilterId[]
}

const props = withDefaults(
  defineProps<{
    dashboardId: Id
    chartId: Id
    filterValues: FilterValueInput[]
    /** The selections on other charts that apply to this one. */
    crossFilters?: CrossFilterInput[]
    /** Clicking this chart filters others. */
    selectable?: boolean
    /** What is selected on this chart. */
    selected?: readonly CrossFilterSelection[] | null
    /** Cross filtering from this chart is on, but stopped since its dimensions changed. */
    crossFilterStale?: boolean
    /** True when the chart is persisted in this dashboard on the backend; false for unsaved draft additions. */
    persisted?: boolean
    /** Bump to force a manual refresh. */
    refreshKey?: number
  }>(),
  {
    crossFilters: () => [],
    selectable: false,
    selected: null,
    crossFilterStale: false,
    persisted: true,
    refreshKey: 0,
  },
)

const emit = defineEmits<{
  'stale-filters': [event: StaleFiltersEvent]
  /** The backend ignored or rejected the selections of these source charts: the configuration changed. */
  'stale-cross-filters': [sourceChartIds: Id[]]
  'point-select': [selections: CrossFilterSelection[]]
  /** The user may not see the chart, or the dashboard, any more; the card shows the error as well. */
  'not-visible': []
  /** What the card shows now; `null` when nothing (any more). */
  frame: [frame: ChartFrame | null]
}>()

const rendered = shallowRef<ChartFrame | null>(null)
const error = ref<ChartError | null>(null)
const loading = ref(false)

let pendingSpec: { controller: AbortController; result: Promise<ChartSpec> } | null = null
let dataController: AbortController | null = null

const filterPayloadKey = computed(() =>
  JSON.stringify({
    filterValues: props.filterValues,
    ...(props.crossFilters.length > 0 ? { crossFilters: props.crossFilters } : {}),
  }),
)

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

  const { chartId, dashboardId, persisted } = props
  // Snapshot nested reactive values before the first attempt. Retries and export use the same body.
  const request: DashboardChartDataRequest = JSON.parse(filterPayloadKey.value)
  const currentSpec = reloadSpec ? undefined : pendingSpec?.result ?? rendered.value?.spec
  const specRead = Promise.resolve(currentSpec ?? fetchSpec(chartId))
  const retries = new AbortController()
  c.signal.addEventListener('abort', () => retries.abort())
  // Without a spec there is nothing to draw: its error must not wait for data retries.
  specRead.catch(() => retries.abort())
  const [spec, data] = await Promise.allSettled([
    specRead,
    retryWhenBusy(
      () =>
        persisted
          ? getDashboardChartData(dashboardId, chartId, request, c.signal)
          : getChartData(chartId, c.signal),
      retries.signal,
    ),
  ])
  if (dataController !== c) return
  dataController = null
  loading.value = false

  if (persisted) {
    const staleSources =
      data.status === 'fulfilled'
        ? data.value.ignoredCrossFilterChartIds ?? []
        : rejectedCrossFilterSources(data.reason, request.crossFilters ?? [])
    if (staleSources.length > 0) emit('stale-cross-filters', staleSources)
    if (data.status === 'fulfilled' && data.value.ignoredFilterIds?.length) {
      emit('stale-filters', { reason: 'ignored', filterIds: data.value.ignoredFilterIds })
    } else if (data.status === 'rejected' && isStaleFilterIdError(data.reason)) {
      emit('stale-filters', { reason: 'deleted' })
    }
  }
  if ([spec, data].some((r) => r.status === 'rejected' && isResourceNotVisible(r.reason))) emit('not-visible')
  if (spec.status === 'rejected') {
    pendingSpec = null
    rendered.value = null
    error.value = toChartError(spec.reason, '图表配置加载失败')
    return
  }
  if (data.status === 'rejected') {
    // The error replaces the chart. Retire its export request with the hidden result.
    rendered.value = null
    error.value = toChartError(data.reason, '图表数据加载失败')
    return
  }

  pendingSpec = null
  rendered.value = { spec: spec.value, result: data.value, request: persisted ? request : undefined }
}

watch(
  () => [props.dashboardId, props.chartId, props.persisted, filterPayloadKey.value, props.refreshKey] as const,
  ([dashboardId, chartId, persisted, , refreshKey], previous) => {
    const chartChanged = dashboardId !== previous?.[0] || chartId !== previous?.[1] || persisted !== previous?.[2]
    if (chartChanged) rendered.value = null
    void fetchFrame(chartChanged || refreshKey !== previous?.[4])
  },
  { immediate: true },
)

watch(rendered, (frame) => emit('frame', frame))

onBeforeUnmount(() => {
  emit('frame', null)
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
    <p
      v-if="crossFilterStale"
      class="dashboard-chart-card__stale"
      :data-test="`card-cross-filter-stale-${chartId}`"
    >
      联动已停用，图表的维度有改动
    </p>
    <ChartContainer
      v-if="rendered"
      :spec="rendered.spec"
      :result="rendered.result"
      :loading="loading"
      :error="error"
      table-sort-mode="client"
      :selectable="selectable"
      :selected="selected"
      @point-select="emit('point-select', $event)"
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

.dashboard-chart-card__stale {
  flex: none;
  margin: 0 0 4px;
  font-size: 12px;
  line-height: 1.4;
  color: var(--el-color-warning-dark-2);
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
