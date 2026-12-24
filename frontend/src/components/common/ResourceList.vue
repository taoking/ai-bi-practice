<script setup lang="ts" generic="T extends object">
// The one list layout for users, datasources, datasets, charts and dashboards (US-70):
// search box, sortable table, pagination and the empty state. State lives in useList;
// columns come from the default slot as el-table-column (sortable="custom" + prop = sort field).
import { computed, ref, watch } from 'vue'
import { ElButton, ElEmpty, ElInput, ElLoading, ElPagination, ElTable, type TableInstance } from 'element-plus'
import { PAGE_SIZES, SEARCH_MAX_LENGTH, type ListSort, type UseList } from '../../composables/useList'

const props = withDefaults(
  defineProps<{
    list: UseList<T>
    /** e.g. "用户"; used in the empty-state texts. */
    resourceName: string
    searchPlaceholder?: string
    /** Show the "create" button in the empty state; pass `auth.can(...)`. */
    canCreate?: boolean
    /** Empty-state button text; default "去新建". */
    createText?: string
    /** Extra line under "还没有…"; not shown when a search or a filter found nothing. */
    emptyNote?: string
    /** The page has its own filters on (besides the search box): an empty list means "no match". */
    filtered?: boolean
    rowKey?: string
  }>(),
  { searchPlaceholder: '按名称搜索', canCreate: false, createText: '去新建', emptyNote: '', filtered: false, rowKey: 'id' },
)

const emit = defineEmits<{ create: [] }>()

defineSlots<{
  /** el-table-column elements. */
  default(): unknown
  /** Right side of the toolbar, e.g. the "新建" button. */
  actions?(): unknown
}>()

const vLoading = ElLoading.directive

// The refs inside `list` never change identity, so taking them out once keeps them reactive.
const { items, total, page, size, search, appliedSearch, loading, loaded } = props.list

const emptyText = computed(() =>
  appliedSearch.value
    ? `没有与「${appliedSearch.value}」匹配的${props.resourceName}`
    : props.filtered
      ? `没有符合筛选条件的${props.resourceName}`
      : `还没有${props.resourceName}`,
)

const defaultSort = computed(() => {
  const s = props.list.sort.value
  if (!s) return undefined
  return { prop: s.field, order: s.order === 'asc' ? ('ascending' as const) : ('descending' as const) }
})

interface SortChange {
  prop: string | null
  order: 'ascending' | 'descending' | null
}

const tableRef = ref<TableInstance>()

function sameSort(a: ListSort | undefined, b: ListSort | undefined): boolean {
  return a?.field === b?.field && a?.order === b?.order
}

function onSortChange({ prop, order }: SortChange): void {
  const next: ListSort | undefined =
    prop && order ? { field: prop, order: order === 'ascending' ? 'asc' : 'desc' } : undefined
  // Our own table.sort() below echoes the current sort back; that is not a user click.
  if (sameSort(next, props.list.sort.value)) return
  props.list.setSort(next)
}

// useList puts `sort` back when a request fails; move the header arrow back with it.
watch(props.list.sort, (s) => {
  const table = tableRef.value
  if (!table) return
  if (s) table.sort(s.field, s.order === 'asc' ? 'ascending' : 'descending')
  else table.clearSort()
})
</script>

<template>
  <section class="resource-list">
    <div class="resource-list__toolbar">
      <el-input
        v-model="search"
        class="resource-list__search"
        :placeholder="searchPlaceholder"
        :maxlength="SEARCH_MAX_LENGTH"
        clearable
        data-test="list-search"
        @clear="list.clearSearch()"
      />
      <div class="resource-list__actions">
        <slot name="actions" />
      </div>
    </div>

    <el-table
      ref="tableRef"
      v-loading="loading"
      :data="items"
      :row-key="rowKey"
      :default-sort="defaultSort"
      data-test="list-table"
      @sort-change="onSortChange"
    >
      <slot />
      <template #empty>
        <el-empty
          v-if="loaded"
          :description="emptyText"
          data-test="list-empty"
        >
          <p
            v-if="emptyNote && !appliedSearch && !filtered"
            class="resource-list__empty-note"
            data-test="list-empty-note"
          >
            {{ emptyNote }}
          </p>
          <el-button
            v-if="appliedSearch"
            data-test="list-clear-search"
            @click="list.clearSearch()"
          >
            清除搜索
          </el-button>
          <el-button
            v-else-if="canCreate"
            type="primary"
            data-test="list-empty-create"
            @click="emit('create')"
          >
            {{ createText }}
          </el-button>
        </el-empty>
        <span v-else />
      </template>
    </el-table>

    <el-pagination
      v-if="total > 0"
      class="resource-list__pagination"
      layout="total, sizes, prev, pager, next"
      :total="total"
      :current-page="page"
      :page-size="size"
      :page-sizes="[...PAGE_SIZES]"
      data-test="list-pagination"
      @update:current-page="list.setPage"
      @update:page-size="list.setSize"
    />
  </section>
</template>

<style scoped>
.resource-list__toolbar {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 12px;
  margin-bottom: 12px;
}

.resource-list__search {
  width: 280px;
}

.resource-list__empty-note {
  margin: 0 0 16px;
  font-size: 13px;
  line-height: 1.5;
  color: var(--el-text-color-secondary);
}

.resource-list__pagination {
  justify-content: flex-end;
  margin-top: 12px;
}
</style>
