<script setup lang="ts">
// While a dashboard is edited that others may see: which of its charts they may not see, and where to change that
// (PRD US-98). A new chart is for nobody but its owner, so this is what one sees after adding it. Only says so.
import { computed } from 'vue'
import { ElAlert } from 'element-plus'
import type { Dashboard, DashboardChartSummary } from '../../api/types'
import { useAuthStore } from '../../stores/auth'
import { limitedCharts } from './access'

const props = defineProps<{
  dashboard: Pick<Dashboard, 'visibility' | 'visibleUserCount'>
  charts: readonly DashboardChartSummary[]
}>()

const auth = useAuthStore()
const forEverybody = computed(() => props.dashboard.visibility === 'ALL_USERS')
/** None while nobody else may see the dashboard. */
const shown = computed(() =>
  forEverybody.value || props.dashboard.visibleUserCount !== 0 ? limitedCharts(props.charts) : [],
)
// With a list of people on both sides the page cannot tell whether they are the same.
const title = computed(
  () => `以下图表${forEverybody.value ? '' : '可能'}还没有对同一批人开放，其他人打开仪表盘会看到“无权查看”：`,
)

function advice(chart: DashboardChartSummary): string {
  return auth.can('chart.visibility', chart) ? '到图表页点“可见范围”修改' : `请联系所有者 ${chart.ownerName} 修改`
}
</script>

<template>
  <el-alert
    v-if="shown.length > 0"
    type="warning"
    :closable="false"
    show-icon
    :title="title"
    data-test="limited-charts-notice"
  >
    <ul class="limited-charts-notice__list">
      <li
        v-for="c in shown"
        :key="c.id"
        :data-test="`limited-chart-${c.id}`"
      >
        「{{ c.name }}」{{ advice(c) }}
      </li>
    </ul>
  </el-alert>
</template>

<style scoped>
.limited-charts-notice__list {
  max-height: 120px;
  margin: 0;
  padding-left: 18px;
  overflow-y: auto;
  overflow-wrap: anywhere;
}
</style>
