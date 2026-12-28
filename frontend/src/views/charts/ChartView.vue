<script setup lang="ts">
// Chart view page (PRD US-51, US-42 client table sort, US-47, AC-01; all roles, 架构 §3.2):
// `/charts/:id`. Renders the saved chart ONLY (no editor) using `GET /api/charts/{id}` and
// `GET /api/charts/{id}/data` so VIEWER can read without touching dataset or preview endpoints.
// "查看 SQL" (US-94) is offered to ADMIN and EDITOR; the page does not know the dataset kind, so an
// EDITOR's 403 on a SQL dataset is shown inside the dialog.
// Not visible to the user (按人可见范围设计 §8.3), from the start or found out by any later request: the whole page says
// so in place and shows nothing of the chart.
// Table charts keep client-side header sorting on the fetched rows (`table-sort-mode="client"`).
import { computed, onBeforeUnmount, ref, shallowRef, watch } from 'vue'
import { useRouter } from 'vue-router'
import { ElButton, ElMessage, ElTag } from 'element-plus'
import { deleteChart, getChart, getChartData, getChartSql } from '../../api/endpoints/charts'
import { isAbortError, isApiError, type ApiError } from '../../api/errors'
import type { Chart, QueryResult } from '../../api/types'
import ChartContainer, { type ChartError } from '../../components/chart/ChartContainer.vue'
import ChartExportButton from '../../components/chart/ChartExportButton.vue'
import ViewSqlDialog, { type ViewSqlRequest } from '../../components/chart/ViewSqlDialog.vue'
import ResourceNotVisible from '../../components/common/ResourceNotVisible.vue'
import VisibilityDialog from '../../components/common/VisibilityDialog.vue'
import { useAuthStore } from '../../stores/auth'
import { formatDateTime } from '../../utils/format'
import { handleApiError } from '../../utils/handleError'
import {
  applyVisibility,
  isResourceNotVisible,
  visibilityLabel,
  visibilityTagType,
  type VisibilityChange,
} from '../../utils/visibility'
import { chartTypeLabel, confirmDeleteChart, explainChartDeleteError } from './chartLabels'

const props = defineProps<{ chartId: number }>()

const LIST_ROUTE = '/charts'

const router = useRouter()
const auth = useAuthStore()

const chart = shallowRef<Chart | null>(null)
const result = shallowRef<QueryResult | null>(null)
const loadingMeta = ref(false)
const loadingData = ref(false)
const dataError = ref<ChartError | null>(null)
const notVisible = shallowRef<ApiError | null>(null)
const deleting = ref(false)
const visibilityOpen = ref(false)
const viewSqlRequest = shallowRef<ViewSqlRequest | null>(null)

let metaController: AbortController | null = null
let dataController: AbortController | null = null
let disposed = false

const canEdit = computed(() => chart.value !== null && auth.can('chart.edit', chart.value))
const canViewSql = computed(() => auth.can('chart.viewSql'))
const canSetVisibility = computed(() => chart.value !== null && auth.can('chart.visibility', chart.value))
const canDelete = computed(() => chart.value !== null && auth.can('chart.delete', chart.value))

function abortData(): void {
  dataController?.abort()
  dataController = null
  loadingData.value = false
}

/** Everything of the chart goes, also what was loaded while it could be seen. */
function reset(): void {
  metaController?.abort()
  metaController = null
  loadingMeta.value = false
  abortData()
  chart.value = null
  result.value = null
  dataError.value = null
  notVisible.value = null
  viewSqlRequest.value = null
  visibilityOpen.value = false
}

function showNotVisible(e: ApiError): void {
  reset()
  notVisible.value = e
}

async function fetchData(id: number): Promise<void> {
  abortData()
  const c = new AbortController()
  dataController = c
  loadingData.value = true
  dataError.value = null
  try {
    const data = await getChartData(id, c.signal)
    if (disposed || dataController !== c) return
    result.value = data
  } catch (e) {
    if (disposed || dataController !== c) return
    if (isAbortError(e)) return
    if (isResourceNotVisible(e)) {
      showNotVisible(e)
    } else if (isApiError(e)) {
      if (e.code === 'UNAUTHENTICATED') return
      dataError.value = { message: e.message, requestId: e.requestId }
    } else {
      console.error('chart data fetch failed', e)
      dataError.value = { message: '图表加载失败' }
    }
  } finally {
    if (dataController === c) loadingData.value = false
  }
}

async function load(): Promise<void> {
  reset()
  const id = props.chartId
  const c = new AbortController()
  metaController = c
  loadingMeta.value = true
  // Fire metadata and data in parallel; cancel data if the chart itself does not exist.
  const dataTask = fetchData(id)
  try {
    const loaded = await getChart(id, c.signal)
    if (disposed || metaController !== c) return
    chart.value = loaded
  } catch (e) {
    if (disposed || metaController !== c) return
    if (isResourceNotVisible(e)) {
      showNotVisible(e)
      return
    }
    abortData()
    handleApiError(e)
    void router.replace(LIST_ROUTE)
  } finally {
    if (metaController === c) loadingMeta.value = false
  }
  await dataTask
}

watch(() => props.chartId, () => void load(), { immediate: true })

onBeforeUnmount(() => {
  disposed = true
  metaController?.abort()
  dataController?.abort()
  metaController = null
  dataController = null
})

function refresh(): void {
  if (chart.value) void fetchData(chart.value.id)
}

function openViewSql(): void {
  const current = chart.value
  if (!current || !canViewSql.value) return
  viewSqlRequest.value = {
    chartName: current.name,
    load: async (signal) => {
      try {
        return await getChartSql(current.id, signal)
      } catch (e) {
        if (isResourceNotVisible(e) && !signal.aborted) showNotVisible(e)
        throw e
      }
    },
  }
}

