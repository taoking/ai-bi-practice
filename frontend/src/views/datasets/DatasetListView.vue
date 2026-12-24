<script setup lang="ts">
// Dataset list (PRD US-30, US-33, US-70; ADMIN and EDITOR, 架构 §3.2). "新建数据集" follows
// auth.can('dataset.create'); "新建 SQL 数据集" follows auth.can('dataset.sql') (ADMIN only);
// delete follows auth.can('dataset.delete', row): the owner or an ADMIN (AC-01).
// Field editing, SQL editing (ADMIN) and the preview are on the detail page.
import { computed, reactive } from 'vue'
import { useRouter } from 'vue-router'
import { ElButton, ElMessage, ElTableColumn } from 'element-plus'
import { deleteDataset, listDatasets } from '../../api/endpoints/datasets'
import type { DatasetSummary, Id } from '../../api/types'
import ResourceList from '../../components/common/ResourceList.vue'
import { useList } from '../../composables/useList'
import { useAuthStore } from '../../stores/auth'
import { GRANTED_ONLY_NOTICE } from '../../utils/datasourceAccess'
import { formatDateTime } from '../../utils/format'
import { confirmDelete, explainDeleteError, sourceLabel } from './datasetLabels'

const router = useRouter()
const auth = useAuthStore()
const canCreate = computed(() => auth.can('dataset.create'))
const canCreateSql = computed(() => auth.can('dataset.sql'))

/** The API leaves out datasets of datasources an EDITOR may not use; ADMIN sees everything (US-95). */
const emptyNote = computed(() => (auth.role === 'EDITOR' ? GRANTED_ONLY_NOTICE : ''))

const list = useList<DatasetSummary>({ fetch: (params, signal) => listDatasets(params, signal) })

/** Rows with a delete request in flight (PRD §2.12). */
const busy = reactive(new Set<Id>())

function openCreate(): void {
  void router.push('/datasets/new')
}

function openCreateSql(): void {
  void router.push('/datasets/new-sql')
}

function openDetail(ds: DatasetSummary): void {
  void router.push(`/datasets/${ds.id}`)
}

async function remove(ds: DatasetSummary): Promise<void> {
  if (busy.has(ds.id)) return
  if (!(await confirmDelete(ds.name))) return
  busy.add(ds.id)
  try {
    await deleteDataset(ds.id)
    ElMessage.success(`已删除「${ds.name}」`)
    void list.reload()
  } catch (e) {
    // 404: someone else deleted it already; the reload drops the row.
    if (explainDeleteError(ds.name, e) === 'gone') void list.reload()
  } finally {
    busy.delete(ds.id)
  }
}
</script>

<!-- el-table-column types `row` as a plain record, hence the `row as DatasetSummary` casts below. -->
<template>
  <section class="dataset-list-view">
    <h2 class="dataset-list-view__title">
      数据集
    </h2>
    <resource-list
      :list="list"
      resource-name="数据集"
      :can-create="canCreate"
      create-text="新建数据集"
      :empty-note="emptyNote"
      @create="openCreate"
    >
      <template #actions>
        <el-button
          v-if="canCreateSql"
          data-test="dataset-create-sql"
          @click="openCreateSql"
        >
          新建 SQL 数据集
        </el-button>
        <el-button
          v-if="canCreate"
          type="primary"
          data-test="dataset-create"
          @click="openCreate"
        >
          新建数据集
        </el-button>
      </template>

      <el-table-column
        prop="name"
        label="名称"
        sortable="custom"
        min-width="180"
      >
        <template #default="{ row }">
          <el-button
            link
            type="primary"
            data-test="open-detail"
            @click="openDetail(row as DatasetSummary)"
          >
            <span data-test="name">{{ row.name }}</span>
          </el-button>
        </template>
      </el-table-column>
      <el-table-column
        prop="datasourceName"
        label="数据源"
        min-width="150"
      />
      <el-table-column
        label="来源表"
        min-width="170"
      >
        <template #default="{ row }">
          <span data-test="source">{{ sourceLabel(row as DatasetSummary) }}</span>
        </template>
      </el-table-column>
      <el-table-column
        prop="fieldCount"
        label="字段数"
        width="90"
      />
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
        label="操作"
        width="90"
        fixed="right"
      >
        <template #default="{ row }">
          <div :data-test="`actions-${row.id}`">
            <el-button
              v-if="auth.can('dataset.delete', row as DatasetSummary)"
              link
              type="danger"
              :disabled="busy.has(row.id)"
              data-test="delete"
              @click="remove(row as DatasetSummary)"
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
.dataset-list-view__title {
  margin: 0 0 16px;
  font-size: 20px;
}
</style>
