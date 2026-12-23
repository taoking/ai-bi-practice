<script setup lang="ts">
// The view of a pivot table (US-53): merged headers, header rows and row headers that stay in place
// while scrolling, 20 / 50 / 100 rows per page (subtotals not counted) and the totals at the bottom
// of every page. Row headers are `th`, values `td`, all plain text. Nothing in it can be clicked to
// sort or to filter other charts (US-64). Emits `rendered` once the current data is in the DOM.
// Merged headers have the scope `row` / `col`, not `rowgroup` / `colgroup`: those would cover the
// rest of the whole tbody / colgroup, while the span already says which lines a header is for.
import { computed, nextTick, onMounted, ref, watch } from 'vue'
import { ElPagination } from 'element-plus'
import type { ResultColumn } from '../../api/types'
import type { PivotOutput } from '../../charts/index'
import { columnHeaders, lineCells, PAGE_SIZES, pageLines, TOTAL, valueColumnCount, type ValueCell } from './pivotLines'

const props = defineProps<{ output: PivotOutput }>()
const emit = defineEmits<{ rendered: [] }>()

const page = ref(1)
const size = ref(props.output.pageSize)
const scroller = ref<HTMLElement | null>(null)

const start = computed(() => (page.value - 1) * size.value)
const lines = computed(() => pageLines(props.output, start.value, start.value + size.value))
const headers = computed(() => columnHeaders(props.output))
const totalCells = computed(() => (props.output.columnTotals ? lineCells(props.output.columnTotals, props.output) : null))

const depth = computed(() => props.output.rowDimensions.length)
/** The measures under each column combination, then under the row totals. */
const measureHeaders = computed(() => {
  const groups = props.output.columns.length + (props.output.hasRowTotals ? 1 : 0)
  return Array.from({ length: groups }, () => props.output.measures).flat()
})
const columnCount = computed(() => measureHeaders.value.length)
/** Index of the first row total cell. */
const totalsFrom = computed(() => valueColumnCount(props.output))

/** Shown to the second, unlike with a time grain. */
const isDateTime = (column: ResultColumn): boolean => column.dataType === 'DATETIME' && !column.timeGrain
/** Wide enough for a date and time where a value or a header is one, else for a long amount. */
const columnWidth = computed(() =>
  [...props.output.measures, ...props.output.columnDimensions].some(isDateTime) ? 150 : 120,
)
/** The same, with "（续）" after it. */
const headerWidth = computed(() => (props.output.rowDimensions.some(isDateTime) ? 170 : 120))
const sizes = computed(() => ({
  '--pivot-depth': depth.value,
  '--pivot-header-rows': headers.value.length + 1,
  '--pivot-columns': columnCount.value,
  '--pivot-column-width': `${columnWidth.value}px`,
  '--pivot-header-max-width': `${headerWidth.value}px`,
}))

/** Called for every cell, tens of thousands in the largest table: `undefined` for most of them. */
function cellClass(cell: ValueCell, index: number): string | undefined {
  const muted = cell.state === 'empty' || cell.state === 'not-returned'
  if (index < totalsFrom.value) return muted ? 'pivot-table__muted' : undefined
  return muted ? 'pivot-table__total pivot-table__muted' : 'pivot-table__total'
}

function setPage(next: number): void {
  page.value = next
  if (scroller.value) scroller.value.scrollTop = 0
}

function setSize(next: number): void {
  size.value = next
  setPage(1)
}

// New data (or a new page size in the spec): back to the first page, before drawing it.
watch(
  () => props.output,
  (next, previous) => {
    if (next.pageSize !== previous.pageSize) size.value = next.pageSize
    setPage(1)
  },
)
watch(() => props.output, () => void signalRendered(), { flush: 'post' })
onMounted(() => void signalRendered())

async function signalRendered(): Promise<void> {
  await nextTick()
  emit('rendered')
}

/** Shows the whole text of a cell it does not fit in. One listener, not a tooltip for each cell. */
function onMouseOver(event: MouseEvent): void {
  const cell = event.target instanceof Element ? event.target.closest('th, td') : null
  if (!(cell instanceof HTMLElement)) return
  const label = cell.querySelector('.pivot-table__name') ?? cell.querySelector('span') ?? cell
  if (label.scrollWidth > label.clientWidth) cell.title = cell.textContent.trim()
  else cell.removeAttribute('title')
}
</script>

