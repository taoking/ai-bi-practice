<script setup lang="ts">
// Datasource list (PRD US-10, US-70; the route is ADMIN only, 架构 §3.2). Create, edit, delete
// and the link to the detail page (sync, schema tree, preview; US-16, US-17; also ADMIN only)
// follow auth.can('datasource.manage'). The sync column shows the metadata sync status (US-10).
// ADMINs also see who may use each datasource, and a lasting notice while some are open to every
// editor (US-95).
import { computed, reactive, ref } from 'vue'
import { useRouter } from 'vue-router'
import { ElAlert, ElButton, ElMessage, ElMessageBox, ElTableColumn, ElTag } from 'element-plus'
import { deleteDatasource, listDatasources } from '../../api/endpoints/datasources'
import { isApiError, type ApiError } from '../../api/errors'
import type { Datasource, Id } from '../../api/types'
import ResourceList from '../../components/common/ResourceList.vue'
import { useConflictReload } from '../../composables/useConflictReload'
import { useList } from '../../composables/useList'
import { useAuthStore } from '../../stores/auth'
import { useUiStore } from '../../stores/ui'
import { ACCESS_MODE_LABELS, ACCESS_MODE_TAG_TYPES } from '../../utils/datasourceAccess'
import { formatDateTime } from '../../utils/format'
import { handleApiError } from '../../utils/handleError'
import { extractResourceInUse } from '../../utils/references'
import { DATASOURCE_TYPE_LABELS, privilegeSummary, SYNC_TAG_TYPES, syncDetail, syncSummary } from './labels'

const router = useRouter()
const auth = useAuthStore()
const ui = useUiStore()
const canManage = computed(() => auth.can('datasource.manage'))

const list = useList<Datasource>({ fetch: (params, signal) => listDatasources(params, signal) })
useConflictReload(() => reload())

/** Datasources open to all editors, over all pages and searches; null until known (US-95). */
const openCount = ref<number | null>(null)
const openCountFailed = ref(false)

/** An error shows as one: no notice would read as "none is open". */
async function loadOpenCount(): Promise<void> {
  if (!canManage.value) return
  try {
    openCount.value = (await listDatasources({ accessMode: 'ALL_EDITORS', page: 1, size: 1 })).total
    openCountFailed.value = false
  } catch {
    openCount.value = null
    openCountFailed.value = true
  }
}

void loadOpenCount()

async function reload(): Promise<void> {
  await Promise.all([list.reload(), loadOpenCount()])
}

/** Rows with a delete request in flight (PRD §2.12). */
const busy = reactive(new Set<Id>())

function openCreate(): void {
  void router.push('/datasources/new')
}

function openDetail(ds: Datasource): void {
  void router.push(`/datasources/${ds.id}`)
}

function openEdit(ds: Datasource): void {
  void router.push(`/datasources/${ds.id}/edit`)
}

function privilegeTagType(ds: Datasource): 'success' | 'warning' {
  return ds.privilege.level === 'READ_ONLY' ? 'success' : 'warning'
}

function privilegeTitle(ds: Datasource): string {
  const ack = ds.writeRiskAcknowledgement
  const lines = ds.privilege.findings.map((f) => f.message)
  if (ack) lines.push(`${ack.userName} 于 ${formatDateTime(ack.acknowledgedAt)} 确认风险`)
  return lines.join('\n')
}

/** ElMessageBox rejects with 'cancel' / 'close' when dismissed. */
async function confirmed(box: Promise<unknown>): Promise<boolean> {
  try {
    await box
    return true
  } catch {
    return false
  }
}

/** US-72: open the shared references dialog showing datasets that still use this datasource. */
function showInUse(ds: Datasource, e: ApiError): void {
  const { references, total } = extractResourceInUse(e.details)
  const count = Math.max(total, references.length)
  ui.openReferences({
    title: '无法删除',
    summary:
      count > 0 ? `「${ds.name}」被 ${count} 个资源引用，不能删除。` : `「${ds.name}」仍被引用，不能删除。`,
    hint: '先删除或改用其他数据源，再删除它。',
    references,
    total,
  })
}

async function remove(ds: Datasource): Promise<void> {
  if (busy.has(ds.id)) return
  const ok = await confirmed(
    ElMessageBox.confirm(`确定删除数据源「${ds.name}」？删除后不能恢复。`, '删除数据源', {
      type: 'warning',
      confirmButtonText: '删除',
      cancelButtonText: '取消',
    }),
  )
  if (!ok) return
  busy.add(ds.id)
  try {
    await deleteDatasource(ds.id)
    ElMessage.success(`已删除「${ds.name}」`)
    void reload()
  } catch (e) {
    if (isApiError(e) && e.code === 'RESOURCE_IN_USE') {
      showInUse(ds, e)
      return
    }
    handleApiError(e)
  } finally {
    busy.delete(ds.id)
  }
}
</script>

