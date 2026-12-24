<script setup lang="ts">
// Datasource detail (ADMIN, 架构 §3.2): connection summary, metadata sync with its status (US-16),
// the schema tree and the preview of the picked table (US-17), and on a second tab who may use the
// datasource and what is public already (US-95).
//
// The sync request runs until the sync ends (up to 120 s) and returns its status. When another sync
// is already running (the automatic one after creating the datasource, or another admin's), the
// page polls the detail until it ends, then reloads the tree. A failed poll is retried up to
// POLL_MAX_RETRIES times with a growing delay; when the retries fail too (4 failures in a row), or
// at once for a 404, the page stops waiting, says the shown status may be stale and enables the
// sync button again, so a network hiccup cannot lock it (PR #156 review).
import { computed, onBeforeUnmount, ref, watch } from 'vue'
import { useRouter } from 'vue-router'
import { ElAlert, ElButton, ElMessage, ElTabPane, ElTabs, ElTag } from 'element-plus'
import { getDatasource, syncDatasourceMetadata } from '../../api/endpoints/datasources'
import { isApiError } from '../../api/errors'
import type { Datasource, DatasourceAccessSettings, DatasourceSync, SourceTable } from '../../api/types'
import SchemaTree from '../../components/metadata/SchemaTree.vue'
import TablePreview from '../../components/metadata/TablePreview.vue'
import { useAuthStore } from '../../stores/auth'
import { ACCESS_MODE_LABELS, ACCESS_MODE_TAG_TYPES } from '../../utils/datasourceAccess'
import { handleApiError } from '../../utils/handleError'
import DatasourceAccessPanel from './DatasourceAccessPanel.vue'
import { DATASOURCE_TYPE_LABELS, syncCounts } from './labels'
import PublishedContent from './PublishedContent.vue'
import SyncStatusPanel from './SyncStatusPanel.vue'

/** How often the detail is fetched again while a sync runs. */
const SYNC_POLL_MS = 3000
/**
 * Retries after a failed poll; the delay doubles each time (6 s, 12 s, 24 s). Polling stops at the
 * failure after the last retry: 1 + POLL_MAX_RETRIES failures in a row.
 */
const POLL_MAX_RETRIES = 3

const LIST_ROUTE = '/datasources'

const props = defineProps<{ datasourceId: number }>()

const router = useRouter()
const auth = useAuthStore()
const canManage = computed(() => auth.can('datasource.manage'))

const datasource = ref<Datasource | null>(null)
/** Our own sync request is in flight; `syncStartedAt` is when it was sent. */
const syncing = ref(false)
const syncStartedAt = ref('')
/** Polling gave up after errors: the shown status may be stale, so the button is enabled again. */
const pollGaveUp = ref(false)
const tab = ref<'schema' | 'access'>('schema')
const published = ref<InstanceType<typeof PublishedContent> | null>(null)
const selected = ref<SourceTable | null>(null)
const tree = ref<InstanceType<typeof SchemaTree> | null>(null)
let pollTimer: ReturnType<typeof setTimeout> | null = null
let pollFailures = 0
let disposed = false

/**
 * The status to show. While our own request runs, the stored status predates the click, so show
 * RUNNING from the click on, like the button does (PR #156 review). Tables of the last successful
 * sync are kept meanwhile, as the backend does.
 */
const shownSync = computed<DatasourceSync | null>(() => {
  const s = datasource.value?.sync
  if (!s) return null
  if (!syncing.value || s.status === 'RUNNING') return s
  const kept = s.lastSucceededAt !== undefined
  return {
    status: 'RUNNING',
    startedAt: syncStartedAt.value,
    lastSucceededAt: s.lastSucceededAt,
    tableCount: kept ? s.tableCount : undefined,
    columnCount: kept ? s.columnCount : undefined,
    truncated: kept ? s.truncated : false,
  }
})

const running = computed(() => syncing.value || (shownSync.value?.status === 'RUNNING' && !pollGaveUp.value))