function back(): void {
  void router.push(LIST_ROUTE)
}

function openEdit(): void {
  if (chart.value) void router.push(`/charts/${chart.value.id}/edit`)
}

async function remove(): Promise<void> {
  const current = chart.value
  if (!current || deleting.value) return
  if (!(await confirmDeleteChart(current.name))) return
  deleting.value = true
  try {
    await deleteChart(current.id)
    ElMessage.success(`已删除「${current.name}」`)
    void router.push(LIST_ROUTE)
  } catch (e) {
    const here = !disposed && chart.value?.id === current.id
    if (here && isResourceNotVisible(e)) showNotVisible(e)
    else if (explainChartDeleteError(current.name, e) === 'gone' && here) void router.push(LIST_ROUTE)
  } finally {
    deleting.value = false
  }
}

function onVisibilitySaved(change: VisibilityChange): void {
  visibilityOpen.value = false
  if (chart.value) chart.value = applyVisibility(chart.value, change)
}

function onVisibilityRefused(e: ApiError): void {
  visibilityOpen.value = false
  if (e.code === 'RESOURCE_NOT_VISIBLE') {
    showNotVisible(e)
    return
  }
  handleApiError(e)
  if (e.code === 'NOT_FOUND') void router.push(LIST_ROUTE)
}
</script>

<template>
  <section
    class="chart-view"
    data-test="chart-view"
  >
    <header class="chart-view__head">
      <el-button
        link
        data-test="back"
        @click="back"
      >
        ← 图表
      </el-button>
      <template v-if="chart">
        <h2
          class="chart-view__title"
          data-test="title"
        >
          {{ chart.name }}
        </h2>
        <el-tag
          size="small"
          data-test="chart-type"
        >
          {{ chartTypeLabel(chart.chartType) }}
        </el-tag>
        <el-tag
          size="small"
          :type="visibilityTagType(chart.visibility)"
          data-test="visibility"
        >
          {{ visibilityLabel(chart) }}
        </el-tag>
        <span class="chart-view__spacer" />
        <el-button
          size="small"
          :loading="loadingData"
          data-test="refresh"
          @click="refresh"
        >
          刷新
        </el-button>
        <chart-export-button
          :key="chart.id"
          :chart-id="chart.id"
          @not-visible="showNotVisible"
        />
        <el-button
          v-if="canViewSql"
          size="small"
          data-test="view-sql"
          @click="openViewSql"
        >
          查看 SQL
        </el-button>
        <el-button
          v-if="canEdit"
          type="primary"
          size="small"
          data-test="edit"
          @click="openEdit"
        >
          编辑
        </el-button>
        <el-button
          v-if="canSetVisibility"
          size="small"
          :disabled="deleting"
          data-test="set-visibility"
          @click="visibilityOpen = true"
        >
          可见范围
        </el-button>
        <el-button
          v-if="canDelete"
          type="danger"
          plain
          size="small"
          :loading="deleting"
          :disabled="deleting"
          data-test="delete"
          @click="remove"
        >
          删除
        </el-button>
      </template>
    </header>

    <p
      v-if="loadingMeta && !chart"
      class="chart-view__loading"
      data-test="loading"
    >
      加载中…
    </p>

    <resource-not-visible
      v-else-if="notVisible"
      resource-name="图表"
      :error="notVisible"
      @back="back"
    />

    <template v-else-if="chart">
      <p
        v-if="chart.description"
        class="chart-view__description"
        data-test="description"
      >
        {{ chart.description }}
      </p>
      <dl
        class="chart-view__meta"
        data-test="meta"
      >
        <dt>数据集</dt>
        <dd data-test="meta-dataset">
          {{ chart.datasetName }}
        </dd>
        <dt>所有者</dt>
        <dd data-test="meta-owner">
          {{ chart.ownerName }}
        </dd>
        <dt>更新时间</dt>
        <dd data-test="meta-updated">
          {{ formatDateTime(chart.updatedAt) }}
        </dd>
      </dl>

      <div class="chart-view__canvas">
        <chart-container
          :spec="chart.spec"
          :result="result"
          :loading="loadingData"
          :error="dataError"
          table-sort-mode="client"
        />
      </div>
    </template>

    <view-sql-dialog
      :request="viewSqlRequest"
      @close="viewSqlRequest = null"
    />
    <visibility-dialog
      v-if="visibilityOpen && chart"
      kind="CHART"
      :resource="chart"
      @close="visibilityOpen = false"
      @saved="onVisibilitySaved"
      @refused="onVisibilityRefused"
    />
  </section>
</template>

<style scoped>
.chart-view {
  display: flex;
  flex-direction: column;
  gap: 12px;
}

.chart-view__head {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 12px;
}

.chart-view__title {
  margin: 0;
  font-size: 20px;
}

.chart-view__spacer {
  flex: 1;
}

.chart-view__description {
  margin: 0;
  color: var(--el-text-color-regular);
}

.chart-view__meta {
  display: flex;
  flex-wrap: wrap;
  gap: 6px 16px;
  margin: 0;
  font-size: 13px;
  color: var(--el-text-color-regular);
}

.chart-view__meta dt {
  color: var(--el-text-color-secondary);
}

.chart-view__meta dd {
  margin: 0 12px 0 0;
}

.chart-view__canvas {
  height: 520px;
  padding: 12px;
  box-sizing: border-box;
  border: 1px solid var(--el-border-color-lighter);
  border-radius: 4px;
  background: var(--el-bg-color);
}

.chart-view__loading {
  padding: 24px 0;
  color: var(--el-text-color-secondary);
}
</style>
