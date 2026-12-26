<script setup lang="ts">
// Expanded row of the audit log (PRD US-93): `details` and the copyable request ID.
// Everything is rendered as text (no v-html).
import { computed, ref } from 'vue'
import { ElButton } from 'element-plus'
import type { AuditLog } from '../../api/types'
import { copyText } from '../../utils/clipboard'
import { EMPTY_CELL } from '../../utils/format'
import { detailRows } from './auditLabels'

const props = defineProps<{ log: AuditLog }>()

const rows = computed(() => detailRows(props.log.details, props.log.action))
const copyState = ref<'idle' | 'copied' | 'failed'>('idle')

async function copy(): Promise<void> {
  if (!props.log.requestId) return
  copyState.value = (await copyText(props.log.requestId)) ? 'copied' : 'failed'
}
</script>

<template>
  <dl
    class="audit-log-details"
    data-test="audit-details"
  >
    <template
      v-for="row in rows"
      :key="row.key"
    >
      <dt>{{ row.label }}</dt>
      <dd :data-test="`detail-${row.key}`">
        {{ row.value }}
      </dd>
    </template>
    <template v-if="rows.length === 0">
      <dt>附加信息</dt>
      <dd data-test="details-empty">
        无
      </dd>
    </template>
    <dt>请求 ID</dt>
    <dd>
      <template v-if="log.requestId">
        <code
          class="audit-log-details__id"
          data-test="request-id"
        >{{ log.requestId }}</code>
        <el-button
          link
          type="primary"
          size="small"
          data-test="copy-request-id"
          @click="copy"
        >
          {{ copyState === 'copied' ? '已复制' : copyState === 'failed' ? '复制失败，请手动选择' : '复制' }}
        </el-button>
      </template>
      <template v-else>
        {{ EMPTY_CELL }}
      </template>
    </dd>
  </dl>
</template>

<style scoped>
.audit-log-details {
  display: grid;
  grid-template-columns: max-content 1fr;
  gap: 6px 16px;
  margin: 0;
  padding: 4px 48px;
  font-size: 13px;
}

.audit-log-details dt {
  color: var(--el-text-color-secondary);
}

.audit-log-details dd {
  min-width: 0;
  margin: 0;
  overflow-wrap: anywhere;
}

.audit-log-details__id {
  margin-right: 8px;
  user-select: all;
}
</style>
