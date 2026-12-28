<script setup lang="ts">
// Chart editor (PRD US-48～52, US-42 editor sort, US-73; ADMIN and EDITOR, 架构 §3.2):
// /charts/new?datasetId= and /charts/:id/edit.
// - Left: field zone on the dataset's fields (GET /api/datasets/{id}; hidden fields excluded)
//   with chart-level filters (US-40, US-52).
// - Center: live preview via POST /api/charts/preview (useChartData: 500 ms debounce,
//   AbortController cancellation, ChartContainer, server-side table header sort).
// - Right: config panel (type, mode, sort editor, row limit, style options, save).
// - Save: POST /api/charts (new) or PUT /api/charts/{id} with `version` (edit); 409 opens the
//   shared ConflictDialog (useConflictReload). Non-owner EDITOR sees read-only mode without save.
// - No usage grant for the datasource (US-95, 架构 §3.6): the page says so in place and stays. Refused
//   while opening, there is nothing to edit; refused later, the draft is kept.
// - The visibility (US-98) is not part of the draft: it is changed in a dialog of its own and raises the version.
// - "查看 SQL" (US-94): SQL of the current unsaved spec; disabled with the reason next to it.
import { computed, onBeforeUnmount, reactive, ref, shallowRef, watch } from 'vue'
import { returnWithChart } from '../../router/chartReturn'
import { useRouter } from 'vue-router'
import { ElAlert, ElButton, ElInput, ElMessage, ElOption, ElSelect, ElTag } from 'element-plus'
import { createChart, getChart, previewChartSql, updateChart } from '../../api/endpoints/charts'
import { getDataset, listDatasets } from '../../api/endpoints/datasets'
import { isApiError, type ApiError } from '../../api/errors'
import type { Chart, ChartSpec, Dataset, DatasetSummary, Sort } from '../../api/types'
import { chartTypes } from '../../charts/index'
import ChartContainer from '../../components/chart/ChartContainer.vue'
import ViewSqlDialog, { type ViewSqlRequest } from '../../components/chart/ViewSqlDialog.vue'
import NotGrantedNotice from '../../components/common/NotGrantedNotice.vue'
import ResourceNotVisible from '../../components/common/ResourceNotVisible.vue'
import VisibilityDialog from '../../components/common/VisibilityDialog.vue'
import { ConfigPanel, FieldZone, type FieldZoneValue } from '../../components/editor'
import type { DroppedNotice } from '../../components/editor/ConfigPanel.vue'
import {
  applyZoneValue,
  describeDropped,
  missingChannels,
  newSpec,
  specReasonMessages,
  withSort,
  zonesOf,
  zoneValueOf,
} from '../../components/editor/specDraft'
import { useChartData } from '../../composables/useChartData'
import { useConflictReload } from '../../composables/useConflictReload'
import { useFieldErrors } from '../../composables/useFieldErrors'
import { normalizeSearch } from '../../composables/useList'
import { usePickerState } from '../../composables/usePickerState'
import { useAuthStore } from '../../stores/auth'
import { GRANTED_ONLY_NOTICE, isNotGranted } from '../../utils/datasourceAccess'
import { handleApiError } from '../../utils/handleError'
import {
  applyVisibility,
  isResourceNotVisible,
  visibilityLabel,
  visibilityTagType,
  type VisibilityChange,
} from '../../utils/visibility'
import { checkDescription, checkName, DESCRIPTION_MAX, NAME_MAX } from '../datasources/validation'

const props = defineProps<{
  /** /charts/:id/edit */
  chartId?: number
  /** /charts/new?datasetId= (ignored with `chartId`) */
  datasetId?: number
  /** /charts/new?dashboardId= (US-62: save then return and append to this dashboard) */
  dashboardId?: number
}>()

const LIST_ROUTE = '/charts'
const NEW_ROUTE = '/charts/new'
/** Datasets offered per search (the API's largest page). */
const DATASET_PAGE_SIZE = 100

type MetaErrorPath = 'name' | 'description'

const router = useRouter()
const auth = useAuthStore()
const { fieldErrors: serverErrors, onFieldErrors, clearFieldErrors } = useFieldErrors(
  (p): p is MetaErrorPath => p === 'name' || p === 'description',
)

