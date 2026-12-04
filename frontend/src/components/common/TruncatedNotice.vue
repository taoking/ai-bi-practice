<script setup lang="ts">
// "结果已截断，只显示前 N 行" (US-25): shown above any query result with `truncated: true`. Used by
// the chart container, table preview and dataset preview; the caller decides when to show it.
defineProps<{
  /** Rows actually shown: the result's `rowCount`. */
  rows: number
}>()
</script>

<template>
  <div
    class="truncated-notice"
    role="status"
    data-testid="truncated-notice"
  >
    结果已截断，只显示前 {{ rows }} 行
  </div>
</template>

<style scoped>
.truncated-notice {
  margin-bottom: 4px;
  font-size: 12px;
  color: var(--el-color-warning);
}
</style>
