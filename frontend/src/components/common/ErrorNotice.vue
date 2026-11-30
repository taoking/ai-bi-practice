<script setup lang="ts">
// Error message plus a copyable request ID (US-71). Rendered inside ElMessage by
// utils/handleError.ts; can also be placed inline (e.g. a chart's error state).
import { ref } from 'vue'
import { ElButton } from 'element-plus'
import { copyText } from '../../utils/clipboard'

const props = withDefaults(defineProps<{ message: string; requestId?: string }>(), {
  requestId: undefined,
})

const copyState = ref<'idle' | 'copied' | 'failed'>('idle')

async function copy(): Promise<void> {
  if (!props.requestId) return
  copyState.value = (await copyText(props.requestId)) ? 'copied' : 'failed'
}
</script>

<template>
  <div class="error-notice">
    <div class="error-notice__message">
      {{ message }}
    </div>
    <div
      v-if="requestId"
      class="error-notice__request"
    >
      请求 ID：<code
        class="error-notice__id"
        data-testid="request-id"
      >{{ requestId }}</code>
      <el-button
        link
        type="primary"
        size="small"
        data-testid="copy-request-id"
        @click="copy"
      >
        {{ copyState === 'copied' ? '已复制' : copyState === 'failed' ? '复制失败，请手动选择' : '复制' }}
      </el-button>
    </div>
  </div>
</template>

<style scoped>
.error-notice__request {
  margin-top: 4px;
  font-size: 12px;
}

.error-notice__id {
  user-select: all;
}
</style>
