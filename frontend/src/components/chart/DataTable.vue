<script setup lang="ts">
// Table view of a chart (US-42): pages the fetched rows (20 / 50 / 100 per page).
// Header click sorting has two modes (US-42):
// - `client` (default, view page & dashboards): sorts the fetched rows in place; shows the
//   fetched-row hint when truncated.
// - `server` (chart editor): emits `sort-change` with the spec `Sort` key (or `null` to clear)
//   so the editor updates the spec and re-queries; does not re-sort client-side or show the
//   client-sort hint.
// UNKNOWN columns have no header sort (#19): their cells show "[不支持的类型]".
// With `interaction` (US-64) the clickable cells act as buttons, by mouse (the whole cell) and by
// keyboard (Tab, then Enter or Space), and emit `point-click`.
// Emits `rendered` once the current data is in the DOM (US-47 `data-render-state`).
import { computed, nextTick, onMounted, ref, watch } from 'vue'
import { ElPagination, ElTable, ElTableColumn, type TableInstance } from 'element-plus'
import type { CellValue, ResultColumn, Sort, SortDirection } from '../../api/types'
import type { ChartPoint } from '../../charts/index'
import { formatCell } from '../../utils/format'
import type { ChartInteraction } from './interaction'
import { columnToSort, findSortColumn, sortRows } from './tableSort'

const PAGE_SIZES = [20, 50, 100]

const props = withDefaults(
  defineProps<{
    /** `label` is the header text. */
    columns: ResultColumn[]
    rows: CellValue[][]
    /** Rows per page at first. */
    pageSize: number
    /** The result was cut at the row limit (US-25): client-side sorting covers only the fetched rows. */
    truncated: boolean
    /** `client` (default, view/dashboard) vs `server` (editor updates spec and re-queries). */
    sortMode?: 'client' | 'server'
    /** Current primary spec sort (only used in `server` mode to reflect the header arrow). */
    activeSort?: Sort | null
    interaction?: ChartInteraction | null
  }>(),
  { sortMode: 'client', activeSort: null, interaction: null },
)

const emit = defineEmits<{
  rendered: []
  /** Emitted in `server` mode when the user clicks a sortable header (`null` clears sort). */
  'sort-change': [sort: Sort | null]
  'point-click': [point: ChartPoint]
}>()

const tableRef = ref<TableInstance | null>(null)
let syncingSort = false

const page = ref(1)
const size = ref(props.pageSize)
/**
 * Whether a column header can be clicked to sort: UNKNOWN columns never (US-42, R19), and in
 * `server` mode only columns that `columnToSort` can map back to a spec `Sort` key.
 */
function canSort(column: ResultColumn): boolean {
  if (props.sortMode === 'server') return columnToSort(column, 'ASC') !== null
  return column.dataType !== 'UNKNOWN'
}

/**
 * The el-table column's key. A column that turns UNKNOWN (or back) gets a new el-table column, so
 * el-table drops its arrow with the old one, as when a column is dropped (see `sort` below).
 */
function columnKey(column: ResultColumn): string {
  return canSort(column) ? column.key : `${column.key}:unsortable`
}

/**
 * The header sort, by column key (like el-table's own sort state): new data with reordered
 * columns keeps sorting the same column. When that column is gone the sort is cleared, not just
 * paused: el-table drops its arrow with the column, so a sort that came back with the column
 * would reorder the rows under a header with no arrow (PR #112 review). Same when the column comes
 * back as UNKNOWN, which has no sort.
 */
const sort = ref<{ key: string; direction: SortDirection } | null>(null)

watch(
  () => props.columns,
  (columns) => {
    const s = sort.value
    if (s && !columns.some((c) => c.key === s.key && canSort(c))) sort.value = null
  },
)

/** Index of the sorted column in the current data; -1 when unsorted. */
const sortIndex = computed(() => {
  const s = sort.value
  return s ? props.columns.findIndex((c) => c.key === s.key) : -1
})

