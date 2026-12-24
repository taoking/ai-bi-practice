<script setup lang="ts">
// "已经公开的内容" of a datasource (PRD US-95, 架构 §3.6), ADMIN only: the charts on it, and the dashboards whose
// filters or cross-filters expose its values. Tightening the access takes none of this back, so both lists are
// always shown, stopped cross-filters included: they may come back by themselves.
import { ref, type Ref } from 'vue'
import { useRouter } from 'vue-router'
import { ElAlert, ElButton, ElTableColumn, ElTag } from 'element-plus'
import { listCharts } from '../../api/endpoints/charts'
import { listDashboards } from '../../api/endpoints/dashboards'
import type { ChartSummary, ChartType, DashboardSummary, Id, ListParams, Page } from '../../api/types'
import { chartTypes } from '../../charts/index'
import ResourceList from '../../components/common/ResourceList.vue'
import { useList } from '../../composables/useList'
import { EMPTY_CELL, formatDateTime } from '../../utils/format'

const props = defineProps<{ datasourceId: Id }>()

const router = useRouter()

const chartsFailed = ref(false)
const dashboardsFailed = ref(false)

/** Keeps a failed read visible: an empty table alone would look like "nothing is public". */
function tracked<T>(
  failed: Ref<boolean>,
  fetch: (params: ListParams, signal: AbortSignal) => Promise<Page<T>>,
): (params: ListParams, signal: AbortSignal) => Promise<Page<T>> {
  return async (params, signal) => {
    try {
      const page = await fetch(params, signal)
      if (!signal.aborted) failed.value = false
      return page
    } catch (e) {
      if (!signal.aborted) failed.value = true
      throw e
    }
  }
}

const charts = useList<ChartSummary>({
  pageSize: 10,
  fetch: tracked(chartsFailed, (params, signal) =>
    listCharts({ ...params, datasourceId: props.datasourceId }, signal),
  ),
})
const dashboards = useList<DashboardSummary>({
  pageSize: 10,
  fetch: tracked(dashboardsFailed, (params, signal) =>
    listDashboards({ ...params, datasourceId: props.datasourceId }, signal),
  ),
})

function chartTypeLabel(type: ChartType): string {
  return chartTypes.has(type) ? chartTypes.get(type).label : type
}

/** What a dashboard exposes; stopped cross-filters are part of the count and get a tag of their own. */
function usageText(d: DashboardSummary): string {
  const u = d.datasourceUsage
  if (!u) return EMPTY_CELL
  const parts: string[] = []
  if (u.filterCount > 0) parts.push(`${u.filterCount} 个筛选器`)
  if (u.crossFilterCount > 0) parts.push(`${u.crossFilterCount} 项联动`)
  return parts.join('，') || EMPTY_CELL
}

function staleCount(d: DashboardSummary): number {
  return d.datasourceUsage?.staleCrossFilterCount ?? 0
}

function openChart(id: Id): void {
  void router.push(`/charts/${id}`)
}

function openDashboard(id: Id): void {
  void router.push(`/dashboards/${id}`)
}
</script>

<template>
  <section
    class="published-content"
    data-test="published-content"
  >
    <h3 class="published-content__title">
      已经公开的内容
    </h3>
    <p class="published-content__text">
      下面这些内容，所有登录用户都能看、能用，修改使用范围不会收回。要收回，请点进去修改或删除。
    </p>

    <div data-test="published-charts">
      <h4 class="published-content__subtitle">
        图表
      </h4>
      <el-alert
        v-if="chartsFailed"
        type="error"
        show-icon
        :closable="false"
        :title="charts.loaded.value ? '图表加载失败，下面是上一次取到的内容' : '图表加载失败，还不知道有没有公开的图表'"
        data-test="published-charts-error"
      >
        <el-button
          size="small"
          data-test="published-charts-retry"
          @click="charts.reload()"
        >
          重试
        </el-button>
      </el-alert>
      <resource-list
        :list="charts"
        resource-name="用这个数据源的图表"
      >
        <el-table-column
          prop="name"
          label="名称"
          sortable="custom"
          min-width="180"
        >
          <template #default="{ row }">
            <el-button
              link
              type="primary"
              :data-test="`published-chart-${row.id}`"
              @click="openChart(row.id)"
            >
              {{ row.name }}
            </el-button>
          </template>
        </el-table-column>
        <el-table-column
          label="类型"
          width="110"
        >
          <template #default="{ row }">
            {{ chartTypeLabel((row as ChartSummary).chartType) }}
          </template>
        </el-table-column>
        <el-table-column
          prop="datasetName"
          label="数据集"
          min-width="160"
        />
        <el-table-column
          prop="ownerName"
          label="所有者"
          min-width="100"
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
      </resource-list>
    </div>

    <div data-test="published-dashboards">
      <h4 class="published-content__subtitle">
        仪表盘筛选器和联动
      </h4>
      <p class="published-content__text">
        所有登录用户都能看到筛选器字段的全部取值（不受图表自身条件限制），并能按筛选器和联动字段任意切分图表数据。已停用的联动可能自动恢复，也列在这里。
      </p>
      <el-alert
        v-if="dashboardsFailed"
        type="error"
        show-icon
        :closable="false"
        :title="dashboards.loaded.value ? '仪表盘加载失败，下面是上一次取到的内容' : '仪表盘加载失败，还不知道有没有公开的筛选器和联动'"
        data-test="published-dashboards-error"
      >
        <el-button
          size="small"
          data-test="published-dashboards-retry"
          @click="dashboards.reload()"
        >
          重试
        </el-button>
      </el-alert>
      <resource-list
        :list="dashboards"
        resource-name="公开了这个数据源取值的仪表盘"
      >
        <el-table-column
          prop="name"
          label="名称"
          sortable="custom"
          min-width="180"
        >
          <template #default="{ row }">
            <el-button
              link
              type="primary"
              :data-test="`published-dashboard-${row.id}`"
              @click="openDashboard(row.id)"
            >
              {{ row.name }}
            </el-button>
          </template>
        </el-table-column>
        <el-table-column
          label="公开的内容"
          min-width="270"
        >
          <template #default="{ row }">
            <span :data-test="`usage-${row.id}`">
              {{ usageText(row as DashboardSummary) }}
              <el-tag
                v-if="staleCount(row as DashboardSummary) > 0"
                type="warning"
                size="small"
              >
                其中 {{ staleCount(row as DashboardSummary) }} 项联动已停用
              </el-tag>
            </span>
          </template>
        </el-table-column>
        <el-table-column
          prop="ownerName"
          label="所有者"
          min-width="100"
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
      </resource-list>
    </div>
  </section>
</template>

<style scoped>
.published-content {
  display: flex;
  flex-direction: column;
  gap: 12px;
}

.published-content__title,
.published-content__text {
  margin: 0;
}

.published-content__title {
  font-size: 16px;
}

.published-content__subtitle {
  margin: 0 0 8px;
  font-size: 14px;
}

.published-content__text {
  margin-bottom: 8px;
  font-size: 13px;
  line-height: 1.6;
  color: var(--el-text-color-secondary);
}
</style>
