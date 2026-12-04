<script setup lang="ts">
// Metadata sync status on the datasource detail page (US-16): never synced / running / succeeded
// (time, table and column counts, "已截断") / failed (reason). The sync button is the parent's.
import { computed } from 'vue'
import { ElTag } from 'element-plus'
import type { DatasourceSync } from '../../api/types'
import { formatDateTime } from '../../utils/format'
import { SYNC_STATUS_LABELS, SYNC_TAG_TYPES, syncCounts } from './labels'

const props = defineProps<{ sync: DatasourceSync }>()

const time = (iso: string | undefined) => (iso ? formatDateTime(iso) : '')

/** Tables from an earlier sync are kept while a new one runs or after it fails. */
const kept = computed(() => {
  const s = props.sync
  if ((s.status !== 'RUNNING' && s.status !== 'FAILED') || !s.lastSucceededAt) return ''
  const counts = syncCounts(s)
  return `表结构来自 ${time(s.lastSucceededAt)} 的同步${counts ? `（${counts}）` : ''}`
})
</script>

<template>
  <div
    class="sync-status"
    :data-status="sync.status"
    data-testid="sync-status"
  >
    <el-tag
      :type="SYNC_TAG_TYPES[sync.status]"
      data-testid="sync-status-tag"
    >
      {{ SYNC_STATUS_LABELS[sync.status] }}
    </el-tag>
    <span
      v-if="sync.status === 'NEVER'"
      class="sync-status__detail"
      data-testid="sync-status-detail"
    >还没有读取过表结构</span>
    <span
      v-else-if="sync.status === 'RUNNING'"
      class="sync-status__detail"
      data-testid="sync-status-detail"
    >正在读取表结构，最长 2 分钟<template v-if="sync.startedAt">，开始于 {{ time(sync.startedAt) }}</template></span>
    <span
      v-else-if="sync.status === 'SUCCEEDED'"
      class="sync-status__detail"
      data-testid="sync-status-detail"
    >
      {{ time(sync.finishedAt) }}<template v-if="syncCounts(sync)">，{{ syncCounts(sync) }}</template>
      <el-tag
        v-if="sync.truncated"
        type="warning"
        size="small"
        class="sync-status__truncated"
        title="表数超过上限，只同步了按 schema、表名排序的前若干张表"
        data-testid="sync-status-truncated"
      >已截断</el-tag>
    </span>
    <span
      v-else
      class="sync-status__detail sync-status__error"
      data-testid="sync-status-detail"
    >{{ time(sync.finishedAt) }}<template v-if="sync.finishedAt">，</template>原因：{{ sync.errorMessage || '未知' }}</span>
    <div
      v-if="kept"
      class="sync-status__kept"
      data-testid="sync-status-kept"
    >
      {{ kept }}
    </div>
  </div>
</template>

<style scoped>
.sync-status {
  display: flex;
  flex-wrap: wrap;
  gap: 8px;
  align-items: center;
}

.sync-status__detail {
  color: var(--el-text-color-regular);
}

.sync-status__error {
  color: var(--el-color-danger);
}

.sync-status__truncated {
  margin-left: 8px;
}

.sync-status__kept {
  flex-basis: 100%;
  font-size: 12px;
  color: var(--el-text-color-secondary);
}
</style>
