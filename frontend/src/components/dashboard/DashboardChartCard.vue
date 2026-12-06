<script setup lang="ts">
// Independent chart fetcher & renderer inside a dashboard grid card (PRD US-60, US-47, US-63).
// - Fetches `Chart.spec` via `GET /api/charts/{chartId}` and data independently via
//   `POST /api/dashboards/{id}/charts/{chartId}/data` (with `AbortController` to avoid stale
//   overwrites). Newly added unsaved cards in edit mode preview via `GET /api/charts/{chartId}/data`.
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

const spec = shallowRef<ChartSpec | null>(null)
const specError = ref<ChartError | null>(null)
const loadingSpec = ref(false)

const result = shallowRef<QueryResult | null>(null)
const dataError = ref<ChartError | null>(null)
const loadingData = ref(false)

let specController: AbortController | null = null
let dataController: AbortController | null = null
let disposed = false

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

async function fetchSpec(chartId: Id): Promise<void> {
  specController?.abort()
  const c = new AbortController()
  specController = c
  loadingSpec.value = true
  specError.value = null
  try {
    const loaded = await getChart(chartId, c.signal)
    if (disposed || specController !== c) return
    spec.value = loaded.spec
  } catch (e) {
    if (disposed || specController !== c) return
    const err = toChartError(e, '图表配置加载失败')
    if (err) specError.value = err
  } finally {
    if (specController === c) {
      loadingSpec.value = false
      specController = null
    }
  }
}

async function fetchData(): Promise<void> {
  dataController?.abort()
  const c = new AbortController()
  dataController = c
  loadingData.value = true
  dataError.value = null
  try {
    const data = props.persisted
      ? await getDashboardChartData(
          props.dashboardId,
          props.chartId,
          { filterValues: props.filterValues },
          c.signal,
        )
      : await getChartData(props.chartId, c.signal)
    if (disposed || dataController !== c) return
    result.value = data
    if (props.persisted && data.ignoredFilterIds && data.ignoredFilterIds.length > 0) {
      emit('stale-filters', { reason: 'ignored', filterIds: data.ignoredFilterIds })
    }
  } catch (e) {
    if (disposed || dataController !== c) return
    if (props.persisted && isStaleFilterIdError(e)) {
      emit('stale-filters', { reason: 'deleted' })
    }
    const err = toChartError(e, '图表数据加载失败')
    if (err) dataError.value = err
  } finally {
    if (dataController === c) {
      loadingData.value = false
      dataController = null
    }
  }
}

watch(
  () => props.chartId,
  (chartId) => {
    spec.value = null
    specError.value = null
    result.value = null
    dataError.value = null
    void fetchSpec(chartId)
  },
  { immediate: true },
)

watch(
  () => [props.dashboardId, props.chartId, props.persisted, filterPayloadKey.value, props.refreshKey] as const,
  ([, chartId]) => {
    if (spec.value === null && !loadingSpec.value) {
      void fetchSpec(chartId)
    }
    void fetchData()
  },
  { immediate: true },
)

onBeforeUnmount(() => {
  disposed = true
  specController?.abort()
  dataController?.abort()
  specController = null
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
      v-if="spec"
      :spec="spec"
      :result="result"
      :loading="loadingData"
      :error="dataError"
      table-sort-mode="client"
    />
    <div
      v-else-if="specError"
      class="dashboard-chart-card__fallback"
      data-render-state="error"
      data-testid="chart-container"
    >
      <ErrorNotice
        :message="specError.message"
        :request-id="specError.requestId"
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
