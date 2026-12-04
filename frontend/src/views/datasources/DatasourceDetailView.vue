<script setup lang="ts">
// Datasource detail (ADMIN, 架构 §3.2): connection summary, metadata sync with its status (US-16),
// the schema tree and the preview of the picked table (US-17).
//
// The sync request runs until the sync ends (up to 120 s) and returns its status. When another sync
// is already running (the automatic one after creating the datasource, or another admin's), the
// page polls the detail until it ends, then reloads the tree.
import { computed, onBeforeUnmount, ref, watch } from 'vue'
import { useRouter } from 'vue-router'
import { ElButton, ElMessage, ElTag } from 'element-plus'
import { getDatasource, syncDatasourceMetadata } from '../../api/endpoints/datasources'
import type { Datasource, DatasourceSync, SourceTable } from '../../api/types'
import SchemaTree from '../../components/metadata/SchemaTree.vue'
import TablePreview from '../../components/metadata/TablePreview.vue'
import { useAuthStore } from '../../stores/auth'
import { handleApiError } from '../../utils/handleError'
import { DATASOURCE_TYPE_LABELS, syncCounts } from './labels'
import SyncStatusPanel from './SyncStatusPanel.vue'

/** How often the detail is fetched again while a sync runs. */
const SYNC_POLL_MS = 3000

const LIST_ROUTE = '/datasources'

const props = defineProps<{ datasourceId: number }>()

const router = useRouter()
const auth = useAuthStore()
const canManage = computed(() => auth.can('datasource.manage'))

const datasource = ref<Datasource | null>(null)
/** The sync request is in flight. */
const syncing = ref(false)
const selected = ref<SourceTable | null>(null)
const tree = ref<InstanceType<typeof SchemaTree> | null>(null)
let pollTimer: ReturnType<typeof setTimeout> | null = null
let disposed = false

const running = computed(() => syncing.value || datasource.value?.sync.status === 'RUNNING')

const treeEmptyText = computed(() => {
  switch (datasource.value?.sync.status) {
    case 'RUNNING':
      return '正在同步元数据…'
    case 'FAILED':
      return '没有表结构：同步失败，原因见上方'
    case 'SUCCEEDED':
      return '数据源里没有表或视图'
    default:
      return canManage.value ? '还没有同步元数据，点"同步元数据"读取表结构' : '还没有同步元数据'
  }
})

async function load(): Promise<void> {
  stopPolling()
  datasource.value = null
  selected.value = null
  try {
    datasource.value = await getDatasource(props.datasourceId)
    if (datasource.value.sync.status === 'RUNNING') schedulePoll()
  } catch (e) {
    handleApiError(e)
    void router.push(LIST_ROUTE)
  }
}

function stopPolling(): void {
  if (pollTimer !== null) clearTimeout(pollTimer)
  pollTimer = null
}

function schedulePoll(): void {
  stopPolling()
  if (disposed) return
  pollTimer = setTimeout(() => void poll(), SYNC_POLL_MS)
}

async function poll(): Promise<void> {
  pollTimer = null
  const id = props.datasourceId
  try {
    const ds = await getDatasource(id)
    if (disposed || id !== props.datasourceId) return
    datasource.value = ds
    if (ds.sync.status === 'RUNNING') schedulePoll()
    else finished(ds.sync)
  } catch (e) {
    // Stop polling; the status stays "同步中" until the page is reloaded.
    if (!disposed) handleApiError(e)
  }
}

/** A sync ended (ours or one we waited for): refresh the tree and the selection. */
function finished(sync: DatasourceSync): void {
  if (sync.status === 'SUCCEEDED') {
    const counts = syncCounts(sync)
    ElMessage.success(counts ? `同步完成：${counts}` : '同步完成')
    selected.value = null
    void tree.value?.reload()
  } else if (sync.status === 'FAILED') {
    ElMessage.error(`同步失败：${sync.errorMessage ?? '未知原因'}`)
  }
}

