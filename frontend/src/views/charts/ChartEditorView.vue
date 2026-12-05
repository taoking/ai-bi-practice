<script setup lang="ts">
// Chart editor (PRD US-48～50, US-42 editor sort; ADMIN and EDITOR, 架构 §3.2): /charts/new?datasetId=
// and /charts/:id/edit. Left: field zone (#102) on the dataset's fields (GET /api/datasets/{id};
// hidden fields excluded). Center: live preview via POST /api/charts/preview (useChartData: 500 ms
// debounce, AbortController cancellation, ChartContainer for loading / empty / error / truncated /
// ready, server-side table header sort). Right: config panel (type, mode, style, save).
// - /charts/new without `datasetId`: pick a dataset first; the pick goes into the URL.
// - /charts/:id/edit: the saved chart (GET /api/charts/{id}), then its dataset.
// - Not here yet: saving (US-51, #148), filter values and sort editor (US-52, #148).
import { computed, onBeforeUnmount, ref, shallowRef, watch } from 'vue'
import { useRouter } from 'vue-router'
import { ElMessage, ElOption, ElSelect } from 'element-plus'
import { getChart } from '../../api/endpoints/charts'
import { getDataset, listDatasets } from '../../api/endpoints/datasets'
import type { Chart, ChartSpec, Dataset, DatasetSummary, Sort } from '../../api/types'
import { chartTypes } from '../../charts/index'
import ChartContainer from '../../components/chart/ChartContainer.vue'
import { ConfigPanel, FieldZone, type FieldZoneValue } from '../../components/editor'
import {
  missingChannels,
  newSpec,
  specReasonMessages,
  withSort,
  withZoneValue,
  zonesOf,
  zoneValueOf,
} from '../../components/editor/specDraft'
import { useChartData } from '../../composables/useChartData'
import { normalizeSearch } from '../../composables/useList'
import { handleApiError } from '../../utils/handleError'

const props = defineProps<{
  /** /charts/:id/edit */
  chartId?: number
  /** /charts/new?datasetId= (ignored with `chartId`) */
  datasetId?: number
}>()

const LIST_ROUTE = '/charts'
const NEW_ROUTE = '/charts/new'
/** Datasets offered per search (the API's largest page). */
const DATASET_PAGE_SIZE = 100

const router = useRouter()

const chart = shallowRef<Chart | null>(null)
const dataset = shallowRef<Dataset | null>(null)
const spec = shallowRef<ChartSpec | null>(null)
const loading = ref(false)
let loadController: AbortController | null = null

async function load(): Promise<void> {
  loadController?.abort()
  loadController = null
  chart.value = null
  dataset.value = null
  spec.value = null
  const { chartId, datasetId } = props
  if (chartId === undefined && datasetId === undefined) {
    loading.value = false
    return
  }
  const c = new AbortController()
  loadController = c
  loading.value = true
  try {
    if (chartId !== undefined) {
      const loadedChart = await getChart(chartId, c.signal)
      if (loadController !== c) return
      const ds = await getDataset(loadedChart.datasetId, c.signal)
      if (loadController !== c) return
      chart.value = loadedChart
      dataset.value = ds
      spec.value = loadedChart.spec
    } else if (datasetId !== undefined) {
      const ds = await getDataset(datasetId, c.signal)
      if (loadController !== c) return
      dataset.value = ds
      spec.value = newSpec(ds.id)
    }
  } catch (e) {
    if (loadController !== c) return
    handleApiError(e)
    // A chart that cannot be opened: back to the list. A dataset that cannot: pick another.
    void router.replace(chartId !== undefined ? LIST_ROUTE : NEW_ROUTE)
  } finally {
    if (loadController === c) loading.value = false
  }
}

watch(() => [props.chartId, props.datasetId], load, { immediate: true })

// ---- Dataset picker (no datasetId yet) ----

const picking = computed(() => props.chartId === undefined && props.datasetId === undefined)
const datasets = shallowRef<DatasetSummary[]>([])
const datasetTotal = ref(0)
const datasetsLoading = ref(false)
let datasetController: AbortController | null = null

onBeforeUnmount(() => {
  loadController?.abort()
  loadController = null
  datasetController?.abort()
  datasetController = null
})

async function searchDatasets(q = ''): Promise<void> {
  datasetController?.abort()
  const c = new AbortController()
  datasetController = c
  datasetsLoading.value = true
  try {
    const query = normalizeSearch(q)
    const page = await listDatasets(
      { page: 1, size: DATASET_PAGE_SIZE, sort: 'name,asc', ...(query ? { q: query } : {}) },
      c.signal,
    )
    if (datasetController !== c) return
    datasets.value = page.items
    datasetTotal.value = page.total
  } catch (e) {
    if (datasetController !== c) return
    handleApiError(e)
  } finally {
    if (datasetController === c) datasetsLoading.value = false
  }
}

watch(
  picking,
  (now) => {
    if (now && datasets.value.length === 0) void searchDatasets()
  },
  { immediate: true },
)

function pickDataset(id: number): void {
  void router.replace({ path: NEW_ROUTE, query: { datasetId: String(id) } })
}

// ---- Editing ----

const fieldsOf = (id: number) => (dataset.value && id === dataset.value.id ? dataset.value.fields : undefined)

const issues = computed(() => (spec.value ? chartTypes.validate(spec.value, { fieldsOf }) : []))
const missing = computed(() => (spec.value ? missingChannels(spec.value) : []))
const previewHints = computed(() => (spec.value ? specReasonMessages(spec.value, issues.value) : []))
const canPreview = computed(() => spec.value !== null && issues.value.length === 0 && missing.value.length === 0)
const preview = useChartData(
  () => spec.value,
  () => canPreview.value,
)
const previewSpec = computed(() => preview.fetchedSpec.value ?? spec.value)
const zones = computed(() => (spec.value ? zonesOf(spec.value) : []))
const zoneValue = computed(() => (spec.value ? zoneValueOf(spec.value) : null))
/** The whole spec, for the field zone's own check (it overrides the lists it edits). */
const specRest = computed(() => spec.value as unknown as Readonly<Record<string, unknown>> | null)

