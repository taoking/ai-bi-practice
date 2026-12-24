<script setup lang="ts">
// "已经公开的内容" of a datasource (PRD US-95, 架构 §3.6), ADMIN only: the charts on it, and the dashboards whose
// filters or cross-filters expose its values. Tightening the access takes none of this back, so both lists are
// always shown, stopped cross-filters included: they may come back by themselves.
//
// Nothing locks out an editor who saves while the access is tightened (CR-007 §5): the admin finds what slipped
// through by looking here again. So a refresh hides the old lists until the new ones are there, or says it failed.
import { ref, watch, type Ref } from 'vue'
import { useRouter } from 'vue-router'
import { ElAlert, ElButton, ElTableColumn, ElTag } from 'element-plus'
import { listCharts } from '../../api/endpoints/charts'
import { listDashboards } from '../../api/endpoints/dashboards'
import type { ChartSummary, ChartType, DashboardSummary, Id, ListParams, Page } from '../../api/types'
import { chartTypes } from '../../charts/index'
import ResourceList from '../../components/common/ResourceList.vue'
import { useList, type UseList } from '../../composables/useList'
import { EMPTY_CELL, formatDateTime } from '../../utils/format'

const props = defineProps<{ datasourceId: Id }>()

const router = useRouter()

interface Published<T> {
  list: UseList<T>
  /** The shown items were read after the last refresh() began. While false they are hidden. */
  current: Ref<boolean>
  /** The last read failed: an empty or old table alone would look like the present state. */
  failed: Ref<boolean>
  refresh(): void
}

function usePublished<T>(fetch: (params: ListParams, signal: AbortSignal) => Promise<Page<T>>): Published<T> {
  const current = ref(false)
  const failed = ref(false)
  const list = useList<T>({
    pageSize: 10,
    fetch: async (params, signal) => {
      try {
        return await fetch(params, signal)
      } catch (e) {
        if (!signal.aborted) failed.value = true
        throw e
      }
    },
  })
  // useList replaces the items only with the answer to its latest request, never with one overtaken since.
  watch(
    list.items,
    () => {
      current.value = true
      failed.value = false
    },
    { flush: 'sync' },
  )
  /** From page 1: the newest content is there by default. */
  function refresh(): void {
    current.value = false
    failed.value = false
    list.setPage(1)
  }
  return { list, current, failed, refresh }
}

const charts = usePublished<ChartSummary>((params, signal) =>
  listCharts({ ...params, datasourceId: props.datasourceId }, signal),
)
const dashboards = usePublished<DashboardSummary>((params, signal) =>
  listDashboards({ ...params, datasourceId: props.datasourceId }, signal),
)

/** Reads both lists again. The page calls it after a save and when its tab is opened again. */
function refresh(): void {
  charts.refresh()
  dashboards.refresh()
}

defineExpose({ refresh })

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
    <div class="published-content__head">
      <h3 class="published-content__title">
        已经公开的内容
      </h3>
      <el-button
        size="small"
        data-test="published-refresh"
        @click="refresh"
      >
        刷新
      </el-button>
    </div>
    <p class="published-content__text">
      下面这些内容，所有登录用户都能看、能用，修改使用范围不会收回。要收回，请点进去修改或删除。保存授权时可能有编辑者正在保存，收紧后请稍等再刷新看一遍。
    </p>

    <div data-test="published-charts">
      <h4 class="published-content__subtitle">
        图表
      </h4>
      <el-alert
        v-if="charts.failed.value"
        type="error"
        show-icon
        :closable="false"
        :title="charts.current.value ? '图表加载失败，下面是上一次取到的内容' : '图表加载失败，还不知道现在公开了哪些图表'"
        data-test="published-charts-error"
      >
        <el-button
          size="small"
          data-test="published-charts-retry"
          @click="charts.refresh()"
        >
          重试
        </el-button>
      </el-alert>
      <p
        v-else-if="!charts.current.value"
        class="published-content__text"
        data-test="published-charts-loading"
      >
        加载中…
      </p>
      <resource-list
        v-if="charts.current.value"
        :list="charts.list"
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
        v-if="dashboards.failed.value"
        type="error"
        show-icon
        :closable="false"
        :title="dashboards.current.value ? '仪表盘加载失败，下面是上一次取到的内容' : '仪表盘加载失败，还不知道现在公开了哪些筛选器和联动'"
        data-test="published-dashboards-error"
      >
        <el-button
          size="small"
          data-test="published-dashboards-retry"
          @click="dashboards.refresh()"
        >
          重试
        </el-button>
      </el-alert>
      <p
        v-else-if="!dashboards.current.value"
        class="published-content__text"
        data-test="published-dashboards-loading"
      >
        加载中…
      </p>
      <resource-list
        v-if="dashboards.current.value"
        :list="dashboards.list"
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

.published-content__head {
  display: flex;
  gap: 12px;
  align-items: center;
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
