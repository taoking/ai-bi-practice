<script setup lang="ts">
// Table preview (US-17): the first 100 rows of a table or view picked in the SchemaTree, unsorted
// (#19). A table dropped from the source since the last sync fails with 502 QUERY_FAILED: the
// message asks for a new metadata sync.
import { onBeforeUnmount, ref, watch } from 'vue'
import { ElButton } from 'element-plus'
import { previewSourceTable } from '../../api/endpoints/datasources'
import { isAbortError, isApiError, notFoundResourceType } from '../../api/errors'
import type { Id, QueryResult, SourceTable } from '../../api/types'
import ErrorNotice from '../common/ErrorNotice.vue'
import PreviewTable from '../common/PreviewTable.vue'

const props = defineProps<{
  datasourceId: Id
  table: SourceTable
}>()

const result = ref<QueryResult | null>(null)
const loading = ref(false)
const error = ref<{ message: string; requestId?: string } | null>(null)
let controller: AbortController | null = null

/** What to tell the user for a failed preview. */
function describeError(e: unknown): { message: string; requestId?: string } {
  if (!isApiError(e)) return { message: '预览失败' }
  switch (e.code) {
    case 'QUERY_FAILED':
      return {
        message: `查询这张表失败，它可能已在数据源里被删除或修改，请重新同步元数据。（${e.message}）`,
        requestId: e.requestId,
      }
    case 'NOT_FOUND':
      // Which one is gone decides what helps (PR #156 review).
      switch (notFoundResourceType(e)) {
        case 'TABLE':
          return { message: '这张表已不在表结构里，请刷新表结构树。', requestId: e.requestId }
        case 'DATASOURCE':
          return { message: '这个数据源已被删除。', requestId: e.requestId }
        default:
          return { message: e.message, requestId: e.requestId }
      }
    default:
      return { message: e.message, requestId: e.requestId }
  }
}

async function load(): Promise<void> {
  controller?.abort()
  const c = new AbortController()
  controller = c
  loading.value = true
  error.value = null
  try {
    const r = await previewSourceTable(props.datasourceId, { schema: props.table.schema, table: props.table.name }, c.signal)
    if (controller !== c) return
    result.value = r
  } catch (e) {
    if (isAbortError(e) || controller !== c) return
    result.value = null
    error.value = describeError(e)
  } finally {
    if (controller === c) loading.value = false
  }
}

watch(
  () => [props.datasourceId, props.table.schema, props.table.name],
  () => {
    result.value = null
    void load()
  },
  { immediate: true },
)

onBeforeUnmount(() => controller?.abort())
</script>

<template>
  <div
    class="table-preview"
    data-testid="table-preview"
  >
    <div class="table-preview__head">
      <span
        class="table-preview__title"
        data-testid="table-preview-title"
      >{{ table.schema }}.{{ table.name }}<template v-if="table.type === 'VIEW'">（视图）</template></span>
      <span class="table-preview__hint">前 100 行，按数据库返回的顺序</span>
      <el-button
        size="small"
        :loading="loading"
        data-testid="table-preview-refresh"
        @click="load"
      >
        刷新
      </el-button>
    </div>
    <div
      v-if="error"
      class="table-preview__message"
      data-testid="table-preview-error"
    >
      <ErrorNotice
        :message="error.message"
        :request-id="error.requestId"
      />
    </div>
    <div
      v-else-if="!result"
      class="table-preview__message"
      data-testid="table-preview-loading"
    >
      加载中…
    </div>
    <PreviewTable
      v-else
      class="table-preview__body"
      :result="result"
    />
  </div>
</template>

<style scoped>
.table-preview {
  display: flex;
  flex-direction: column;
  gap: 8px;
  height: 100%;
  min-height: 0;
}

.table-preview__head {
  display: flex;
  gap: 12px;
  align-items: center;
}

.table-preview__title {
  font-weight: 600;
}

.table-preview__hint {
  flex: 1;
  font-size: 12px;
  color: var(--el-text-color-secondary);
}

.table-preview__message {
  padding: 16px 0;
  color: var(--el-text-color-secondary);
}

.table-preview__body {
  flex: 1;
  min-height: 0;
}
</style>