<template>
  <div
    class="pivot-table"
    data-testid="pivot-table"
  >
    <div
      ref="scroller"
      class="pivot-table__scroller"
      role="region"
      aria-label="透视表"
      tabindex="0"
      data-testid="pivot-scroller"
    >
      <table
        :style="sizes"
        @mouseover="onMouseOver"
      >
        <colgroup>
          <col
            v-for="i in depth"
            :key="`h${i}`"
            class="pivot-table__header-column"
          >
          <col :span="columnCount">
        </colgroup>
        <thead>
          <tr
            v-for="(cells, level) in headers"
            :key="level"
          >
            <th
              scope="row"
              class="pivot-table__corner pivot-table__corner--dimension"
              :colspan="depth"
            >
              <span>{{ output.columnDimensions[level].label }}</span>
            </th>
            <th
              v-for="(cell, i) in cells"
              :key="i"
              scope="col"
              :colspan="cell.colspan"
              data-testid="pivot-column"
            >
              <span>{{ cell.text }}</span>
            </th>
            <th
              v-if="level === 0 && output.hasRowTotals"
              scope="col"
              :colspan="output.measures.length"
              :rowspan="headers.length"
              class="pivot-table__total"
              data-testid="pivot-column"
            >
              <span>{{ TOTAL }}</span>
            </th>
          </tr>
          <tr>
            <th
              v-for="(dimension, i) in output.rowDimensions"
              :key="dimension.key"
              scope="col"
              class="pivot-table__corner"
              :style="{ '--pivot-level': i }"
              data-testid="pivot-dimension"
            >
              <span>{{ dimension.label }}</span>
            </th>
            <th
              v-for="(measure, i) in measureHeaders"
              :key="i"
              scope="col"
              class="pivot-table__measure"
              :class="{ 'pivot-table__total': i >= totalsFrom }"
              data-testid="pivot-measure"
            >
              <span>{{ measure.label }}</span>
            </th>
          </tr>
        </thead>
        <tbody>
          <tr
            v-for="(line, n) in lines"
            :key="n"
            :class="{ 'pivot-table__subtotal': line.kind === 'subtotal' }"
            :data-testid="`pivot-${line.kind}`"
          >
            <th
              v-for="(cell, i) in line.headers"
              :key="i"
              scope="row"
              :colspan="cell.colspan"
              :rowspan="cell.rowspan"
              :style="{ '--pivot-level': line.kind === 'subtotal' ? depth - cell.colspan : depth - line.headers.length + i }"
            >
              <span>
                <span class="pivot-table__name">{{ cell.text }}</span>
                <span
                  v-if="cell.suffix"
                  class="pivot-table__suffix"
                >{{ cell.suffix }}</span>
              </span>
            </th>
            <td
              v-for="(cell, i) in line.cells"
              :key="i"
              :class="cellClass(cell, i)"
            >
              {{ cell.text }}
            </td>
          </tr>
        </tbody>
        <tfoot v-if="totalCells">
          <tr data-testid="pivot-total">
            <th
              scope="row"
              :colspan="depth"
            >
              <span>{{ TOTAL }}</span>
            </th>
            <td
              v-for="(cell, i) in totalCells"
              :key="i"
              :class="cellClass(cell, i)"
            >
              {{ cell.text }}
            </td>
          </tr>
        </tfoot>
      </table>
    </div>
    <el-pagination
      class="pivot-table__pagination"
      layout="total, sizes, prev, pager, next"
      size="small"
      :total="output.rows.length"
      :current-page="page"
      :page-size="size"
      :page-sizes="[...PAGE_SIZES]"
      data-testid="table-pagination"
      @update:current-page="setPage"
      @update:page-size="setSize"
    />
  </div>
</template>

<style scoped>
.pivot-table {
  display: flex;
  flex-direction: column;
  height: 100%;
  min-height: 0;
  container: pivot-table / size;
}