const sortedRows = computed(() => {
  if (props.sortMode === 'server') return props.rows
  const s = sort.value
  const index = sortIndex.value
  return s && index >= 0 ? sortRows(props.rows, index, s.direction, props.columns[index].dataType) : props.rows
})

/** Key of a record's row index in `props.rows`; a symbol, so no column key can clash with it. */
const ROW_INDEX = Symbol('row index')
type TableRecord = Record<string, CellValue> & { [ROW_INDEX]?: number }

const rowIndexes = computed(() => new Map(props.rows.map((row, i) => [row, i])))

/** The rows of the current page, as el-table records keyed by column key. */
const pageRows = computed(() =>
  sortedRows.value
    .slice((page.value - 1) * size.value, page.value * size.value)
    .map(
      (row): TableRecord => ({
        ...Object.fromEntries(props.columns.map((c, i) => [c.key, row[i] ?? null])),
        [ROW_INDEX]: rowIndexes.value.get(row),
      }),
    ),
)

interface SortChange {
  prop: string | null
  order: 'ascending' | 'descending' | null
}

function onSortChange({ prop, order }: SortChange): void {
  if (syncingSort) return
  if (props.sortMode === 'server') {
    const column = prop ? props.columns.find((c) => c.key === prop && canSort(c)) : undefined
    if (prop && order && !column) return
    const next = column && order ? columnToSort(column, order === 'ascending' ? 'ASC' : 'DESC') : null
    emit('sort-change', next)
    return
  }
  const sortable = props.columns.some((c) => c.key === prop && canSort(c))
  sort.value = prop && order && sortable ? { key: prop, direction: order === 'ascending' ? 'ASC' : 'DESC' } : null
  page.value = 1
}

async function syncServerSort(): Promise<void> {
  if (props.sortMode !== 'server') return
  await nextTick()
  if (!tableRef.value) return
  const col = findSortColumn(props.columns, props.activeSort)
  syncingSort = true
  try {
    if (col && props.activeSort) {
      tableRef.value.sort(col.key, props.activeSort.direction === 'ASC' ? 'ascending' : 'descending')
    } else {
      tableRef.value.clearSort()
    }
  } finally {
    syncingSort = false
  }
}

watch(
  () => [props.sortMode, props.activeSort, props.columns],
  () => void syncServerSort(),
  { flush: 'post' },
)

function onSizeChange(next: number): void {
  size.value = next
  page.value = 1
}

watch(
  () => props.pageSize,
  (next) => onSizeChange(next),
)

// New data (a new query): back to the first page; the header sort stays.
watch(
  () => [props.columns, props.rows],
  () => {
    page.value = 1
    void signalRendered()
  },
  { flush: 'post' },
)
onMounted(() => {
  void syncServerSort()
  void signalRendered()
})

async function signalRendered(): Promise<void> {
  // el-table copies `data` into its own store and renders the body on the next tick.
  await nextTick()
  emit('rendered')
}

function cell(row: TableRecord, column: ResultColumn): string {
  return formatCell(row[column.key] ?? null, column)
}

/** The point of a cell, if it can be clicked. */
function clickablePoint(row: TableRecord, columnKey: string): ChartPoint | null {
  const index = row[ROW_INDEX]
  if (!props.interaction || index === undefined) return null
  const point: ChartPoint = { kind: 'cell', row: index, columnKey }
  return props.interaction.isClickable(point) ? point : null
}

function cellClass({ row, column }: { row: TableRecord; column: { property: string } }): string {
  const point = clickablePoint(row, column.property)
  if (!point) return ''
  return props.interaction?.isSelected?.(point) ? 'data-table__cell--clickable data-table__cell--selected' : 'data-table__cell--clickable'
}