const treeEmptyText = computed(() => {
  switch (shownSync.value?.status) {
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
  const id = props.datasourceId
  try {
    const ds = await getDatasource(id)
    // Left the page, or moved on to another datasource, while this was loading (PR #156 review).
    if (disposed || id !== props.datasourceId) return
    datasource.value = ds
    if (ds.sync.status === 'RUNNING') schedulePoll()
  } catch (e) {
    if (disposed || id !== props.datasourceId) return
    handleApiError(e)
    void router.push(LIST_ROUTE)
  }
}

function clearPollTimer(): void {
  if (pollTimer !== null) clearTimeout(pollTimer)
  pollTimer = null
}

function stopPolling(): void {
  clearPollTimer()
  pollFailures = 0
  pollGaveUp.value = false
}

function schedulePoll(delay = SYNC_POLL_MS): void {
  clearPollTimer()
  if (disposed) return
  pollTimer = setTimeout(() => void poll(), delay)
}

async function poll(): Promise<void> {
  pollTimer = null
  const id = props.datasourceId
  try {
    const ds = await getDatasource(id)
    if (disposed || id !== props.datasourceId) return
    pollFailures = 0
    const shown = datasource.value
    // Asked before the access was saved: keep the saved mode (US-95).
    datasource.value =
      shown && shown.version > ds.version ? { ...ds, accessMode: shown.accessMode, version: shown.version } : ds
    if (ds.sync.status === 'RUNNING') schedulePoll()
    else finished(ds.sync)
  } catch (e) {
    if (disposed || id !== props.datasourceId) return
    // 401: http.ts already sent the user to the login page.
    if (isApiError(e) && e.code === 'UNAUTHENTICATED') return
    pollFailures += 1
    const gone = isApiError(e) && e.code === 'NOT_FOUND'
    if (!gone && pollFailures <= POLL_MAX_RETRIES) {
      schedulePoll(SYNC_POLL_MS * 2 ** pollFailures)
      return
    }
    // Give up: say why and enable the button; syncing again returns the current status.
    pollGaveUp.value = true
    handleApiError(e)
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
  stopPolling()
  syncStartedAt.value = new Date().toISOString()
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

/**
 * The access panel read or saved the grants: same `version` as the datasource (US-95). The panel keeps the version it
 * read itself, so a newer one polled here cannot make it overwrite somebody else's change.
 */
function onAccessSettings(settings: DatasourceAccessSettings): void {
  const ds = datasource.value
  if (!ds || settings.version < ds.version) return
  datasource.value = { ...ds, accessMode: settings.accessMode, version: settings.version }
}

/**
 * What is public may have grown since it was read (CR-007 §5), so it is read again after every save and whenever the
 * tab is opened again. On the first opening it is not mounted yet and reads by itself.
 */
function refreshPublished(): void {
  published.value?.refresh()
}

watch(tab, (name) => {
  if (name === 'access') refreshPublished()
})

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
        <el-tag
          v-if="canManage"
          :type="ACCESS_MODE_TAG_TYPES[datasource.accessMode]"
          size="small"
          data-test="access-mode-tag"
        >
          {{ ACCESS_MODE_LABELS[datasource.accessMode] }}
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
      <el-alert
        v-if="datasource.type === 'MYSQL' && /mariadb/i.test(datasource.serverVersion ?? '')"
        data-test="vendor-mismatch"
        type="warning"
        show-icon
        :closable="false"
        title="此数据源已保存为 MySQL，但服务器版本显示为 MariaDB"
        description="已保存的数据源不能修改类型。请按 MariaDB 类型重建数据源，或编辑连接信息，将目标更换为 MySQL 服务器。"
      />
      <div
        class="datasource-detail-view__info"
        data-test="info"
      >
        {{ datasource.host }}:{{ datasource.port }} / {{ datasource.database }} · 用户 {{ datasource.username }} · 时区 {{ datasource.timezone }}
      </div>

      <div class="datasource-detail-view__sync">
        <span class="datasource-detail-view__label">元数据</span>
        <div class="datasource-detail-view__status">
          <SyncStatusPanel :sync="shownSync ?? datasource.sync" />
          <div
            v-if="pollGaveUp"
            class="datasource-detail-view__stale"
            data-test="sync-stale"
          >
            同步状态暂时获取不到，上面的状态可能已过期；可稍后刷新页面，或重新同步查看当前状态。
          </div>
        </div>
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

      <el-tabs
        v-model="tab"
        class="datasource-detail-view__tabs"
        data-test="tabs"
      >
        <el-tab-pane
          label="表结构"
          name="schema"
        >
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
        </el-tab-pane>
        <el-tab-pane
          v-if="canManage"
          label="使用授权"
          name="access"
          lazy
        >
          <div class="datasource-detail-view__access">
            <DatasourceAccessPanel
              :key="datasource.id"
              :datasource-id="datasource.id"
              @settings="onAccessSettings"
              @saved="refreshPublished"
            />
            <PublishedContent
              ref="published"
              :key="datasource.id"
              :datasource-id="datasource.id"
            />
          </div>
        </el-tab-pane>
      </el-tabs>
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

.datasource-detail-view__status {
  flex: 1;
}

.datasource-detail-view__stale {
  margin-top: 4px;
  font-size: 12px;
  color: var(--el-text-color-secondary);
}

.datasource-detail-view__label {
  font-weight: 600;
}

.datasource-detail-view__tabs {
  flex: 1;
  min-height: 540px;
}

.datasource-detail-view__tabs :deep(.el-tabs__content) {
  flex: 1;
  min-height: 0;
  overflow-y: auto;
}

.datasource-detail-view__tabs :deep(#pane-schema) {
  height: 100%;
}

.datasource-detail-view__body {
  display: flex;
  gap: 16px;
  height: 100%;
}

.datasource-detail-view__access {
  display: flex;
  flex-direction: column;
  gap: 32px;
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
