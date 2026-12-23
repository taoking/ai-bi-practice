<script setup lang="ts">
// "预览" tab of the dataset detail page (US-32): the first 100 rows of the visible fields, headers
// are the display names (the backend leaves hidden fields out and labels the columns), in database
// order (no sort, PR #154). Reloads when `version` changes, i.e. after the fields were saved.
import { onBeforeUnmount, ref, watch } from 'vue'
import { ElButton } from 'element-plus'
import { previewDataset } from '../../api/endpoints/datasets'
import { isAbortError, isApiError, notFoundResourceType } from '../../api/errors'
import type { Dataset, Id, QueryResult, Version } from '../../api/types'
import ErrorNotice from '../../components/common/ErrorNotice.vue'
import PreviewTable from '../../components/common/PreviewTable.vue'

const props = defineProps<{
  datasetId: Id
  kind: Dataset['kind']
  /** The saved version; a new one means the fields changed. */
  version: Version
}>()

const result = ref<QueryResult | null>(null)
const loading = ref(false)
const error = ref<{ message: string; requestId?: string } | null>(null)
let controller: AbortController | null = null

function describeError(e: unknown): { message: string; requestId?: string } {
  if (!isApiError(e)) return { message: '预览失败' }
  switch (e.code) {
    case 'QUERY_FAILED':
      // A SQL dataset has no source table: show the backend message as is (#386).
      if (props.kind === 'SQL') return { message: e.message, requestId: e.requestId }
      return {
        message: `查询失败，来源表可能已在数据源里被删除或修改。（${e.message}）`,
        requestId: e.requestId,
      }
    case 'NOT_FOUND':
      return {
        message: notFoundResourceType(e) === 'DATASET' ? '这个数据集已被删除。' : e.message,
        requestId: e.requestId,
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
    const r = await previewDataset(props.datasetId, c.signal)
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
  () => [props.datasetId, props.version],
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
    class="dataset-preview"
    data-testid="dataset-preview"
  >
    <div class="dataset-preview__head">
      <span class="dataset-preview__hint">前 100 行，按数据库返回的顺序；隐藏的字段不显示</span>
      <el-button
        size="small"
        :loading="loading"
        data-testid="dataset-preview-refresh"
        @click="load"
      >
        刷新
      </el-button>
    </div>
    <div
      v-if="error"
      class="dataset-preview__message"
      data-testid="dataset-preview-error"
    >
      <ErrorNotice
        :message="error.message"
        :request-id="error.requestId"
      />
    </div>
    <div
      v-else-if="!result"
      class="dataset-preview__message"
      data-testid="dataset-preview-loading"
    >
      加载中…
    </div>
    <div
      v-else-if="result.columns.length === 0"
      class="dataset-preview__message"
      data-testid="dataset-preview-no-columns"
    >
      所有字段都已隐藏，没有可预览的列
    </div>
    <PreviewTable
      v-else
      class="dataset-preview__body"
      :result="result"
    />
  </div>
</template>

<style scoped>
.dataset-preview {
  display: flex;
  flex-direction: column;
  gap: 8px;
  height: 100%;
  min-height: 0;
}

.dataset-preview__head {
  display: flex;
  gap: 12px;
  align-items: center;
}

.dataset-preview__hint {
  flex: 1;
  font-size: 12px;
  color: var(--el-text-color-secondary);
}

.dataset-preview__message {
  padding: 16px 0;
  color: var(--el-text-color-secondary);
}

.dataset-preview__body {
  flex: 1;
  min-height: 0;
}
</style>