/** Makes the text of a clickable cell a button for the keyboard and screen readers. */
function buttonAttrs(row: TableRecord, columnKey: string): Record<string, unknown> {
  const point = clickablePoint(row, columnKey)
  if (!point) return {}
  // Blank text has no width to show the focus on, and gives the button no name.
  const value = row[columnKey]
  const blank = typeof value === 'string' && value.trim() === ''
  return {
    ...(blank ? { class: 'data-table__blank', 'aria-label': value === '' ? '空字符串' : '空白字符' } : {}),
    role: 'button',
    tabindex: 0,
    'aria-pressed': props.interaction?.isSelected?.(point) ?? false,
    onKeydown: (event: KeyboardEvent) => {
      if (event.key !== 'Enter' && event.key !== ' ') return
      event.preventDefault() // Space would scroll the table.
      if (!event.repeat) emit('point-click', point)
    },
  }
}

function onCellClick(row: TableRecord, column: { property: string }): void {
  // The end of dragging over the text to copy it, not a click.
  if (window.getSelection()?.type === 'Range') return
  const point = clickablePoint(row, column.property)
  if (point) emit('point-click', point)
}
</script>

<template>
  <div
    class="data-table"
    data-testid="data-table"
  >
    <div
      v-if="sortMode === 'client' && truncated && sortIndex >= 0"
      class="data-table__sort-hint"
      data-testid="sort-hint"
    >
      排序只针对已取回的 {{ rows.length }} 行
    </div>
    <el-table
      ref="tableRef"
      class="data-table__table"
      :data="pageRows"
      height="100%"
      border
      stripe
      size="small"
      :cell-class-name="interaction ? cellClass : undefined"
      @sort-change="onSortChange"
      @cell-click="onCellClick"
    >
      <el-table-column
        v-for="column in columns"
        :key="columnKey(column)"
        :prop="column.key"
        :label="column.label"
        :align="column.kind === 'MEASURE' ? 'right' : 'left'"
        min-width="100"
        :sortable="canSort(column) ? 'custom' : false"
        show-overflow-tooltip
      >
        <template #default="{ row }">
          <span
            :class="{ 'data-table__null': row[column.key] === null || column.dataType === 'UNKNOWN' }"
            v-bind="buttonAttrs(row, column.key)"
          >{{ cell(row, column) }}</span>
        </template>
      </el-table-column>
    </el-table>
    <el-pagination
      class="data-table__pagination"
      layout="total, sizes, prev, pager, next"
      size="small"
      :total="rows.length"
      :current-page="page"
      :page-size="size"
      :page-sizes="PAGE_SIZES"
      data-testid="table-pagination"
      @update:current-page="page = $event"
      @update:page-size="onSizeChange"
    />
  </div>
</template>

<style scoped>
.data-table {
  display: flex;
  flex-direction: column;
  height: 100%;
  min-height: 0;
  container: data-table / size;
}

.data-table__table {
  flex: 1;
  min-height: 0;
}

.data-table__sort-hint {
  margin-bottom: 4px;
  font-size: 12px;
  color: var(--el-text-color-secondary);
}

.data-table__null {
  color: var(--el-text-color-placeholder);
}

.data-table__blank {
  display: block;
  box-sizing: border-box;
  height: 1.4em;
  border: 1px dashed var(--el-border-color);
}

.data-table__table :deep(.data-table__cell--clickable) {
  cursor: pointer;
}

/* Over the stripe and row hover backgrounds, which el-table sets with more specific selectors. */
.data-table__table :deep(td.data-table__cell--selected.data-table__cell--selected) {
  font-weight: 600;
  background-color: var(--el-color-primary-light-8) !important;
}

.data-table__pagination {
  margin-top: 8px;
  justify-content: flex-end;
}

/* The pagination wraps when it is wider than the table. Not in a dashboard card two or three rows
   high: more lines of pagination would leave little or no room for the rows. */
@container data-table (min-height: 300px) {
  .data-table__pagination,
  .data-table__pagination :deep(.el-pager) {
    flex-wrap: wrap;
    row-gap: 4px;
    justify-content: flex-end;
  }
}
</style>
