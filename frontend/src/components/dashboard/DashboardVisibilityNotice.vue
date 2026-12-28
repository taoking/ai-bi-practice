<script setup lang="ts">
// What the visibility of a dashboard means (按人可见范围设计 §8.1), for the `notice` slot of VisibilityDialog: the values
// that filters and cross filters open, and the charts that not everybody on the list may see.
// - Reads the dashboard again: the list page has no charts, and a page that is open may have an old state.
// - Until that is known, and if it fails, both risks are stated: the change can be saved meanwhile.
import { computed, onBeforeUnmount, shallowRef } from 'vue'
import { ElAlert, ElButton } from 'element-plus'
import { getDashboard } from '../../api/endpoints/dashboards'
import { isApiError } from '../../api/errors'
import type { Dashboard, DashboardChartSummary, Id } from '../../api/types'
import { DASHBOARD_RISK_NOTICE } from '../../utils/datasourceAccess'
import ErrorNotice from '../common/ErrorNotice.vue'
import { isChartHidden } from './access'

const props = defineProps<{
  dashboardId: Id
  /** Not saved yet, in edit mode: what this visibility will also apply to. */
  draft?: { charts: readonly DashboardChartSummary[]; publishesConditions: boolean }
}>()

const saved = shallowRef<Dashboard | null>(null)
const loadError = shallowRef<{ message: string; requestId?: string } | null>(null)
let request: AbortController | null = null

const publishesConditions = computed(() => {
  const d = saved.value
  if (!d || props.draft?.publishesConditions) return true
  return d.filters.length > 0 || d.layout.some((item) => item.crossFilter)
})

const charts = computed(() => {
  const known = saved.value?.charts ?? []
  const ids = new Set(known.map((c) => c.id))
  return [...known, ...(props.draft?.charts ?? []).filter((c) => !ids.has(c.id))]
})
/** Not for everybody. The backend leaves `visibility` out where the user may not know it. */
const limited = computed(() =>
  charts.value.filter((c) => !isChartHidden(c) && c.visibility !== undefined && c.visibility !== 'ALL_USERS'),
)
const hiddenCount = computed(() => charts.value.filter(isChartHidden).length)

async function load(): Promise<void> {
  const c = new AbortController()
  request = c
  loadError.value = null
  try {
    const d = await getDashboard(props.dashboardId, c.signal)
    if (request === c) saved.value = d
  } catch (e) {
    if (request !== c) return
    if (!isApiError(e)) console.error(e)
    loadError.value = isApiError(e) ? { message: e.message, requestId: e.requestId } : { message: '未知错误' }
  }
}
void load()

onBeforeUnmount(() => {
  request?.abort()
  request = null
})
</script>

<template>
  <div class="dashboard-visibility-notice">
    <el-alert
      v-if="publishesConditions"
      type="warning"
      show-icon
      :closable="false"
      :title="DASHBOARD_RISK_NOTICE"
      data-test="visibility-conditions-notice"
    />
    <el-alert
      v-if="!saved || limited.length > 0 || hiddenCount > 0"
      type="warning"
      show-icon
      :closable="false"
      title="仪表盘的可见范围不会自动开放内部图表的权限；若以下图表未对同一批人开放，对方打开仪表盘时对应卡片将显示“无权查看”。"
      data-test="visibility-charts-notice"
    >
      <template v-if="loadError">
        <error-notice
          :message="`没能读取仪表盘里有哪些受限的图表：${loadError.message}`"
          :request-id="loadError.requestId"
        />
        <el-button
          size="small"
          data-test="visibility-charts-retry"
          @click="load"
        >
          重试
        </el-button>
      </template>
      <template v-else-if="!saved">
        正在读取仪表盘里有哪些受限的图表…
      </template>
      <ul
        v-else
        class="dashboard-visibility-notice__charts"
      >
        <li
          v-for="c in limited"
          :key="c.id"
          data-test="visibility-limited-chart"
        >
          {{ c.name }}
        </li>
        <li
          v-if="hiddenCount > 0"
          data-test="visibility-hidden-charts"
        >
          另有 {{ hiddenCount }} 张你无权查看的图表
        </li>
      </ul>
    </el-alert>
  </div>
</template>

<style scoped>
.dashboard-visibility-notice {
  display: flex;
  flex-direction: column;
  gap: 8px;
}

.dashboard-visibility-notice__charts {
  max-height: 120px;
  margin: 0;
  padding-left: 18px;
  overflow-y: auto;
  overflow-wrap: anywhere;
}
</style>
