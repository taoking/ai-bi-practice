<script setup lang="ts">
// Dashboard list page (PRD US-60, US-70, AC-01; all roles, 架构 §3.2):
// pagination, search, sorting (name, createdAt, updatedAt), create dialog → `/dashboards/:id?mode=edit`.
// - "新建仪表盘" follows auth.can('dashboard.create') (ADMIN / EDITOR; hidden for VIEWER).
// - "编辑" / "删除" follow auth.can('dashboard.edit' / 'dashboard.delete', row): owner or ADMIN.
import { computed, reactive, ref } from 'vue'
import { useRouter } from 'vue-router'
import { ElButton, ElMessage, ElTableColumn } from 'element-plus'
import { deleteDashboard, listDashboards } from '../../api/endpoints/dashboards'
import type { Dashboard, DashboardSummary, Id } from '../../api/types'
import ResourceList from '../../components/common/ResourceList.vue'
import { useList } from '../../composables/useList'
import { useAuthStore } from '../../stores/auth'
import { formatDateTime } from '../../utils/format'
import DashboardCreateDialog from './DashboardCreateDialog.vue'
import { confirmDeleteDashboard, explainDashboardDeleteError } from './dashboardLabels'

const router = useRouter()
const auth = useAuthStore()
const canCreate = computed(() => auth.can('dashboard.create'))

const list = useList<DashboardSummary>({ fetch: (params, signal) => listDashboards(params, signal) })

const createOpen = ref(false)
/** Rows with a delete request in flight (PRD §2.12). */
const busy = reactive(new Set<Id>())

function openCreate(): void {
  if (!canCreate.value) return
  createOpen.value = true
}

function onCreated(dashboard: Dashboard): void {
  createOpen.value = false
  ElMessage.success(`已创建仪表盘「${dashboard.name}」`)
  void router.push({ path: `/dashboards/${dashboard.id}`, query: { mode: 'edit' } })
}

function openView(dashboard: DashboardSummary): void {
  void router.push(`/dashboards/${dashboard.id}`)
}

function openEdit(dashboard: DashboardSummary): void {
  void router.push({ path: `/dashboards/${dashboard.id}`, query: { mode: 'edit' } })
}

async function remove(dashboard: DashboardSummary): Promise<void> {
  if (busy.has(dashboard.id)) return
  if (!(await confirmDeleteDashboard(dashboard.name))) return
  busy.add(dashboard.id)
  try {
    await deleteDashboard(dashboard.id)
    ElMessage.success(`已删除「${dashboard.name}」`)
    void list.reload()
  } catch (e) {
    if (explainDashboardDeleteError(e) === 'gone') void list.reload()
  } finally {
    busy.delete(dashboard.id)
  }
}
</script>

<!-- el-table-column types `row` as a plain record, hence the `row as DashboardSummary` casts below. -->
<template>
  <section class="dashboard-list-view">
    <h2 class="dashboard-list-view__title">
      仪表盘
    </h2>
    <resource-list
      :list="list"
      resource-name="仪表盘"
      :can-create="canCreate"
      create-text="新建仪表盘"
      @create="openCreate"
    >
      <template #actions>
        <el-button
          v-if="canCreate"
          type="primary"
          data-test="dashboard-create"
          @click="openCreate"
        >
          新建仪表盘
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
            @click="openView(row as DashboardSummary)"
          >
            <span data-test="name">{{ row.name }}</span>
          </el-button>
        </template>
      </el-table-column>
      <el-table-column
        prop="description"
        label="描述"
        min-width="200"
        show-overflow-tooltip
      >
        <template #default="{ row }">
          <span data-test="description">{{ row.description || '—' }}</span>
        </template>
      </el-table-column>
      <el-table-column
        prop="chartCount"
        label="图表数"
        width="90"
      >
        <template #default="{ row }">
          <span data-test="chart-count">{{ row.chartCount }}</span>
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
        width="160"
        fixed="right"
      >
        <template #default="{ row }">
          <div
            class="dashboard-list-view__actions"
            :data-test="`actions-${row.id}`"
          >
            <el-button
              link
              type="primary"
              data-test="view"
              @click="openView(row as DashboardSummary)"
            >
              查看
            </el-button>
            <el-button
              v-if="auth.can('dashboard.edit', row as DashboardSummary)"
              link
              type="primary"
              data-test="edit"
              @click="openEdit(row as DashboardSummary)"
            >
              编辑
            </el-button>
            <el-button
              v-if="auth.can('dashboard.delete', row as DashboardSummary)"
              link
              type="danger"
              :disabled="busy.has(row.id)"
              data-test="delete"
              @click="remove(row as DashboardSummary)"
            >
              删除
            </el-button>
          </div>
        </template>
      </el-table-column>
    </resource-list>

    <dashboard-create-dialog
      :visible="createOpen"
      @created="onCreated"
      @close="createOpen = false"
    />
  </section>
</template>

<style scoped>
.dashboard-list-view__title {
  margin: 0 0 16px;
  font-size: 20px;
}

.dashboard-list-view__actions {
  display: flex;
  gap: 8px;
}
</style>
