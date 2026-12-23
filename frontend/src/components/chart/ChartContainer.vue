<script setup lang="ts">
// The one container every chart is shown in (US-47): loading, empty ("没有数据"), error (message +
// copyable request ID) and the chart itself. `data-render-state` on the root tells E2E tests and
// screenshots when the chart is drawn: `ready` only after ECharts' `finished` event, or once a
// table's rows are in the DOM. Fetching is the caller's job (useChartData, Sprint 3).
import { computed, inject, ref, watch } from 'vue'
import type { ChartSpec, CrossFilterSelection, QueryResult, Sort } from '../../api/types'
import { chartTypes, selectedPoints, type ChartPoint, type ChartRenderOutput } from '../../charts/index'
import ErrorNotice from '../common/ErrorNotice.vue'
import TruncatedNotice from '../common/TruncatedNotice.vue'
import ChartRenderer from './ChartRenderer.vue'
import { chartTypesKey } from './chartTypesKey'
import type { ChartInteraction } from './interaction'

export type RenderState = 'loading' | 'empty' | 'error' | 'ready'

/** What the container shows for a failed fetch; an `ApiError` fits. */
export interface ChartError {
  message: string
  requestId?: string
}

const props = withDefaults(
  defineProps<{
    /**
     * The spec `result` was fetched with. The two must match: the module maps the result's columns
     * by the spec's channels, so pass a new spec only together with its new result (a spec edited
     * while its query runs stays out until the result arrives).
     */
    spec: ChartSpec
    /** The query result for `spec`; `null` before the first fetch returns. */
    result?: QueryResult | null
    /** A fetch is running. The last chart stays visible underneath. */
    loading?: boolean
    error?: ChartError | null
    /** Table header sorting mode (US-42): `client` (default, view/dashboard) or `server` (editor). */
    tableSortMode?: 'client' | 'server'
    /**
     * The chart can be clicked to filter others (US-64); emits `point-select`. Off by default: the
     * chart then looks and behaves as if this did not exist. No effect on types without clicks.
     */
    selectable?: boolean
    /** The selection to highlight, while `selectable`. Nothing is highlighted when it is not on the chart. */
    selected?: readonly CrossFilterSelection[] | null
  }>(),
  { result: null, loading: false, error: null, tableSortMode: 'client', selectable: false, selected: null },
)

const emit = defineEmits<{
  'table-sort-change': [sort: Sort | null]
  /** A clickable part was clicked, the selected one included: the caller decides what that toggles. */
  'point-select': [selections: CrossFilterSelection[]]
}>()

const primarySort = computed<Sort | null>(() => {
  const sorts = 'sorts' in props.spec ? props.spec.sorts : undefined
  return sorts?.[0] ?? null
})

const registry = inject(chartTypesKey, chartTypes)

const UNSUPPORTED = '暂不支持显示这种图表'

/**
 * A result without rows: "没有数据", unless the chart type shows it itself (the KPI card's "—",
 * US-45; `drawsEmptyResult` of the module).
 */
const isEmpty = computed(() => {
  const result = props.result
  if (!result || result.rows.length > 0) return false
  const type = props.spec.chartType
  if (!registry.has(type)) return true
  const draws = registry.get(type).drawsEmptyResult
  return !(typeof draws === 'function' ? draws(result) : draws === true)
})

type DrawableOutput = Exclude<ChartRenderOutput, { kind: 'error' }>

/** The module's output for a result it draws, or why there is none. */
const rendering = computed<{ output: DrawableOutput } | { failure: string } | null>(() => {
  const result = props.result
  if (!result || isEmpty.value) return null
  try {
    const rendered = registry.render(props.spec, result)
    if (rendered.kind === 'error') return { failure: rendered.message }
    return { output: rendered }
  } catch (e) {
    console.error('chart render failed', e)
    return { failure: '图表绘制失败' }
  }
})
/** The chart type's own words for a truncated result, when it has them. */
const truncatedText = computed(() =>
  props.result && output.value ? registry.get(props.spec.chartType).truncatedNotice?.(props.result) : undefined,
)
const output = computed(() => (rendering.value && 'output' in rendering.value ? rendering.value.output : null))