<!-- el-table-column types `row` as a plain record, hence the `row as Datasource` casts below. -->
<template>
  <section class="datasource-list-view">
    <h2 class="datasource-list-view__title">
      数据源
    </h2>
    <el-alert
      v-if="canManage && openCount"
      class="datasource-list-view__notice"
      type="warning"
      show-icon
      :closable="false"
      :title="`有 ${openCount} 个数据源对所有编辑者开放`"
      description="每个编辑者都能查看这些数据源的所有表和数据。点名称进入详情，在“使用授权”里可以改为只限指定的编辑者。"
      data-test="open-notice"
    />
    <el-alert
      v-if="canManage && openCountFailed"
      class="datasource-list-view__notice"
      type="warning"
      show-icon
      :closable="false"
      title="没有查到有几个数据源对所有编辑者开放"
      data-test="open-notice-error"
    >
      <el-button
        size="small"
        data-test="open-notice-retry"
        @click="loadOpenCount"
      >
        重试
      </el-button>
    </el-alert>
    <resource-list
      :list="list"
      resource-name="数据源"
      :can-create="canManage"
      create-text="新建数据源"
      @create="openCreate"
    >
      <template #actions>
        <el-button
          v-if="canManage"
          type="primary"
          data-test="datasource-create"
          @click="openCreate"
        >
          新建数据源
        </el-button>
      </template>

      <el-table-column
        prop="name"
        label="名称"
        sortable="custom"
        min-width="160"
      >
        <template #default="{ row }">
          <el-button
            v-if="canManage"
            link
            type="primary"
            data-test="open-detail"
            @click="openDetail(row as Datasource)"
          >
            <span data-test="name">{{ row.name }}</span>
          </el-button>
          <span
            v-else
            data-test="name"
          >{{ row.name }}</span>
        </template>
      </el-table-column>
      <el-table-column
        prop="type"
        label="类型"
        sortable="custom"
        width="120"
      >
        <template #default="{ row }">
          {{ DATASOURCE_TYPE_LABELS[(row as Datasource).type] }}
        </template>
      </el-table-column>
      <el-table-column
        label="主机"
        min-width="160"
      >
        <template #default="{ row }">
          {{ row.host }}:{{ row.port }}
        </template>
      </el-table-column>
      <el-table-column
        prop="database"
        label="库名"
        min-width="110"
      />
      <el-table-column
        label="权限检查"
        min-width="170"
      >
        <template #default="{ row }">
          <el-tag
            :type="privilegeTagType(row as Datasource)"
            size="small"
            :title="privilegeTitle(row as Datasource)"
            data-test="privilege"
          >
            {{ privilegeSummary(row as Datasource) }}
          </el-tag>
        </template>
      </el-table-column>
      <el-table-column
        v-if="canManage"
        label="使用范围"
        min-width="150"
      >
        <template #default="{ row }">
          <el-tag
            :type="ACCESS_MODE_TAG_TYPES[(row as Datasource).accessMode]"
            size="small"
            data-test="access-mode"
          >
            {{ ACCESS_MODE_LABELS[(row as Datasource).accessMode] }}
          </el-tag>
        </template>
      </el-table-column>
      <el-table-column
        label="元数据同步"
        min-width="130"
      >
        <template #default="{ row }">
          <el-tag
            :type="SYNC_TAG_TYPES[(row as Datasource).sync.status]"
            size="small"
            :title="syncDetail((row as Datasource).sync)"
            data-test="sync"
          >
            {{ syncSummary((row as Datasource).sync) }}
          </el-tag>
        </template>
      </el-table-column>
      <el-table-column
        prop="ownerName"
        label="所有者"
        min-width="100"
      />
      <el-table-column
        prop="updatedAt"
        label="更新时间"
        sortable="custom"
        width="170"
      >
        <template #default="{ row }">
          {{ formatDateTime(row.updatedAt) }}
        </template>
      </el-table-column>
      <el-table-column
        v-if="canManage"
        label="操作"
        width="140"
        fixed="right"
      >
        <template #default="{ row }">
          <div :data-test="`actions-${row.id}`">
            <el-button
              link
              type="primary"
              data-test="edit"
              @click="openEdit(row as Datasource)"
            >
              编辑
            </el-button>
            <el-button
              link
              type="danger"
              :disabled="busy.has(row.id)"
              data-test="delete"
              @click="remove(row as Datasource)"
            >
              删除
            </el-button>
          </div>
        </template>
      </el-table-column>
    </resource-list>
  </section>
</template>

<style scoped>
.datasource-list-view__notice {
  margin-bottom: 12px;
}

.datasource-list-view__title {
  margin: 0 0 16px;
  font-size: 20px;
}
</style>
