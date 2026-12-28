<script setup lang="ts">
// In place of a chart the user may not see (PRD US-98, 按人可见范围设计 §8.2): its owner, and nothing else about it.
defineProps<{
  chartId: number
  ownerName: string
  editing?: boolean
  /** The chart is on the saved dashboard. A new one is refused when saving. */
  persisted?: boolean
}>()
</script>

<template>
  <div
    class="restricted-chart"
    :data-test="`restricted-chart-${chartId}`"
  >
    <svg
      class="restricted-chart__lock"
      viewBox="0 0 24 24"
      width="24"
      height="24"
      fill="none"
      stroke="currentColor"
      stroke-width="2"
      aria-hidden="true"
    >
      <rect
        x="5"
        y="11"
        width="14"
        height="9"
        rx="2"
      />
      <path d="M8 11V8a4 4 0 0 1 8 0v3" />
    </svg>
    <p class="restricted-chart__title">
      无权查看此图表{{ editing ? (persisted ? '（可调整位置或移除）' : '（请移除后再保存仪表盘）') : '' }}
    </p>
    <p>如需查看，请联系图表所有者：{{ ownerName }}</p>
    <p
      v-if="editing && persisted"
      :data-test="`restricted-chart-notice-${chartId}`"
    >
      保存仪表盘将一并清除不可见图表的联动配置（如有），如需保留请联系管理员操作。
    </p>
  </div>
</template>

<style scoped>
/* No centering on the main axis: in a small card the top must stay reachable by scrolling. */
.restricted-chart {
  display: flex;
  flex: 1 1 0;
  flex-direction: column;
  align-items: center;
  gap: 6px;
  min-height: 0;
  padding: 12px;
  overflow: auto;
  font-size: 13px;
  text-align: center;
  color: var(--el-text-color-secondary);
}

.restricted-chart > :first-child {
  margin-top: auto;
}

.restricted-chart > :last-child {
  margin-bottom: auto;
}

.restricted-chart p {
  margin-top: 0;
  overflow-wrap: anywhere;
}

.restricted-chart p:not(:last-child) {
  margin-bottom: 0;
}

.restricted-chart__lock {
  flex: none;
}

.restricted-chart__title {
  font-size: 14px;
  color: var(--el-text-color-regular);
}
</style>