function onZones(value: FieldZoneValue): void {
  if (spec.value) spec.value = withZoneValue(spec.value, value, zones.value)
}

function onSpec(next: ChartSpec): void {
  spec.value = next
}

function onTableSort(sort: Sort | null): void {
  if (spec.value) spec.value = withSort(spec.value, sort)
}

const title = computed(() => {
  if (chart.value) return `编辑图表「${chart.value.name}」`
  return dataset.value ? `新建图表 · ${dataset.value.name}` : '新建图表'
})

function save(): void {
  // Saving (POST / PUT /api/charts with version) comes with #148.
  ElMessage.info('保存功能尚未开放')
}
</script>

<template>
  <div
    class="chart-editor"
    data-test="chart-editor"
  >
    <header class="chart-editor__header">
      <h1 class="chart-editor__title">
        {{ title }}
      </h1>
      <span
        v-if="dataset"
        class="chart-editor__dataset"
        data-test="editor-dataset"
      >数据集：{{ dataset.name }}</span>
    </header>

    <section
      v-if="picking"
      class="chart-editor__pick"
      data-test="dataset-pick"
    >
      <p>先选择一个数据集：</p>
      <el-select
        class="chart-editor__select"
        :model-value="undefined"
        placeholder="选择数据集"
        filterable
        remote
        :remote-method="searchDatasets"
        :loading="datasetsLoading"
        no-data-text="没有数据集"
        no-match-text="没有匹配的数据集"
        data-test="dataset-select"
        @update:model-value="pickDataset"
      >
        <el-option
          v-for="d in datasets"
          :key="d.id"
          :label="d.name"
          :value="d.id"
        >
          <span>{{ d.name }}</span>
          <span class="chart-editor__option-source">{{ d.datasourceName }}</span>
        </el-option>
      </el-select>
      <span
        v-if="datasetTotal > datasets.length"
        class="chart-editor__more"
        data-test="dataset-more"
      >只列出前 {{ datasets.length }} 个，输入名称搜索</span>
    </section>

    <p
      v-else-if="loading"
      class="chart-editor__loading"
      data-test="editor-loading"
    >
      加载中…
    </p>

    <div
      v-else-if="spec && dataset && zoneValue"
      class="chart-editor__body"
    >
      <field-zone
        class="chart-editor__fields"
        :model-value="zoneValue"
        :fields="dataset.fields"
        :dataset-id="dataset.id"
        :chart-type="spec.chartType"
        :spec-rest="specRest ?? undefined"
        :zones="zones"
        @update:model-value="onZones"
      />
      <section
        class="chart-editor__preview"
        :class="{ 'chart-editor__preview--incomplete': !canPreview }"
        data-test="editor-preview"
      >
        <div
          v-if="!canPreview"
          class="chart-editor__incomplete"
          data-test="preview-missing"
        >
          <p class="chart-editor__incomplete-title">
            {{ missing.length > 0 ? '请先配置必填字段：' : '请先修正配置：' }}
          </p>
          <ul class="chart-editor__incomplete-list">
            <li
              v-for="text in missing.length > 0 ? missing : previewHints"
              :key="text"
              data-test="preview-missing-item"
            >
              {{ text }}
            </li>
          </ul>
        </div>
        <chart-container
          v-else-if="previewSpec"
          :spec="previewSpec"
          :result="preview.result.value"
          :loading="preview.loading.value"
          :error="preview.error.value"
          table-sort-mode="server"
          @table-sort-change="onTableSort"
        />
      </section>
      <config-panel
        class="chart-editor__config"
        :spec="spec"
        :fields="dataset.fields"
        :issues="issues"
        @update:spec="onSpec"
        @save="save"
      />
    </div>
  </div>
</template>

<style scoped>
.chart-editor {
  display: flex;
  flex-direction: column;
  gap: 16px;
}

.chart-editor__header {
  display: flex;
  align-items: baseline;
  gap: 12px;
}

.chart-editor__title {
  margin: 0;
  font-size: 20px;
}

.chart-editor__dataset,
.chart-editor__more,
.chart-editor__option-source {
  font-size: 12px;
  color: var(--el-text-color-secondary);
}

.chart-editor__option-source {
  float: right;
  margin-left: 12px;
}

.chart-editor__pick {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 12px;
}

.chart-editor__pick p {
  margin: 0;
}

.chart-editor__select {
  width: 320px;
}

.chart-editor__body {
  display: grid;
  grid-template-columns: minmax(440px, 560px) minmax(0, 1fr) 300px;
  gap: 16px;
  align-items: start;
}

.chart-editor__preview {
  display: flex;
  flex-direction: column;
  height: 480px;
  min-height: 360px;
  padding: 12px;
  box-sizing: border-box;
  border: 1px solid var(--el-border-color-lighter);
  border-radius: 4px;
  background: var(--el-bg-color);
}

.chart-editor__preview--incomplete {
  align-items: center;
  justify-content: center;
  border-style: dashed;
  border-color: var(--el-border-color);
  color: var(--el-text-color-secondary);
}

.chart-editor__incomplete {
  text-align: left;
  font-size: 13px;
}

.chart-editor__incomplete-title {
  margin: 0 0 8px;
  font-weight: 500;
}

.chart-editor__incomplete-list {
  margin: 0;
  padding-left: 18px;
}
</style>
