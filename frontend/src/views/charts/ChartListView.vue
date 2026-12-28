<script setup lang="ts">
// Chart list (PRD US-51, US-70, AC-01; all roles, 架构 §3.2):
// pagination, search, sorting (name, chartType, updatedAt), chart type filter, plus chart type and
// dataset name.
// - "新建图表" follows auth.can('chart.create') (ADMIN / EDITOR; hidden for VIEWER).
// - "编辑" / "删除" follow auth.can('chart.edit' / 'chart.delete', row): owner or ADMIN.
// - "可见范围" shows who sees a chart; its owner and ADMINs can change that.
// - Clicking the name or "查看" opens `/charts/:id` (all roles).
import { computed, reactive, ref, shallowRef } from 'vue'
import { useRouter } from 'vue-router'
import { ElButton, ElMessage, ElOption, ElSelect, ElTableColumn, ElTag } from 'element-plus'
import { deleteChart, listCharts } from '../../api/endpoints/charts'
import type { ApiError } from '../../api/errors'
import type { ChartSummary, ChartType, Id } from '../../api/types'
import { chartTypes } from '../../charts/index'
import ResourceList from '../../components/common/ResourceList.vue'
import VisibilityDialog from '../../components/common/VisibilityDialog.vue'
import { useList } from '../../composables/useList'
import { useAuthStore } from '../../stores/auth'
import { formatDateTime } from '../../utils/format'
import { handleApiError } from '../../utils/handleError'
import { applyVisibility, visibilityLabel, visibilityTagType, type VisibilityChange } from '../../utils/visibility'
import { chartTypeLabel, confirmDeleteChart, explainChartDeleteError } from './chartLabels'

const router = useRouter()
const auth = useAuthStore()
const canCreate = computed(() => auth.can('chart.create'))

const typeFilter = ref<ChartType>()
/** What the shown charts were filtered by; restored when a request fails, like page and sort in useList. */
let shownType: ChartType | undefined

const list = useList<ChartSummary>({
  async fetch(params, signal) {
    const chartType = typeFilter.value
    try {
      const page = await listCharts(chartType ? { ...params, chartType } : params, signal)
      if (!signal.aborted) shownType = chartType
      return page
    } catch (e) {
      if (!signal.aborted) typeFilter.value = shownType
      throw e
    }
  },
})

/** Clearing the select emits undefined. */
function setTypeFilter(type: ChartType | undefined): void {
  typeFilter.value = type || undefined
  list.setPage(1)
}

/** Rows with a delete request in flight (PRD §2.12). */
const busy = reactive(new Set<Id>())

function openCreate(): void {
  void router.push('/charts/new')
}

function openView(chart: ChartSummary): void {
  void router.push(`/charts/${chart.id}`)
}

function openEdit(chart: ChartSummary): void {
  void router.push(`/charts/${chart.id}/edit`)
}

async function remove(chart: ChartSummary): Promise<void> {
  if (busy.has(chart.id)) return
  if (!(await confirmDeleteChart(chart.name))) return
  busy.add(chart.id)
  try {
    await deleteChart(chart.id)
    ElMessage.success(`已删除「${chart.name}」`)
    void list.reload()
  } catch (e) {
    if (explainChartDeleteError(chart.name, e) === 'gone') void list.reload()
  } finally {
    busy.delete(chart.id)
  }
}

const visibilityTarget = shallowRef<ChartSummary | null>(null)

/** The row changes at once, the reload brings the rest, such as the time of the change. */
function onVisibilitySaved(change: VisibilityChange): void {
  const id = visibilityTarget.value?.id
  visibilityTarget.value = null
  list.items.value = list.items.value.map((c) => (c.id === id ? applyVisibility(c, change) : c))
  void list.reload()
}

function onVisibilityRefused(e: ApiError): void {
  visibilityTarget.value = null
  handleApiError(e)
  void list.reload()
}
</script>

