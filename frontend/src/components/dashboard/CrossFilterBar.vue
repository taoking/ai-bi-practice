<script setup lang="ts">
// The selections made by clicking charts, shown under the filter bar in view mode (PRD US-64). Stays
// in place while nothing is selected, so that the first click does not move the charts.
import { ElTag } from 'element-plus'
import type { Id } from '../../api/types'

export interface CrossFilterTag {
  sourceChartId: Id
  /** "区域 = 华东（来自：各区域销售额）" */
  text: string
  /** The selected value is not on its chart now; the condition still applies. */
  missing: boolean
}

defineProps<{ tags: readonly CrossFilterTag[] }>()
const emit = defineEmits<{ remove: [sourceChartId: Id] }>()
</script>

<template>
  <div
    class="cross-filter-bar"
    data-test="cross-filter-bar"
  >
    <span class="cross-filter-bar__label">联动</span>
    <span
      v-if="tags.length === 0"
      class="cross-filter-bar__hint"
      data-test="cross-filter-hint"
    >
      点击开启了联动的图表，可以筛选其他图表
    </span>
    <el-tag
      v-for="tag in tags"
      :key="tag.sourceChartId"
      class="cross-filter-bar__tag"
      :type="tag.missing ? 'info' : 'primary'"
      :data-test="`cross-filter-tag-${tag.sourceChartId}`"
    >
      <span
        class="cross-filter-bar__text"
        :title="tag.text"
      >{{ tag.text }}</span>
      <span
        v-if="tag.missing"
        class="cross-filter-bar__missing"
        :data-test="`cross-filter-missing-${tag.sourceChartId}`"
      >当前图上没有这个值</span>
      <button
        type="button"
        class="cross-filter-bar__remove"
        :aria-label="`取消联动：${tag.text}`"
        :data-test="`cross-filter-remove-${tag.sourceChartId}`"
        @click="emit('remove', tag.sourceChartId)"
      >
        ×
      </button>
    </el-tag>
  </div>
</template>

<style scoped>
.cross-filter-bar {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 6px 8px;
  min-height: 24px;
  font-size: 13px;
}

.cross-filter-bar__label {
  color: var(--el-text-color-regular);
}

.cross-filter-bar__hint {
  font-size: 12px;
  color: var(--el-text-color-secondary);
}

.cross-filter-bar__tag {
  max-width: 100%;
}

.cross-filter-bar__tag :deep(.el-tag__content) {
  display: flex;
  align-items: center;
  gap: 6px;
  min-width: 0;
}

/* Values can be up to 1000 characters long. */
.cross-filter-bar__text {
  max-width: 420px;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.cross-filter-bar__missing {
  flex: none;
  color: var(--el-color-warning-dark-2);
}

.cross-filter-bar__remove {
  flex: none;
  width: 16px;
  height: 16px;
  padding: 0;
  font-size: 14px;
  line-height: 16px;
  color: inherit;
  cursor: pointer;
  background: none;
  border: 0;
  border-radius: 50%;
}

.cross-filter-bar__remove:hover {
  background: var(--el-fill-color-dark);
}
</style>