.pivot-table__scroller {
  flex: 0 1 auto;
  min-height: 0;
  overflow: auto;
  border: 1px solid var(--el-border-color-lighter);
  container-type: inline-size;
}

/* Fixed layout: the browser need not measure every cell, and the row headers have a known width to
   stay in place by. In a narrow card they take at most 60% of the width together. */
table {
  --pivot-row-height: 28px;
  --pivot-header-width: min(var(--pivot-header-max-width), 60cqw / var(--pivot-depth));

  width: 100%;
  min-width: calc(var(--pivot-header-width) * var(--pivot-depth) + var(--pivot-column-width) * var(--pivot-columns));
  font-size: 12px;
  color: var(--el-text-color-regular);
  table-layout: fixed;
  /* `collapse` would leave the borders behind when a header stays in place. */
  border-spacing: 0;
  border-collapse: separate;
}

.pivot-table__header-column {
  width: var(--pivot-header-width);
}

th,
td {
  box-sizing: border-box;
  height: var(--pivot-row-height);
  padding: 0 8px;
  white-space: nowrap;
  background-color: var(--el-bg-color);
  border-right: 1px solid var(--el-border-color-lighter);
  border-bottom: 1px solid var(--el-border-color-lighter);
}

td {
  overflow: hidden;
  text-align: right;
  text-overflow: ellipsis;
}

th {
  font-weight: 500;
  text-align: left;
}

/* The text scrolls within a merged header, so the name of a large group stays in sight. */
th > span {
  position: sticky;
  left: calc(var(--pivot-header-width) * var(--pivot-depth) + 8px);
  display: inline-block;
  max-width: 100%;
  overflow: hidden;
  text-overflow: ellipsis;
  vertical-align: middle;
}

thead,
tfoot {
  position: sticky;
  z-index: 2;
}

thead {
  top: 0;
}

tfoot {
  bottom: 0;
}

thead th,
tfoot th,
tfoot td {
  font-weight: 600;
  background-color: var(--el-fill-color-light);
}

tfoot th,
tfoot td {
  border-top: 1px solid var(--el-border-color);
}

tbody th,
tfoot th,
.pivot-table__corner {
  position: sticky;
  left: calc(var(--pivot-header-width) * var(--pivot-level, 0));
  z-index: 1;
}

tbody th {
  vertical-align: top;
}

tbody th > span {
  top: calc(var(--pivot-row-height) * var(--pivot-header-rows));
  left: auto;
  display: inline-flex;
  line-height: calc(var(--pivot-row-height) - 1px);
}

.pivot-table__name {
  min-width: 0;
  overflow: hidden;
  text-overflow: ellipsis;
}

/* `pre` keeps the space before "小计". */
.pivot-table__suffix {
  flex: none;
  white-space: pre;
}

.pivot-table__corner > span,
tfoot th > span {
  left: auto;
}

.pivot-table__corner--dimension {
  text-align: right;
}

.pivot-table__measure {
  text-align: right;
}

.pivot-table__subtotal > * {
  font-weight: 600;
  background-color: var(--el-fill-color-lighter);
}

.pivot-table__total {
  font-weight: 600;
}

tbody tr:hover > td {
  background-color: var(--el-fill-color);
}

.pivot-table__muted {
  color: var(--el-text-color-placeholder);
}

.pivot-table__pagination {
  flex: none;
  justify-content: flex-end;
  margin-top: 8px;
}

/* The pagination wraps when it is wider than the table. Not in a dashboard card two or three rows
   high: more lines of pagination would leave little or no room for the rows. */
@container pivot-table (min-height: 300px) {
  .pivot-table__pagination,
  .pivot-table__pagination :deep(.el-pager) {
    flex-wrap: wrap;
    row-gap: 4px;
    justify-content: flex-end;
  }
}

/* A dashboard card two rows high: up to three header rows and the totals would leave no room for
   the data between them, so they scroll with it (the row headers still stay in place). A card three
   rows high is above this. */
@container pivot-table (max-height: 230px) {
  table {
    --pivot-row-height: 22px;
  }

  thead,
  tfoot {
    position: static;
  }

  tbody th > span {
    top: 0;
  }
}
</style>
