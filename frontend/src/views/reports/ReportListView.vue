<script setup lang="ts">
// Report list page (PRD US-70, US-96, US-97; all roles, 架构 §3.2, §3.7):
// pagination, search, sorting (name, createdAt, updatedAt), visibility badge ("未发布" / "已发布"),
// create button (ADMIN/EDITOR), view link, and owner/ADMIN edit, publish / unpublish & delete actions.
import { computed, onBeforeUnmount, reactive, ref } from 'vue'
import { useRouter } from 'vue-router'
import { ElButton, ElMessage, ElTableColumn, ElTag } from 'element-plus'
import { deleteReport, listReports } from '../../api/endpoints/reports'
import type { Id, ReportSummary } from '../../api/types'
import NotGrantedNotice from '../../components/common/NotGrantedNotice.vue'
import ResourceList from '../../components/common/ResourceList.vue'
import { useConflictReload } from '../../composables/useConflictReload'
import { useList } from '../../composables/useList'
import { reportVisibilityLabel, reportVisibilityTagType } from '../../report/visibility'
import { useAuthStore } from '../../stores/auth'
import { formatDateTime } from '../../utils/format'
import {
  confirmDeleteReport,
  confirmVisibilityAction,
  explainReportDeleteError,
  runVisibilityAction,
  VISIBILITY_ACTION_LABELS,
  visibilityActionFor,
} from './reportLabels'

const router = useRouter()
const auth = useAuthStore()
const canCreate = computed(() => auth.can('report.create'))

const list = useList<ReportSummary>({
  fetch: (params, signal) => listReports(params, signal),
})

useConflictReload(() => list.reload())

/** Rows with a request in flight (PRD §2.12). */
const busy = reactive(new Set<Id>())
/** Name of the report that could not be published for lack of a datasource grant. */
const publishRefused = ref<string | null>(null)

let disposed = false
onBeforeUnmount(() => {
  disposed = true
})

function openCreate(): void {
  void router.push('/reports/new')
}

function openView(report: ReportSummary): void {
  void router.push(`/reports/${report.id}`)
}

function openEdit(report: ReportSummary): void {
  void router.push(`/reports/${report.id}/edit`)
}

async function remove(report: ReportSummary): Promise<void> {
  if (busy.has(report.id)) return
  if (!(await confirmDeleteReport(report.name))) return
  busy.add(report.id)
  try {
    await deleteReport(report.id)
    ElMessage.success(`已删除「${report.name}」`)
    void list.reload()
  } catch (e) {
    if (explainReportDeleteError(e) === 'gone') void list.reload()
  } finally {
    busy.delete(report.id)
  }
}

async function changeVisibility(report: ReportSummary): Promise<void> {
  if (busy.has(report.id)) return
  const action = visibilityActionFor(report.visibility)
  if (!(await confirmVisibilityAction(action, report.name)) || disposed) return
  busy.add(report.id)
  publishRefused.value = null
  const outcome = await runVisibilityAction(action, report, () => !disposed)
  busy.delete(report.id)
  if (disposed) return
  if (outcome.kind === 'not-granted') publishRefused.value = report.name
  // At once, so that the row does not offer the old action with the old version until the list is there.
  if (outcome.kind === 'done') {
    list.items.value = list.items.value.map((r) => (r.id === report.id ? outcome.report : r))
  }
  if (outcome.kind === 'done' || outcome.kind === 'outdated') void list.reload()
}
</script>

<!-- el-table-column types `row` as a plain record, hence the `row as ReportSummary` casts below. -->
<template>
  <section class="report-list-view">
    <h2 class="report-list-view__title">
      报表
    </h2>
    <not-granted-notice
      v-if="publishRefused !== null"
      class="report-list-view__notice"
      data-test="publish-not-granted"
    >
      未能发布「{{ publishRefused }}」：发布需要有它用到的全部数据源的使用授权。
    </not-granted-notice>
    <resource-list
      :list="list"
      resource-name="报表"
      :can-create="canCreate"
      create-text="新建报表"
      @create="openCreate"
    >
      <template #actions>
        <el-button
          v-if="canCreate"
          type="primary"
          data-test="report-create"
          @click="openCreate"
        >
          新建报表
        </el-button>
      </template>
      <el-table-column
        prop="name"
        label="名称"
        sortable="custom"
        min-width="200"
      >
        <template #default="{ row }">
          <el-button
            link
            type="primary"
            data-test="open-view"
            @click="openView(row as ReportSummary)"
          >
            <span data-test="name">{{ row.name }}</span>
          </el-button>
        </template>
      </el-table-column>
      <el-table-column
        prop="visibility"
        label="状态"
        width="110"
      >
        <template #default="{ row }">
          <el-tag
            size="small"
            :type="reportVisibilityTagType((row as ReportSummary).visibility)"
            data-test="visibility"
          >
            {{ reportVisibilityLabel((row as ReportSummary).visibility) }}
          </el-tag>
        </template>
      </el-table-column>
      <el-table-column
        prop="description"
        label="说明"
        min-width="200"
        show-overflow-tooltip
      >
        <template #default="{ row }">
          <span data-test="description">{{ row.description || '—' }}</span>
        </template>
      </el-table-column>
      <el-table-column
        prop="ownerName"
        label="所有者"
        min-width="110"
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
        prop="createdAt"
        label="创建时间"
        sortable="custom"
        width="170"
      >
        <template #default="{ row }">
          {{ formatDateTime(row.createdAt) }}
        </template>
      </el-table-column>
      <el-table-column
        label="操作"
        width="260"
        fixed="right"
      >
        <template #default="{ row }">
          <div
            class="report-list-view__actions"
            :data-test="`actions-${row.id}`"
          >
            <el-button
              link
              type="primary"
              data-test="view"
              @click="openView(row as ReportSummary)"
            >
              查看
            </el-button>
            <el-button
              v-if="auth.can('report.edit', row as ReportSummary)"
              link
              type="primary"
              data-test="edit"
              @click="openEdit(row as ReportSummary)"
            >
              编辑
            </el-button>
            <el-button
              v-if="auth.can('report.publish', row as ReportSummary)"
              link
              type="primary"
              :disabled="busy.has(row.id)"
              :data-test="visibilityActionFor(row.visibility)"
              @click="changeVisibility(row as ReportSummary)"
            >
              {{ VISIBILITY_ACTION_LABELS[visibilityActionFor(row.visibility)] }}
            </el-button>
            <el-button
              v-if="auth.can('report.delete', row as ReportSummary)"
              link
              type="danger"
              :disabled="busy.has(row.id)"
              data-test="delete"
              @click="remove(row as ReportSummary)"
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
.report-list-view__title {
  margin: 0 0 16px;
  font-size: 20px;
}

.report-list-view__notice {
  margin-bottom: 12px;
}

.report-list-view__actions {
  display: flex;
  gap: 8px;
}
</style>
