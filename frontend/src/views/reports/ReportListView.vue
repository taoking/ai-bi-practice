<script setup lang="ts">
// Report list page (PRD US-70, US-96, US-97; all roles, 架构 §3.2, §3.7):
// pagination, search, sorting (name, createdAt, updatedAt), who can see each report,
// create button (ADMIN/EDITOR), view link, and owner/ADMIN edit, visibility (publishing included) & delete actions.
import { computed, reactive, shallowRef } from 'vue'
import { useRouter } from 'vue-router'
import { ElButton, ElMessage, ElTableColumn, ElTag } from 'element-plus'
import { deleteReport, listReports } from '../../api/endpoints/reports'
import type { ApiError } from '../../api/errors'
import type { Id, ReportSummary } from '../../api/types'
import ResourceList from '../../components/common/ResourceList.vue'
import VisibilityDialog from '../../components/common/VisibilityDialog.vue'
import { useList } from '../../composables/useList'
import { maskNotVisible } from '../../report/renderError'
import { useAuthStore } from '../../stores/auth'
import { formatDateTime } from '../../utils/format'
import { handleApiError } from '../../utils/handleError'
import { applyVisibility, visibilityLabel, visibilityTagType, type VisibilityChange } from '../../utils/visibility'
import { confirmDeleteReport, explainReportDeleteError } from './reportLabels'

const router = useRouter()
const auth = useAuthStore()
const canCreate = computed(() => auth.can('report.create'))

const list = useList<ReportSummary>({
  fetch: (params, signal) => listReports(params, signal),
})

/** Rows with a request in flight (PRD §2.12). */
const busy = reactive(new Set<Id>())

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

const visibilityTarget = shallowRef<ReportSummary | null>(null)

/** The row changes at once, the reload brings the rest, such as the time of the change. */
function onVisibilitySaved(change: VisibilityChange): void {
  const id = visibilityTarget.value?.id
  visibilityTarget.value = null
  list.items.value = list.items.value.map((r) => (r.id === id ? applyVisibility(r, change) : r))
  void list.reload()
}

function onVisibilityRefused(e: ApiError): void {
  visibilityTarget.value = null
  handleApiError(maskNotVisible(e))
  void list.reload()
}
</script>

<!-- el-table-column types `row` as a plain record, hence the `row as ReportSummary` casts below. -->
<template>
  <section class="report-list-view">
    <h2 class="report-list-view__title">
      报表
    </h2>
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
        label="可见范围"
        width="110"
      >
        <template #default="{ row }">
          <el-tag
            size="small"
            :type="visibilityTagType((row as ReportSummary).visibility)"
            data-test="visibility"
          >
            {{ visibilityLabel(row as ReportSummary) }}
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
              v-if="auth.can('report.visibility', row as ReportSummary)"
              link
              type="primary"
              :disabled="busy.has(row.id)"
              data-test="set-visibility"
              @click="visibilityTarget = row as ReportSummary"
            >
              可见范围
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
    <visibility-dialog
      v-if="visibilityTarget"
      kind="REPORT"
      :resource="visibilityTarget"
      @close="visibilityTarget = null"
      @saved="onVisibilitySaved"
      @refused="onVisibilityRefused"
    />
  </section>
</template>

<style scoped>
.report-list-view__title {
  margin: 0 0 16px;
  font-size: 20px;
}

.report-list-view__actions {
  display: flex;
  gap: 8px;
}
</style>