const chart = shallowRef<Chart | null>(null)
const dataset = shallowRef<Dataset | null>(null)
const spec = shallowRef<ChartSpec | null>(null)
const form = reactive({ name: '', description: '' })
const droppedNotice = ref<DroppedNotice | null>(null)
const saveError = ref<string | null>(null)
/** What was refused for want of a usage grant (US-95): opening the dataset, or the last save. */
const notGranted = ref<'open' | 'save' | null>(null)
const notVisible = shallowRef<ApiError | null>(null)
const loading = ref(false)
const saving = ref(false)
const viewSqlRequest = shallowRef<ViewSqlRequest | null>(null)
const visibilityOpen = ref(false)
let loadController: AbortController | null = null
let disposed = false

function applyChart(loaded: Chart): void {
  chart.value = loaded
  form.name = loaded.name
  form.description = loaded.description ?? ''
  spec.value = loaded.spec
  droppedNotice.value = null
  saveError.value = null
  notGranted.value = null
  clearFieldErrors()
}

async function load(): Promise<void> {
  loadController?.abort()
  loadController = null
  const { chartId, datasetId } = props
  // After creating a chart we replace the URL to `/charts/:id/edit`; avoid refetching what we just saved.
  if (chartId !== undefined && chart.value?.id === chartId && dataset.value?.id === chart.value.datasetId) {
    loading.value = false
    return
  }
  chart.value = null
  dataset.value = null
  spec.value = null
  form.name = ''
  form.description = ''
  droppedNotice.value = null
  saveError.value = null
  notGranted.value = null
  notVisible.value = null
  viewSqlRequest.value = null
  visibilityOpen.value = false
  clearFieldErrors()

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
      // Kept when the dataset is refused: the chart itself can still be viewed.
      chart.value = loadedChart
      const ds = await getDataset(loadedChart.datasetId, c.signal)
      if (loadController !== c) return
      dataset.value = ds
      applyChart(loadedChart)
    } else if (datasetId !== undefined) {
      const ds = await getDataset(datasetId, c.signal)
      if (loadController !== c) return
      dataset.value = ds
      spec.value = newSpec(ds.id)
    }
  } catch (e) {
    if (loadController !== c) return
    if (isNotGranted(e)) {
      notGranted.value = 'open'
      return
    }
    if (isResourceNotVisible(e)) {
      notVisible.value = e
      return
    }
    handleApiError(e)
    // A chart that cannot be opened: back to the list. A dataset that cannot: pick another.
    if (chartId !== undefined) void router.replace(LIST_ROUTE)
    else pickAnotherDataset()
  } finally {
    if (loadController === c) loading.value = false
  }
}

async function reloadFromServer(): Promise<void> {
  chart.value = null
  await load()
}

// "重新加载（放弃我的修改）" of the shared conflict dialog (PRD §2.7, US-73).
useConflictReload(() => reloadFromServer())

watch(() => [props.chartId, props.datasetId], () => void load(), { immediate: true })

// ---- Dataset picker (no datasetId yet) ----

const picking = computed(() => props.chartId === undefined && props.datasetId === undefined)
const datasets = shallowRef<DatasetSummary[]>([])
const datasetTotal = ref(0)
const datasetsLoading = ref(false)
const picker = usePickerState('数据集')
const { showGrantedOnly, noDataText } = picker
let datasetController: AbortController | null = null