/** What the points of the drawn result select; `null` when the chart cannot be clicked. */
const picker = computed(() =>
  props.selectable && props.result && output.value ? registry.picker(props.spec, props.result) : null,
)
const interaction = computed<ChartInteraction | null>(() => {
  const p = picker.value
  const drawable = output.value
  if (!p || !drawable) return null
  const isSelected = props.selected ? selectedPoints(p, props.selected) : null
  return {
    isClickable: (point) => p.pick(point) !== null,
    isSelected,
    series:
      drawable.kind === 'echarts'
        ? registry.get(props.spec.chartType).clickableSeries?.(drawable.option, isSelected)
        : undefined,
  }
})

function onPointClick(point: ChartPoint): void {
  // The loading layer stops the mouse, not the keyboard.
  const selections = props.loading ? null : picker.value?.pick(point)
  if (selections) emit('point-select', selections)
}

/** The view finished drawing the current output. */
const drawn = ref(false)
const unsupported = ref(false)
watch(output, () => {
  drawn.value = false
  unsupported.value = false
})

const failure = computed<ChartError | null>(() => {
  if (props.error) return props.error
  if (rendering.value && 'failure' in rendering.value) return { message: rendering.value.failure }
  if (unsupported.value) return { message: UNSUPPORTED }
  return null
})

const state = computed<RenderState>(() => {
  if (props.loading) return 'loading'
  if (failure.value) return 'error'
  if (!props.result) return 'loading'
  if (isEmpty.value) return 'empty'
  return drawn.value ? 'ready' : 'loading'
})

/** Keep the chart on screen while it draws, and while a new fetch runs over it. */
const showChart = computed(() => output.value !== null && !unsupported.value && (state.value === 'ready' || state.value === 'loading'))

// `drawn` belongs to the mounted view: once it is removed (e.g. an error was shown), the next view
// is a new ECharts instance or table and must signal again, even for the same output (PR #112).
watch(showChart, (shown) => {
  if (!shown) drawn.value = false
})
</script>

<template>
  <div
    class="chart-container"
    :data-render-state="state"
    data-testid="chart-container"
  >
    <div
      v-if="state === 'error' && failure"
      class="chart-container__message"
      data-testid="chart-error"
    >
      <ErrorNotice
        :message="failure.message"
        :request-id="failure.requestId"
      />
    </div>
    <div
      v-else-if="state === 'empty'"
      class="chart-container__message chart-container__empty"
      data-testid="chart-empty"
    >
      没有数据
    </div>
    <template v-else>
      <TruncatedNotice
        v-if="showChart && result?.truncated"
        :rows="result.rowCount"
        :text="truncatedText"
      />
      <div
        v-if="showChart && output"
        class="chart-container__body"
      >
        <ChartRenderer
          :output="output"
          :truncated="result?.truncated ?? false"
          :table-sort-mode="tableSortMode"
          :active-sort="primarySort"
          :interaction="interaction"
          @rendered="drawn = true"
          @unsupported="unsupported = true"
          @table-sort-change="emit('table-sort-change', $event)"
          @point-click="onPointClick"
        />
      </div>
      <div
        v-if="state === 'loading'"
        class="chart-container__loading"
        :class="{ 'chart-container__loading--over': showChart }"
        data-testid="chart-loading"
      >
        加载中…
      </div>
    </template>
  </div>
</template>

<style scoped>
.chart-container {
  position: relative;
  display: flex;
  flex-direction: column;
  width: 100%;
  height: 100%;
  min-height: 160px;
}

.chart-container__body {
  flex: 1;
  min-height: 0;
}

.chart-container__message,
.chart-container__loading {
  display: flex;
  flex: 1;
  align-items: center;
  justify-content: center;
  padding: 16px;
}

.chart-container__empty,
.chart-container__loading {
  color: var(--el-text-color-secondary);
}

.chart-container__loading--over {
  position: absolute;
  inset: 0;
  background: rgb(255 255 255 / 60%);
}
</style>