async function sync(): Promise<void> {
  const ds = datasource.value
  if (!ds || running.value) return
  syncing.value = true
  try {
    const status = await syncDatasourceMetadata(ds.id)
    if (disposed || datasource.value?.id !== ds.id) return
    // The sync is system state: it does not change `version` or `updatedAt` (US-16).
    datasource.value = { ...datasource.value, sync: status }
    if (status.status === 'RUNNING') {
      ElMessage.info('已有同步正在进行，完成后自动刷新')
      schedulePoll()
    } else {
      finished(status)
    }
  } catch (e) {
    handleApiError(e)
  } finally {
    syncing.value = false
  }
}

function edit(): void {
  void router.push(`/datasources/${props.datasourceId}/edit`)
}

function back(): void {
  void router.push(LIST_ROUTE)
}

watch(() => props.datasourceId, () => void load(), { immediate: true })

onBeforeUnmount(() => {
  disposed = true
  stopPolling()
})
</script>

<template>
  <section class="datasource-detail-view">
    <div class="datasource-detail-view__head">
      <el-button
        link
        data-test="back"
        @click="back"
      >
        ← 数据源
      </el-button>
      <template v-if="datasource">
        <h2
          class="datasource-detail-view__title"
          data-test="title"
        >
          {{ datasource.name }}
        </h2>
        <el-tag size="small">
          {{ DATASOURCE_TYPE_LABELS[datasource.type] }}
        </el-tag>
        <span class="datasource-detail-view__spacer" />
        <el-button
          v-if="canManage"
          data-test="edit"
          @click="edit"
        >
          编辑
        </el-button>
      </template>
    </div>

    <div
      v-if="!datasource"
      class="datasource-detail-view__loading"
      data-test="loading"
    >
      加载中…
    </div>
    <template v-else>
      <div
        class="datasource-detail-view__info"
        data-test="info"
      >
        {{ datasource.host }}:{{ datasource.port }} / {{ datasource.database }} · 用户 {{ datasource.username }} · 时区 {{ datasource.timezone }}
      </div>

      <div class="datasource-detail-view__sync">
        <span class="datasource-detail-view__label">元数据</span>
        <SyncStatusPanel :sync="datasource.sync" />
        <el-button
          v-if="canManage"
          type="primary"
          :loading="running"
          :disabled="running"
          data-test="sync"
          @click="sync"
        >
          {{ running ? '同步中…' : '同步元数据' }}
        </el-button>
      </div>

      <div class="datasource-detail-view__body">
        <aside class="datasource-detail-view__tree">
          <SchemaTree
            ref="tree"
            :datasource="datasource"
            :selected="selected"
            :empty-text="treeEmptyText"
            @select="selected = $event"
          />
        </aside>
        <main class="datasource-detail-view__preview">
          <TablePreview
            v-if="selected"
            :datasource-id="datasource.id"
            :table="selected"
          />
          <div
            v-else
            class="datasource-detail-view__hint"
            data-test="preview-hint"
          >
            在左侧选择一张表或视图，查看前 100 行数据
          </div>
        </main>
      </div>
    </template>
  </section>
</template>

<style scoped>
.datasource-detail-view {
  display: flex;
  flex-direction: column;
  gap: 12px;
  height: 100%;
  min-height: 0;
}

.datasource-detail-view__head {
  display: flex;
  gap: 12px;
  align-items: center;
}

.datasource-detail-view__title {
  margin: 0;
  font-size: 20px;
}

.datasource-detail-view__spacer {
  flex: 1;
}

.datasource-detail-view__info {
  color: var(--el-text-color-secondary);
}

.datasource-detail-view__sync {
  display: flex;
  gap: 12px;
  align-items: center;
  padding: 12px;
  background: var(--el-fill-color-light);
  border-radius: 4px;
}

.datasource-detail-view__sync > :nth-child(2) {
  flex: 1;
}

.datasource-detail-view__label {
  font-weight: 600;
}

.datasource-detail-view__body {
  display: flex;
  flex: 1;
  gap: 16px;
  min-height: 480px;
}

.datasource-detail-view__tree {
  display: flex;
  flex: 0 0 300px;
  flex-direction: column;
  min-height: 0;
  padding-right: 16px;
  border-right: 1px solid var(--el-border-color-lighter);
}

.datasource-detail-view__preview {
  flex: 1;
  min-width: 0;
  min-height: 0;
}

.datasource-detail-view__hint,
.datasource-detail-view__loading {
  padding: 24px 0;
  color: var(--el-text-color-secondary);
}
</style>