onBeforeUnmount(() => {
  disposed = true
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
    picker.succeeded(query, page.total)
  } catch (e) {
    if (datasetController !== c) return
    picker.failed()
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

function pickAnotherDataset(): void {
  if (props.dashboardId !== undefined) {
    void router.replace({ path: NEW_ROUTE, query: { dashboardId: String(props.dashboardId) } })
  } else {
    void router.replace(NEW_ROUTE)
  }
}

function pickDataset(id: number): void {
  const query: Record<string, string> = { datasetId: String(id) }
  if (props.dashboardId !== undefined) query.dashboardId = String(props.dashboardId)
  void router.replace({ path: NEW_ROUTE, query })
}

// ---- Permissions & validation ----

// Non-owner EDITOR opening `/charts/:id/edit` sees read-only mode and cannot save (AC-01, PRD §1).
const readonly = computed(() => chart.value !== null && !auth.can('chart.edit', chart.value))
const canSave = computed(() => (chart.value ? auth.can('chart.edit', chart.value) : auth.can('chart.create')))

const localNameError = computed(() => checkName(form.name))
const localDescriptionError = computed(() => checkDescription(form.description.trim()))
const nameError = computed(() => localNameError.value ?? serverErrors.value.name)
const descriptionError = computed(() => localDescriptionError.value ?? serverErrors.value.description)
const formReasons = computed(() => {
  const out: string[] = []
  if (localNameError.value) out.push(`名称：${localNameError.value}`)
  if (localDescriptionError.value) out.push(`描述：${localDescriptionError.value}`)
  return out
})

watch([() => form.name, () => form.description], () => {
  clearFieldErrors()
  saveError.value = null
})

watch(spec, () => {
  saveError.value = null
})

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

// ---- View SQL (US-94) ----

const canViewSql = computed(() => auth.can('chart.viewSql'))
/** Why "查看 SQL" is disabled; null when it can be used. */
const viewSqlBlocked = computed<string | null>(() => {
  // Anything not known to be a single-table dataset counts as a SQL dataset, as in the backend.
  if (dataset.value?.kind !== 'TABLE' && !auth.can('chart.viewSqlOfSqlDataset')) {
    return 'SQL 数据集的查询语句只有管理员能查看'
  }
  return canPreview.value ? null : '完成图表配置后可查看 SQL'
})

function openViewSql(): void {
  const current = spec.value
  if (!current || !canViewSql.value || viewSqlBlocked.value !== null) return
  viewSqlRequest.value = {
    chartName: chart.value?.name,
    load: (signal) => previewChartSql({ spec: current }, signal),
  }
}

const previewSpec = computed(() => preview.fetchedSpec.value ?? spec.value)
const zones = computed(() => (spec.value ? zonesOf(spec.value) : []))
const zoneValue = computed(() => (spec.value ? zoneValueOf(spec.value) : null))
/** The whole spec, for the field zone's own check (it overrides the lists it edits). */
const specRest = computed(() => spec.value as unknown as Readonly<Record<string, unknown>> | null)

function onZones(value: FieldZoneValue): void {
  const prev = spec.value
  if (!prev || readonly.value) return
  const { spec: next, dropped } = applyZoneValue(prev, value, zones.value)
  spec.value = next
  if (dropped.length > 0 && dataset.value) {
    droppedNotice.value = {
      title: `字段变动，去掉了 ${dropped.length} 项失效排序：`,
      items: dropped.map((path) => describeDropped(prev, path, dataset.value!.fields)),
    }
  }
}

function onSpec(next: ChartSpec): void {
  if (readonly.value) return
  spec.value = next
}

function onTableSort(sort: Sort | null): void {
  if (readonly.value || !spec.value) return
  spec.value = withSort(spec.value, sort)
}

const title = computed(() => {
  if (chart.value) return `编辑图表「${chart.value.name}」`
  if (props.chartId !== undefined) return '编辑图表'
  return dataset.value ? `新建图表 · ${dataset.value.name}` : '新建图表'
})

async function save(): Promise<void> {
  const currentSpec = spec.value
  if (
    !currentSpec ||
    readonly.value ||
    !canSave.value ||
    saving.value ||
    formReasons.value.length > 0 ||
    issues.value.length > 0 ||
    missing.value.length > 0
  ) {
    return
  }
  const name = form.name.trim()
  const description = form.description.trim()
  const { chartId, datasetId } = props
  saving.value = true
  saveError.value = null
  notGranted.value = null
  clearFieldErrors()
  try {
    if (chart.value) {
      const targetId = chart.value.id
      const saved = await updateChart(targetId, {
        name,
        description: description === '' ? null : description,
        spec: currentSpec,
        version: chart.value.version,
      })
      if (disposed || props.chartId !== targetId) return
      applyChart(saved)
      ElMessage.success('已保存')
    } else {
      const dashboardId = props.dashboardId
      const saved = await createChart({
        name,
        ...(description === '' ? {} : { description }),
        spec: currentSpec,
      })
      if (disposed || dashboardId !== props.dashboardId) return
      applyChart(saved)
      if (dashboardId !== undefined) {
        ElMessage.success('已保存图表，正在返回仪表盘')
        await returnWithChart(router, dashboardId, saved.id)
      } else {
        ElMessage.success('已保存')
        void router.replace(`/charts/${saved.id}/edit`)
      }
    }
  } catch (e) {
    if (disposed) return
    if (isNotGranted(e) && props.chartId === chartId && props.datasetId === datasetId) {
      notGranted.value = 'save'
      return
    }
    if (isApiError(e) && e.code === 'CHART_SPEC_INVALID') {
      saveError.value = e.message
    }
    handleApiError(e, { onFieldErrors })
    if (isApiError(e) && e.code === 'NOT_FOUND') {
      void router.replace(LIST_ROUTE)
    }
  } finally {
    saving.value = false
  }
}

// Only the visibility and the version change; what is being edited stays.
function onVisibilitySaved(change: VisibilityChange): void {
  visibilityOpen.value = false
  if (chart.value) chart.value = applyVisibility(chart.value, change)
}

function onVisibilityRefused(e: ApiError): void {
  visibilityOpen.value = false
  handleApiError(e)
}

function backToList(): void {
  if (props.dashboardId !== undefined && !chart.value) {
    void router.push({ path: `/dashboards/${props.dashboardId}`, query: { mode: 'edit' } })
    return
  }
  void router.push(LIST_ROUTE)
}

function openView(): void {
  if (chart.value) void router.push(`/charts/${chart.value.id}`)
}
</script>

<template>
  <div
    class="chart-editor"
    data-test="chart-editor"
  >
    <header class="chart-editor__header">
      <el-button
        link
        data-test="back-to-list"
        @click="backToList"
      >
        {{ dashboardId !== undefined && !chart ? '← 返回仪表盘' : '← 图表' }}
      </el-button>
      <h1 class="chart-editor__title">
        {{ title }}
      </h1>
      <el-tag
        v-if="chart"
        size="small"
        :type="visibilityTagType(chart.visibility)"
        data-test="visibility"
      >
        {{ visibilityLabel(chart) }}
      </el-tag>
      <span
        v-if="dataset"
        class="chart-editor__dataset"
        data-test="editor-dataset"
      >数据集：{{ dataset.name }}</span>
      <span class="chart-editor__spacer" />
      <template v-if="canViewSql && spec && dataset">
        <span
          v-if="viewSqlBlocked"
          id="chart-editor-view-sql-reason"
          class="chart-editor__view-sql-reason"
          data-test="view-sql-reason"
        >{{ viewSqlBlocked }}</span>
        <el-button
          size="small"
          :disabled="viewSqlBlocked !== null"
          :aria-describedby="viewSqlBlocked ? 'chart-editor-view-sql-reason' : undefined"
          data-test="view-sql"
          @click="openViewSql"
        >
          查看 SQL
        </el-button>
      </template>
      <el-button
        v-if="chart && auth.can('chart.visibility', chart)"
        size="small"
        :disabled="saving || loading"
        data-test="set-visibility"
        @click="visibilityOpen = true"
      >
        可见范围
      </el-button>
      <el-button
        v-if="chart"
        size="small"
        data-test="open-view"
        @click="openView"
      >
        查看
      </el-button>
    </header>

    <el-alert
      v-if="dashboardId !== undefined && !chart"
      type="info"
      :closable="false"
      show-icon
      title="保存图表后将自动返回仪表盘并添加到最下方。"
      data-test="dashboard-return-notice"
    />

    <el-alert
      v-if="readonly && chart && dataset"
      type="warning"
      :closable="false"
      show-icon
      title="你不是该图表的所有者，当前为只读模式，不能保存修改。"
      data-test="readonly-notice"
    >
      <el-button
        link
        type="primary"
        size="small"
        data-test="readonly-open-view"
        @click="openView"
      >
        前往查看页
      </el-button>
    </el-alert>

    <el-alert
      v-if="saveError"
      type="error"
      show-icon
      :title="saveError"
      data-test="save-error"
      @close="saveError = null"
    />

    <not-granted-notice v-if="notGranted === 'open'">
      <template v-if="chart">
        没有授权不能编辑这张图表，图表的数据仍可以查看。
        <el-button
          link
          type="primary"
          size="small"
          data-test="not-granted-open-view"
          @click="openView"
        >
          前往查看页
        </el-button>
      </template>
      <el-button
        v-else
        link
        type="primary"
        size="small"
        data-test="not-granted-pick-dataset"
        @click="pickAnotherDataset"
      >
        换一个数据集
      </el-button>
    </not-granted-notice>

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
        :no-data-text="noDataText"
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
      <span
        v-if="showGrantedOnly"
        class="chart-editor__more"
        data-test="granted-only"
      >{{ GRANTED_ONLY_NOTICE }}</span>
    </section>

    <p
      v-else-if="loading"
      class="chart-editor__loading"
      data-test="editor-loading"
    >
      加载中…
    </p>

    <resource-not-visible
      v-else-if="notVisible"
      resource-name="图表"
      :error="notVisible"
      @back="backToList"
    />

    <template v-else-if="spec && dataset && zoneValue">
      <div
        class="chart-editor__meta"
        data-test="chart-meta"
      >
        <label class="chart-editor__meta-field">
          <span class="chart-editor__meta-label">名称</span>
          <span class="chart-editor__meta-control">
            <el-input
              v-model="form.name"
              size="small"
              :maxlength="NAME_MAX"
              :disabled="readonly"
              placeholder="输入图表名称"
              aria-label="图表名称"
              data-test="chart-name-input"
            />
            <span
              v-if="nameError"
              class="chart-editor__field-error"
              data-test="error-name"
            >{{ nameError }}</span>
          </span>
        </label>
        <label class="chart-editor__meta-field chart-editor__meta-field--desc">
          <span class="chart-editor__meta-label">描述</span>
          <span class="chart-editor__meta-control">
            <el-input
              v-model="form.description"
              size="small"
              :maxlength="DESCRIPTION_MAX"
              :disabled="readonly"
              placeholder="描述（可选）"
              aria-label="图表描述"
              data-test="chart-description-input"
            />
            <span
              v-if="descriptionError"
              class="chart-editor__field-error"
              data-test="error-description"
            >{{ descriptionError }}</span>
          </span>
        </label>
      </div>

      <div class="chart-editor__body">
        <field-zone
          class="chart-editor__fields"
          :model-value="zoneValue"
          :fields="dataset.fields"
          :dataset-id="dataset.id"
          :chart-type="spec.chartType"
          :spec-rest="specRest ?? undefined"
          :zones="zones"
          :readonly="readonly"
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
            :table-sort-mode="readonly ? 'client' : 'server'"
            @table-sort-change="onTableSort"
          />
        </section>
        <config-panel
          class="chart-editor__config"
          :spec="spec"
          :fields="dataset.fields"
          :issues="issues"
          :extra-reasons="formReasons"
          :external-notice="droppedNotice"
          :saving="saving"
          :readonly="readonly"
          :not-granted="notGranted === 'save'"
          @update:spec="onSpec"
          @clear-notice="droppedNotice = null"
          @save="save"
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
  </div>
</template>

<style scoped>
.chart-editor {
  display: flex;
  flex-direction: column;
  gap: 12px;
}

.chart-editor__header {
  display: flex;
  align-items: center;
  gap: 12px;
}

.chart-editor__title {
  margin: 0;
  font-size: 20px;
}

.chart-editor__spacer {
  flex: 1;
}

.chart-editor__dataset,
.chart-editor__view-sql-reason,
.chart-editor__more,
.chart-editor__option-source {
  font-size: 12px;
  color: var(--el-text-color-secondary);
}

.chart-editor__option-source {
  float: right;
  margin-left: 12px;
}

.chart-editor__meta {
  display: flex;
  flex-wrap: wrap;
  gap: 12px;
  align-items: flex-start;
}

.chart-editor__meta-field {
  display: flex;
  align-items: flex-start;
  gap: 8px;
  min-width: 260px;
}

.chart-editor__meta-field--desc {
  flex: 1;
  min-width: 300px;
}

.chart-editor__meta-label {
  flex: none;
  line-height: 24px;
  font-size: 13px;
  color: var(--el-text-color-secondary);
}

.chart-editor__meta-control {
  display: flex;
  flex: 1;
  flex-direction: column;
}

.chart-editor__field-error {
  margin-top: 2px;
  font-size: 12px;
  color: var(--el-color-danger);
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

/* Down to the narrowest supported window (1280px, PRD §2.12) three columns would leave the preview
   too little: the config panel goes below it. The field zone may be taller than the preview; the
   second row takes the rest, so the panel stays right below the preview. */
@media (max-width: 1439px) {
  .chart-editor__body {
    grid-template-rows: auto 1fr;
    grid-template-columns: minmax(440px, 560px) minmax(400px, 1fr);
  }

  .chart-editor__fields {
    grid-row: 1 / span 2;
  }

  .chart-editor__config {
    grid-column: 2;
  }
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