<!-- el-table-column types `row` as a plain record, hence the `row as ChartSummary` casts below. -->
<template>
  <section class="chart-list-view">
    <h2 class="chart-list-view__title">
      图表
    </h2>
    <resource-list
      :list="list"
      resource-name="图表"
      :can-create="canCreate"
      create-text="新建图表"
      :filtered="typeFilter !== undefined"
      @create="openCreate"
    >
      <template #actions>
        <el-select
          class="chart-list-view__type"
          :model-value="typeFilter"
          placeholder="全部图表类型"
          aria-label="图表类型"
          clearable
          data-test="filter-chart-type"
          @update:model-value="setTypeFilter"
        >
          <el-option
            v-for="m in chartTypes.list()"
            :key="m.type"
            :value="m.type"
            :label="m.label"
          />
        </el-select>
        <el-button
          v-if="canCreate"
          type="primary"
          data-test="chart-create"
          @click="openCreate"
        >
          新建图表
        </el-button>
      </template>

      <el-table-column
        prop="name"
        label="名称"
        sortable="custom"
        min-width="200"
      >
        <template #default="{ row }">
          <el-button
            link
            type="primary"
            data-test="open-view"
            @click="openView(row as ChartSummary)"
          >
            <span data-test="name">{{ row.name }}</span>
          </el-button>
        </template>
      </el-table-column>
      <el-table-column
        prop="chartType"
        label="图表类型"
        sortable="custom"
        width="120"
      >
        <template #default="{ row }">
          <el-tag
            size="small"
            data-test="chart-type"
          >
            {{ chartTypeLabel((row as ChartSummary).chartType) }}
          </el-tag>
        </template>
      </el-table-column>
      <el-table-column
        prop="datasetName"
        label="数据集"
        min-width="160"
      >
        <template #default="{ row }">
          <span data-test="dataset-name">{{ row.datasetName }}</span>
        </template>
      </el-table-column>
      <el-table-column
        prop="visibility"
        label="可见范围"
        width="110"
      >
        <template #default="{ row }">
          <el-tag
            size="small"
            :type="visibilityTagType((row as ChartSummary).visibility)"
            data-test="visibility"
          >
            {{ visibilityLabel(row as ChartSummary) }}
          </el-tag>
        </template>
      </el-table-column>
      <el-table-column
        prop="ownerName"
        label="所有者"
        min-width="110"
      />
      <el-table-column
        prop="updatedAt"
        label="更新时间"
        sortable="custom"
        width="170"
      >
        <template #default="{ row }">
          {{ formatDateTime(row.updatedAt) }}
        </template>
      </el-table-column>
      <el-table-column
        label="操作"
        width="260"
        fixed="right"
      >
        <template #default="{ row }">
          <div
            class="chart-list-view__actions"
            :data-test="`actions-${row.id}`"
          >
            <el-button
              link
              type="primary"
              data-test="view"
              @click="openView(row as ChartSummary)"
            >
              查看
            </el-button>
            <el-button
              v-if="auth.can('chart.edit', row as ChartSummary)"
              link
              type="primary"
              data-test="edit"
              @click="openEdit(row as ChartSummary)"
            >
              编辑
            </el-button>
            <el-button
              v-if="auth.can('chart.visibility', row as ChartSummary)"
              link
              type="primary"
              :disabled="busy.has(row.id)"
              data-test="set-visibility"
              @click="visibilityTarget = row as ChartSummary"
            >
              可见范围
            </el-button>
            <el-button
              v-if="auth.can('chart.delete', row as ChartSummary)"
              link
              type="danger"
              :disabled="busy.has(row.id)"
              data-test="delete"
              @click="remove(row as ChartSummary)"
            >
              删除
            </el-button>
          </div>
        </template>
      </el-table-column>
    </resource-list>
    <visibility-dialog
      v-if="visibilityTarget"
      kind="CHART"
      :resource="visibilityTarget"
      @close="visibilityTarget = null"
      @saved="onVisibilitySaved"
      @refused="onVisibilityRefused"
    />
  </section>
</template>

<style scoped>
.chart-list-view__title {
  margin: 0 0 16px;
  font-size: 20px;
}

.chart-list-view__type {
  width: 150px;
  margin-right: 12px;
}

.chart-list-view__actions {
  display: flex;
  gap: 8px;
}
</style>
