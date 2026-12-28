<script setup lang="ts">
// Modal picker to add an existing chart (including other users' charts) to a dashboard (PRD US-62).
import { onBeforeUnmount, ref, shallowRef, watch } from 'vue'
import {
  ElButton,
  ElDialog,
  ElInput,
  ElLoading,
  ElPagination,
  ElTable,
  ElTableColumn,
  ElTag,
} from 'element-plus'
import { listCharts } from '../../api/endpoints/charts'
import { isAbortError } from '../../api/errors'
import type { ChartSummary, ChartType, Id } from '../../api/types'
import { chartTypes } from '../../charts/index'
import { normalizeSearch } from '../../composables/useList'
import { handleApiError } from '../../utils/handleError'

function chartTypeLabel(type: ChartType): string {
  return chartTypes.has(type) ? chartTypes.get(type).label : type
}

const PAGE_SIZE = 10
const SEARCH_DEBOUNCE_MS = 300
const vLoading = ElLoading.directive

const props = defineProps<{
  visible: boolean
  existingChartIds: ReadonlySet<Id>
}>()

const emit = defineEmits<{
  add: [chart: ChartSummary]
  close: []
}>()

const search = ref('')
const page = ref(1)
const total = ref(0)
const items = shallowRef<ChartSummary[]>([])
const loading = ref(false)
let controller: AbortController | null = null
let searchTimer: ReturnType<typeof setTimeout> | null = null

function cancelPending(): void {
  if (searchTimer !== null) {
    clearTimeout(searchTimer)
    searchTimer = null
  }
  controller?.abort()
  controller = null
}

onBeforeUnmount(() => cancelPending())

async function fetchCharts(): Promise<void> {
  controller?.abort()
  const c = new AbortController()
  controller = c
  loading.value = true
  try {
    const q = normalizeSearch(search.value)
    const res = await listCharts(
      { page: page.value, size: PAGE_SIZE, sort: 'updatedAt,desc', ...(q ? { q } : {}) },
      c.signal,
    )
    if (controller !== c) return
    items.value = res.items
    total.value = res.total
  } catch (e) {
    if (controller !== c || isAbortError(e)) return
    handleApiError(e)
  } finally {
    if (controller === c) loading.value = false
  }
}

watch(
  () => props.visible,
  (open) => {
    if (!open) {
      cancelPending()
      return
    }
    search.value = ''
    page.value = 1
    void fetchCharts()
  },
  { immediate: true },
)

function onSearchInput(val: string): void {
  search.value = val
  if (searchTimer !== null) clearTimeout(searchTimer)
  searchTimer = setTimeout(() => {
    searchTimer = null
    page.value = 1
    void fetchCharts()
  }, SEARCH_DEBOUNCE_MS)
}

function onPageChange(nextPage: number): void {
  page.value = nextPage
  void fetchCharts()
}
</script>

<template>
  <el-dialog
    :model-value="visible"
    title="添加已有图表"
    width="760px"
    destroy-on-close
    data-test="add-chart-dialog"
    @close="emit('close')"
  >
    <div class="add-chart-dialog">
      <div class="add-chart-dialog__toolbar">
        <el-input
          :model-value="search"
          clearable
          placeholder="按图表名称搜索"
          class="add-chart-dialog__search"
          data-test="add-chart-search"
          @update:model-value="onSearchInput"
        />
        <span class="add-chart-dialog__hint">可选用你有权查看的图表（含他人创建的图表），添加后放到最下方</span>
      </div>

      <el-table
        v-loading="loading"
        :data="items"
        empty-text="没有可添加的图表"
        data-test="add-chart-table"
      >
        <el-table-column
          prop="name"
          label="名称"
          min-width="200"
        >
          <template #default="{ row }">
            <div class="add-chart-dialog__name">
              <span>{{ row.name }}</span>
              <el-tag
                v-if="existingChartIds.has((row as ChartSummary).id)"
                size="small"
                type="info"
                data-test="already-added-tag"
              >
                已在仪表盘
              </el-tag>
            </div>
          </template>
        </el-table-column>
        <el-table-column
          label="类型"
          width="100"
        >
          <template #default="{ row }">
            <el-tag size="small">
              {{ chartTypeLabel((row as ChartSummary).chartType) }}
            </el-tag>
          </template>
        </el-table-column>
        <el-table-column
          prop="datasetName"
          label="数据集"
          min-width="130"
        />
        <el-table-column
          prop="ownerName"
          label="所有者"
          width="100"
        />
        <el-table-column
          label="操作"
          width="90"
          fixed="right"
        >
          <template #default="{ row }">
            <el-button
              link
              type="primary"
              :data-test="`add-chart-btn-${(row as ChartSummary).id}`"
              @click="emit('add', row as ChartSummary)"
            >
              {{ existingChartIds.has((row as ChartSummary).id) ? '已添加' : '添加' }}
            </el-button>
          </template>
        </el-table-column>
      </el-table>

      <div
        v-if="total > PAGE_SIZE"
        class="add-chart-dialog__pager"
      >
        <el-pagination
          :current-page="page"
          :page-size="PAGE_SIZE"
          :total="total"
          layout="total, prev, pager, next"
          background
          @current-change="onPageChange"
        />
      </div>
    </div>

    <template #footer>
      <el-button
        data-test="add-chart-close"
        @click="emit('close')"
      >
        关闭
      </el-button>
    </template>
  </el-dialog>
</template>

<style scoped>
.add-chart-dialog {
  display: flex;
  flex-direction: column;
  gap: 12px;
}

.add-chart-dialog__toolbar {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 12px;
}

.add-chart-dialog__search {
  width: 260px;
}

.add-chart-dialog__hint {
  font-size: 12px;
  color: var(--el-text-color-secondary);
}

.add-chart-dialog__name {
  display: flex;
  align-items: center;
  gap: 6px;
}

.add-chart-dialog__pager {
  display: flex;
  justify-content: flex-end;
}
</style>
