<script setup lang="ts">
// In place of a page whose chart, dashboard or report the user may not see (`RESOURCE_NOT_VISIBLE`, 按人可见范围设计
// §8.3). It shows nothing about the resource: no name, no state.
import { ElAlert, ElButton } from 'element-plus'
import type { ApiError } from '../../api/errors'
import ErrorNotice from './ErrorNotice.vue'

defineProps<{
  /** For example 图表. */
  resourceName: string
  error: Pick<ApiError, 'message' | 'requestId'>
}>()
const emit = defineEmits<{ back: [] }>()
defineSlots<{ /** What else the user should know, for example that a draft is gone. */ default?: () => unknown }>()
</script>

<template>
  <el-alert
    type="warning"
    :closable="false"
    show-icon
    :title="`无权查看此${resourceName}`"
    data-test="not-visible"
  >
    <error-notice
      :message="error.message"
      :request-id="error.requestId"
    />
    <slot />
    <el-button
      class="resource-not-visible__back"
      size="small"
      data-test="not-visible-back"
      @click="emit('back')"
    >
      返回{{ resourceName }}列表
    </el-button>
  </el-alert>
</template>

<style scoped>
.resource-not-visible__back {
  margin-top: 8px;
}
</style>
