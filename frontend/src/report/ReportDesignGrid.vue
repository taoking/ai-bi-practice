<script setup lang="ts">
// Interactive HTML-table designer grid for reports (架构 §3.7, CR-008 §4.2, #536).
// Pure presentation + interaction over `ReportTemplate` and `selection`:
// - Selection by click or arrow keys, a range by dragging, Shift+click or Shift+arrow keys;
//   inline double-click or top formula bar text editing;
// - Merging, splitting and clearing the selected cells, column widths (#567); a merged cell is one <td> at its top left corner;
// - Row/column insert & delete buttons bounded by contract limits (1..200 rows, 1..50 cols);
// - Lines from the parents of the selected cell to it (`parentAnalysis`, #592);
// - While a formula is being edited (`picking`, #593), clicking a cell picks it instead of selecting it; the input itself
//   comes in through the slot `formula`, in the place of the summary;
// - Error highlighting by `cellId` (`errorCellIds`) and optional `cellDisplayLabel` hook for #537.
// Never uses `v-html`: all text is rendered as plain text.
import { computed, nextTick, onBeforeUnmount, onMounted, ref, shallowRef, watch } from 'vue'
import { ElButton, ElInput, ElInputNumber } from 'element-plus'
import type { ReportCell, ReportTemplate } from '../api/types'
import {
  cellTypeLabel,
  cellLabel,
  columnLabel,
  declaredParent,
  describeCellContent,
  MAX_COLUMNS,
  MAX_ROWS,
  MAX_TEXT_LENGTH,
  MIN_COLUMNS,
  MIN_ROWS,
  validateTextCellValue,
  type CellCoord,
  type ParentAxis,
} from './gridModel'
import { anchorCoord, canClear, canMerge, canSplit, rangeLabel, selectedRange, type GridRange } from './mergeOps'
import { reportCellAlign } from './format'
import { MAX_COLUMN_WIDTH, MIN_COLUMN_WIDTH } from './styleLimits'
import { columnWidthsOf, numberFormatPattern } from './styleOps'
import { cellStyles } from './cellCss'
import { designGridRows, type DesignGridSlot } from './designGrid'
import { parentEdges } from './parentLines'
import type { TemplateParentAnalysis } from './parents'
import ReportParentLines from './ReportParentLines.vue'
import { sourceNameOf } from './templateOps'
import { textPartsOf } from './textParts'

const props = withDefaults(
  defineProps<{
    template: ReportTemplate
    selection: CellCoord
    /** The other corner of a selected range; `null` when only `selection` is selected. */
    rangeEnd?: CellCoord | null
    readonly?: boolean
    /** Cell IDs flagged by save/preview validation errors (highlighted in red). */
    errorCellIds?: ReadonlySet<string>
    /** Related conflict cell IDs from `problems[].relatedCellId` (secondary highlight). */
    relatedErrorCellIds?: ReadonlySet<string>
    /** Text cell IDs that sit inside an expansion block without repeating with it. */
    textOnceCellIds?: ReadonlySet<string>
    /** Cells whose conditional formats do not fit them any more. */
    misfitCellIds?: ReadonlySet<string>
    /** Draws the lines from the parents of the selected cell to it. */
    parentAnalysis?: TemplateParentAnalysis
    /** Clicking a cell inserts it into the formula being edited: the selection stays, and so does the focus. */
    picking?: boolean
    /** Optional formatter for cell display text (extension point for #537 field labels). */
    cellDisplayLabel?: (cell: ReportCell) => string
  }>(),
  {
    rangeEnd: null,
    readonly: false,
    errorCellIds: undefined,
    relatedErrorCellIds: undefined,
    textOnceCellIds: undefined,
    misfitCellIds: undefined,
    parentAnalysis: undefined,
    picking: false,
    cellDisplayLabel: undefined,
  },
)

const emit = defineEmits<{
  select: [coord: CellCoord]
  /** Selects from `selection` to here. */
  'extend-selection': [coord: CellCoord]
  'merge-cells': [range: GridRange]
  'split-cells': [range: GridRange]
  /** For the columns from `first` to `last`; `null` for the default width. */
  'set-column-width': [first: number, last: number, width: number | null]
  pick: [coord: CellCoord]
  /** Of the selected cell. */
  'edit-formula': []
  'cancel-formula': []
  'copy-cells': [data: DataTransfer]
  'paste-cells': [data: DataTransfer]
  'edit-text': [coord: CellCoord, text: string]
  'clear-cells': [range: GridRange]
  'insert-row-above': [row: number]
  'insert-row-below': [row: number]
  'delete-row': [row: number]
  'insert-column-left': [column: number]
  'insert-column-right': [column: number]
  'delete-column': [column: number]
}>()

const gridRows = computed(() => designGridRows(props.template))
const colIndices = computed(() => Array.from({ length: props.template.columnCount }, (_, i) => i + 1))

const styles = computed(() => cellStyles(gridRows.value.map((row) => row.slots), (slot) => slot.cell?.style))

const cellByPos = computed(() => {
  const map = new Map<string, ReportCell>()
  for (const row of gridRows.value) {
    for (const { cell } of row.slots) {
      if (cell) map.set(`${cell.row}:${cell.column}`, cell)
    }
  }
  return map
})

const cellById = computed(() => {
  const map = new Map<string, ReportCell>()
  if (!Array.isArray(props.template?.cells)) return map
  for (const cell of props.template.cells) {
    if (!cell || typeof cell !== 'object' || typeof cell.id !== 'string') continue
    map.set(cell.id, cell)
  }
  return map
})

function cellAt(row: number, column: number): ReportCell | undefined {
  return cellByPos.value.get(`${row}:${column}`)
}

function cellContentType(cell: ReportCell | undefined): string | undefined {
  if (!cell || !cell.content || typeof cell.content !== 'object') return undefined
  const type = (cell.content as { type?: unknown }).type
  return typeof type === 'string' ? type : undefined
}

function cellTextValue(cell: ReportCell | undefined): string {
  if (cellContentType(cell) !== 'TEXT') return ''
  const text = (cell!.content as { text?: unknown }).text
  return typeof text === 'string' ? text : ''
}

const selectedCell = computed(() => cellAt(props.selection.row, props.selection.column))
const tableRef = ref<HTMLElement | null>(null)
const scrollRef = ref<HTMLElement | null>(null)
const selectedEdges = computed(() =>
  props.parentAnalysis ? parentEdges(selectedCell.value, props.parentAnalysis) : [],
)
/**
 * A range being dragged. Only selected once the button is released: until then nothing else on the page may change
 * its height, or the grid would move away under the pointer.
 */
const drag = shallowRef<{ from: CellCoord; to: CellCoord } | null>(null)
const range = computed(() => {
  const { from, to } = drag.value ?? { from: props.selection, to: props.rangeEnd ?? props.selection }
  return selectedRange(props.template, from, to)
})
const selectedCoordLabel = computed(() => rangeLabel(range.value))
const selectedTypeText = computed(() => (selectedCell.value ? cellTypeLabel(selectedCell.value.content) : '空白'))
/** Cells with `parts` are edited in the cell panel only: plain text would drop their parameters. */
function isPlainTextOrEmpty(cell: ReportCell | undefined): boolean {
  return !cell || (cellContentType(cell) === 'TEXT' && textPartsOf(cell.content).length === 0)
}

const canEditSelectedAsText = computed(() => !props.readonly && isPlainTextOrEmpty(selectedCell.value))

const canInsertRow = computed(() => !props.readonly && props.template.rowCount < MAX_ROWS)
const canDeleteRow = computed(() => !props.readonly && props.template.rowCount > MIN_ROWS)
const canInsertColumn = computed(() => !props.readonly && props.template.columnCount < MAX_COLUMNS)
const canDeleteColumn = computed(() => !props.readonly && props.template.columnCount > MIN_COLUMNS)
const canClearRange = computed(() => !props.readonly && canClear(props.template, range.value))
const canMergeRange = computed(() => !props.readonly && canMerge(props.template, range.value))
const canSplitRange = computed(() => !props.readonly && canSplit(props.template, range.value))
const showsRange = computed(() => canMerge(props.template, range.value))

// ---- Column widths ----

const ROW_HEADER_WIDTH = 44
/** For the summaries of bound cells; the result has a narrower default (`tableGrid.ts`). */
const DEFAULT_DESIGN_COLUMN_WIDTH = 132

const configuredWidths = computed(() => columnWidthsOf(props.template))
const shownWidths = computed(() =>
  colIndices.value.map((column) => configuredWidths.value.get(column) ?? DEFAULT_DESIGN_COLUMN_WIDTH),
)
const tableWidth = computed(() => shownWidths.value.reduce((sum, width) => sum + width, ROW_HEADER_WIDTH))
const widthColumnsText = computed(() => {
  const { left, right } = range.value
  return left === right ? `${columnLabel(left)} 列宽` : `${columnLabel(left)}～${columnLabel(right)} 列宽`
})
/** Of all selected columns; `undefined` when it is the default one or they differ. */
const selectedWidth = computed(() => {
  const { left, right } = range.value
  const width = configuredWidths.value.get(left)
  for (let column = left + 1; column <= right; column++) {
    if (configuredWidths.value.get(column) !== width) return undefined
  }
  return width
})
const widthsDiffer = computed(() => {
  if (selectedWidth.value !== undefined) return false
  const { left, right } = range.value
  return colIndices.value.some((c) => c >= left && c <= right && configuredWidths.value.has(c))
})

function onWidthChange(width: number | null | undefined): void {
  if (props.readonly) return
  emit('set-column-width', range.value.left, range.value.right, width ?? null)
}

// ---- Top text edit bar & inline editor state ----

const barText = ref('')
const barValidationError = computed(() => validateTextCellValue(barText.value))
const inlineCoord = ref<CellCoord | null>(null)
const inlineText = ref('')
const inlineInputRef = ref<HTMLInputElement | null>(null)
let inlineCancelled = false

function setInlineInputRef(el: unknown): void {
  inlineInputRef.value = el instanceof HTMLInputElement ? el : null
}

function syncBarText(): void {
  barText.value = cellTextValue(selectedCell.value)
}

watch(
  () => [props.selection.row, props.selection.column, selectedCell.value],
  () => {
    syncBarText()
    if (
      inlineCoord.value &&
      (inlineCoord.value.row !== props.selection.row || inlineCoord.value.column !== props.selection.column)
    ) {
      inlineCoord.value = null
    }
  },
  { immediate: true },
)

watch(
  () => props.readonly,
  (isReadonly) => {
    if (isReadonly) inlineCoord.value = null
  },
)

function onBarInput(value: string): void {
  barText.value = value
  if (!canEditSelectedAsText.value) return
  if (validateTextCellValue(value) !== null) return
  emit('edit-text', { row: props.selection.row, column: props.selection.column }, value)
  // Re-sync after parent applies (or rejects, e.g. MAX_CELLS limit) the edit so stale text is not left in the bar.
  void nextTick(syncBarText)
}

// ---- Inline cell text editor ----

function isInlineTarget(row: number, column: number): boolean {
  return inlineCoord.value?.row === row && inlineCoord.value?.column === column
}

async function startInlineEdit(row: number, column: number): Promise<void> {
  if (props.readonly) return
  const cell = cellAt(row, column)
  if (props.picking) return
  if (cellContentType(cell) === 'FORMULA') {
    emit('select', { row, column })
    emit('edit-formula')
    return
  }
  if (!isPlainTextOrEmpty(cell)) return
  emit('select', { row, column })
  inlineCancelled = false
  inlineText.value = cellTextValue(cell)
  inlineCoord.value = { row, column }
  await nextTick()
  const el = inlineInputRef.value
  if (el) {
    el.focus()
    el.select()
  }
}

function commitInlineEdit(): void {
  const target = inlineCoord.value
  if (!target) return
  const wasCancelled = inlineCancelled
  inlineCoord.value = null
  if (wasCancelled || props.readonly) return
  if (validateTextCellValue(inlineText.value) !== null) return
  const current = cellAt(target.row, target.column)
  const prev = cellTextValue(current)
  if (inlineText.value !== prev) {
    emit('edit-text', target, inlineText.value)
  }
}

function cancelInlineEdit(): void {
  inlineCancelled = true
  inlineCoord.value = null
}

// ---- Cell formatting helpers ----

function displayCellText(cell: ReportCell | undefined): string {
  if (!cell) return ''
  return props.cellDisplayLabel ? props.cellDisplayLabel(cell) : describeCellContent(cell, props.template)
}

function fullCellText(cell: ReportCell | undefined): string {
  const source = cell && sourceNameOf(props.template, cell)
  return `${displayCellText(cell)}${source ? `（${source}）` : ''}`
}

const PARENT_ARROWS: Readonly<Record<ParentAxis, string>> = { left: '←', up: '↑' }

function cellParentBadge(cell: ReportCell | undefined, axis: ParentAxis): string | null {
  const declared = cell && declaredParent(cell, axis)
  if (declared?.mode !== 'CELL' || !declared.cellId) return null
  const parent = cellById.value.get(declared.cellId)
  return `${PARENT_ARROWS[axis]} ${parent ? cellLabel(parent.row, parent.column) : '?'}`
}

function isSelected({ row, column }: DesignGridSlot): boolean {
  const active = drag.value?.from ?? props.selection
  return active.row === row && active.column === column
}

function isInRange({ row, column }: DesignGridSlot): boolean {
  if (!showsRange.value) return false
  const { top, left, bottom, right } = range.value
  return row >= top && row <= bottom && column >= left && column <= right
}

function textAlignOf(cell: ReportCell | undefined): 'left' | 'center' | 'right' | undefined {
  const align = cell?.style?.align
  return align ? reportCellAlign(undefined, align) : undefined
}

function isErrorCell(cell: ReportCell | undefined): boolean {
  return Boolean(cell && props.errorCellIds?.has(cell.id))
}

function isRelatedErrorCell(cell: ReportCell | undefined): boolean {
  return Boolean(cell && !isErrorCell(cell) && props.relatedErrorCellIds?.has(cell.id))
}

function isTextOnceCell(cell: ReportCell | undefined): boolean {
  return Boolean(cell && props.textOnceCellIds?.has(cell.id))
}

/** That there are some, not which one is met: only the backend knows. */
function conditionBadge(cell: ReportCell): { text: string; title: string; misfit: boolean } | null {
  const count = Array.isArray(cell.conditions) ? cell.conditions.length : 0
  if (count === 0) return null
  if (props.misfitCellIds?.has(cell.id)) {
    return { text: `条件 ${count}!`, title: '条件格式不适用于现在的内容，请修改或删掉', misfit: true }
  }
  return { text: `条件 ${count}`, title: `有 ${count} 条条件格式，效果请看预览`, misfit: false }
}

function cellKindClass(cell: ReportCell | undefined): string | null {
  if (!cell) return null
  const type = cellContentType(cell)
  if (type === 'TEXT') return 'report-design-grid__cell--text'
  if (type === 'FORMULA') return 'report-design-grid__cell--formula'
  if (type === 'GROUP' || type === 'DETAIL' || type === 'VALUE' || type === 'AGGREGATE') {
    return 'report-design-grid__cell--bound'
  }
  return 'report-design-grid__cell--unknown'
}

// ---- Selection & keyboard navigation ----

function selectCoord(row: number, column: number): void {
  if (inlineCoord.value && (row !== inlineCoord.value.row || column !== inlineCoord.value.column)) {
    commitInlineEdit()
  }
  emit('select', anchorCoord(props.template, { row, column }))
}

/** A cell alone in its row or column where there is one: the title over all columns is not in the way. */
function selectHeader(kind: 'row' | 'column', index: number): void {
  if (props.picking) return
  const { rowCount, columnCount } = props.template
  const current = kind === 'row' ? props.selection.column : props.selection.row
  const count = kind === 'row' ? columnCount : rowCount
  for (const other of [current, ...Array.from({ length: count }, (_, i) => i + 1)]) {
    const coord = kind === 'row' ? { row: index, column: other } : { row: other, column: index }
    const { top, left, bottom, right } = selectedRange(props.template, coord)
    if (kind === 'row' ? top === bottom : left === right) {
      selectCoord(coord.row, coord.column)
      return
    }
  }
  selectCoord(kind === 'row' ? index : current, kind === 'row' ? current : index)
}

function extendTo(row: number, column: number): void {
  if (inlineCoord.value) commitInlineEdit()
  emit('extend-selection', { row, column })
}

/** Where the button went down; it is a drag once it reaches another cell. */
let dragStart: CellCoord | null = null

/** Anywhere in the table, the headers too: the focus stays in the formula. */
function onTableMousedown(event: MouseEvent): void {
  if (props.picking) event.preventDefault()
}

function onCellMousedown(event: MouseEvent, { row, column }: DesignGridSlot): void {
  if (props.picking) return
  dragStart = event.button === 0 && !event.shiftKey ? { row, column } : null
}

function onCellMouseenter(event: MouseEvent, { row, column }: DesignGridSlot): void {
  if (!dragStart || inlineCoord.value) return
  if ((event.buttons & 1) === 0) {
    endDrag()
    return
  }
  drag.value = { from: dragStart, to: { row, column } }
}

function endDrag(): void {
  const done = drag.value
  dragStart = null
  drag.value = null
  if (!done) return
  emit('select', done.from)
  emit('extend-selection', done.to)
}

// Also when it is released outside the grid.
onMounted(() => window.addEventListener('mouseup', endDrag))
onBeforeUnmount(() => window.removeEventListener('mouseup', endDrag))

function onCellClick(event: MouseEvent, { row, column }: DesignGridSlot): void {
  if (props.picking) {
    if (event.detail < 2) emit('pick', { row, column }) // once for a double click
    return
  }
  if (event.shiftKey) extendTo(row, column)
  else selectCoord(row, column)
}

const ARROWS: Readonly<Record<string, readonly [rows: number, columns: number]>> = {
  ArrowUp: [-1, 0],
  ArrowDown: [1, 0],
  ArrowLeft: [0, -1],
  ArrowRight: [0, 1],
}

function onArrow([rows, columns]: readonly [number, number], extend: boolean): void {
  const { rowCount, columnCount } = props.template
  let from = props.selection
  if (extend) {
    from = props.rangeEnd ?? props.selection
  } else {
    // From the far side of a merged cell, not into what it covers.
    const cell = selectedRange(props.template, props.selection)
    from = { row: rows > 0 ? cell.bottom : cell.top, column: columns > 0 ? cell.right : cell.left }
  }
  const row = from.row + rows
  const column = from.column + columns
  if (row < 1 || row > rowCount || column < 1 || column > columnCount) return
  if (extend) extendTo(row, column)
  else selectCoord(row, column)
}

function onClipboard(event: ClipboardEvent): void {
  if (event.target !== scrollRef.value || props.picking || props.readonly || inlineCoord.value || !event.clipboardData) return
  event.preventDefault()
  if (event.type === 'copy') emit('copy-cells', event.clipboardData)
  else emit('paste-cells', event.clipboardData)
}

function onGridKeydown(event: KeyboardEvent): void {
  if (inlineCoord.value) return
  if (props.picking) {
    // The focus is here after scrolling with the mouse. The keys are meant for the formula, not for its cell; the
    // arrow keys go on scrolling.
    if (event.key === 'Escape' && !event.isComposing) {
      event.preventDefault()
      emit('cancel-formula')
    } else if (event.key === 'Enter') {
      event.preventDefault()
      emit('edit-formula')
    }
    return
  }
  const { row, column } = props.selection
  const arrow = ARROWS[event.key]
  if (arrow) {
    event.preventDefault()
    onArrow(arrow, event.shiftKey)
    return
  }
  switch (event.key) {
    case 'Enter':
      if (canEditSelectedAsText.value) {
        event.preventDefault()
        void startInlineEdit(row, column)
      } else if (!props.readonly && cellContentType(selectedCell.value) === 'FORMULA') {
        event.preventDefault()
        emit('edit-formula')
      }
      break
    case 'Delete':
    case 'Backspace':
      if (canClearRange.value) {
        event.preventDefault()
        emit('clear-cells', range.value)
      }
      break
  }
}

defineExpose({
  focus: () => scrollRef.value?.focus({ preventScroll: true }),
  /** Whether it is the scrolling area of the grid, or something in it. */
  hasInTable: (target: EventTarget | null) => target instanceof Node && Boolean(scrollRef.value?.contains(target)),
})
</script>

<template>
  <div
    class="report-design-grid"
    :class="{ 'report-design-grid--readonly': readonly, 'report-design-grid--picking': picking }"
    data-test="report-design-grid"
  >
    <div
      class="report-design-grid__toolbar"
      data-test="grid-toolbar"
    >
      <div class="report-design-grid__tool-group">
        <el-button
          size="small"
          :disabled="!canInsertRow"
          data-test="insert-row-above"
          @click="emit('insert-row-above', range.top)"
        >
          上方插入行
        </el-button>
        <el-button
          size="small"
          :disabled="!canInsertRow"
          data-test="insert-row-below"
          @click="emit('insert-row-below', range.bottom)"
        >
          下方插入行
        </el-button>
        <el-button
          size="small"
          :disabled="!canDeleteRow"
          data-test="delete-row"
          @click="emit('delete-row', selection.row)"
        >
          删除当前行
        </el-button>
      </div>
      <div class="report-design-grid__tool-group">
        <el-button
          size="small"
          :disabled="!canInsertColumn"
          data-test="insert-col-left"
          @click="emit('insert-column-left', range.left)"
        >
          左侧插入列
        </el-button>
        <el-button
          size="small"
          :disabled="!canInsertColumn"
          data-test="insert-col-right"
          @click="emit('insert-column-right', range.right)"
        >
          右侧插入列
        </el-button>
        <el-button
          size="small"
          :disabled="!canDeleteColumn"
          data-test="delete-col"
          @click="emit('delete-column', selection.column)"
        >
          删除当前列
        </el-button>
      </div>
      <div class="report-design-grid__tool-group">
        <el-button
          size="small"
          :disabled="!canClearRange"
          data-test="clear-cell"
          @click="emit('clear-cells', range)"
        >
          清空单元格
        </el-button>
        <el-button
          size="small"
          :disabled="!canMergeRange"
          title="拖动、按住 Shift 点击或按 Shift+方向键选中多个格子后合并"
          data-test="merge-cells"
          @click="emit('merge-cells', range)"
        >
          合并单元格
        </el-button>
        <el-button
          size="small"
          :disabled="!canSplitRange"
          data-test="split-cells"
          @click="emit('split-cells', range)"
        >
          拆分单元格
        </el-button>
      </div>
      <label
        class="report-design-grid__tool-group report-design-grid__width"
        :title="`${MIN_COLUMN_WIDTH}～${MAX_COLUMN_WIDTH} 像素，清空为默认宽度`"
      >
        <span data-test="column-width-label">{{ widthColumnsText }}</span>
        <el-input-number
          :model-value="selectedWidth"
          class="report-design-grid__width-input"
          size="small"
          :min="MIN_COLUMN_WIDTH"
          :max="MAX_COLUMN_WIDTH"
          :precision="0"
          :controls="false"
          :disabled="readonly"
          :placeholder="widthsDiffer ? '不同' : '默认'"
          aria-label="列宽（像素）"
          data-test="column-width-input"
          @change="onWidthChange"
        />
      </label>
      <span class="report-design-grid__spacer" />
      <span
        class="report-design-grid__dimensions"
        data-test="grid-dimensions"
      >
        {{ template.rowCount }} 行 × {{ template.columnCount }} 列
      </span>
    </div>

    <div
      class="report-design-grid__formula-bar"
      data-test="grid-formula-bar"
    >
      <span
        class="report-design-grid__coord-badge"
        data-test="selected-coord"
      >
        {{ selectedCoordLabel }}
      </span>
      <span
        class="report-design-grid__type-badge"
        data-test="selected-type"
      >
        {{ selectedTypeText }}
      </span>
      <div class="report-design-grid__bar-input-wrap">
        <template v-if="isPlainTextOrEmpty(selectedCell)">
          <el-input
            :model-value="barText"
            size="small"
            :maxlength="MAX_TEXT_LENGTH"
            :disabled="readonly"
            placeholder="输入文字内容（留空将清除文字格；也可双击格子直接编辑）"
            aria-label="单元格文字内容"
            data-test="text-editor-input"
            @update:model-value="onBarInput"
          />
          <span
            v-if="barValidationError"
            class="report-design-grid__bar-error"
            data-test="text-editor-error"
          >
            {{ barValidationError }}
          </span>
        </template>
        <slot
          v-else
          :name="cellContentType(selectedCell) === 'FORMULA' ? 'formula' : 'summary'"
        >
          <span
            class="report-design-grid__bound-summary"
            data-test="bound-cell-summary"
          >
            {{ fullCellText(selectedCell) }}
          </span>
        </slot>
      </div>
    </div>

    <div
      ref="scrollRef"
      class="report-design-grid__scroll"
      tabindex="0"
      data-test="grid-table-container"
      @keydown="onGridKeydown"
      @copy="onClipboard"
      @paste="onClipboard"
    >
      <table
        ref="tableRef"
        class="report-design-grid__table"
        :style="{ width: `${tableWidth}px` }"
        data-testid="report-design-table"
        @mousedown="onTableMousedown"
      >
        <colgroup>
          <col :style="{ width: `${ROW_HEADER_WIDTH}px` }">
          <col
            v-for="(width, i) in shownWidths"
            :key="i"
            :style="{ width: `${width}px` }"
          >
        </colgroup>
        <thead>
          <tr>
            <th
              class="report-design-grid__corner"
              scope="col"
            />
            <th
              v-for="col in colIndices"
              :key="col"
              scope="col"
              class="report-design-grid__col-header"
              :class="{ 'report-design-grid__header--active': col >= range.left && col <= range.right }"
              :data-col-header="columnLabel(col)"
              @click="selectHeader('column', col)"
            >
              {{ columnLabel(col) }}
            </th>
          </tr>
        </thead>
        <tbody>
          <tr
            v-for="{ row, slots } in gridRows"
            :key="row"
            :data-row-index="row"
          >
            <th
              scope="row"
              class="report-design-grid__row-header"
              :class="{ 'report-design-grid__header--active': row >= range.top && row <= range.bottom }"
              :data-row-header="row"
              @click="selectHeader('row', row)"
            >
              {{ row }}
            </th>
            <td
              v-for="slot in slots"
              :key="slot.column"
              class="report-design-grid__cell"
              :class="[
                cellKindClass(slot.cell),
                {
                  'report-design-grid__cell--selected': isSelected(slot),
                  'report-design-grid__cell--in-range': isInRange(slot),
                  'report-design-grid__cell--error': isErrorCell(slot.cell),
                  'report-design-grid__cell--related-error': isRelatedErrorCell(slot.cell),
                },
              ]"
              :style="styles.get(slot)"
              :rowspan="slot.rowSpan > 1 ? slot.rowSpan : undefined"
              :colspan="slot.columnSpan > 1 ? slot.columnSpan : undefined"
              :data-row="row"
              :data-col="slot.column"
              :data-coord="cellLabel(row, slot.column)"
              :data-cell-id="slot.cell?.id"
              :data-cell-type="cellContentType(slot.cell)"
              @mousedown="onCellMousedown($event, slot)"
              @mouseenter="onCellMouseenter($event, slot)"
              @click="onCellClick($event, slot)"
              @dblclick="startInlineEdit(row, slot.column)"
            >
              <input
                v-if="isInlineTarget(row, slot.column)"
                :ref="setInlineInputRef"
                v-model="inlineText"
                type="text"
                class="report-design-grid__inline-input"
                :maxlength="MAX_TEXT_LENGTH"
                aria-label="编辑单元格文字"
                data-test="inline-text-input"
                @keydown.stop.enter.prevent="commitInlineEdit"
                @keydown.stop.esc.prevent="cancelInlineEdit"
                @blur="commitInlineEdit"
              >
              <div
                v-else
                class="report-design-grid__cell-inner"
              >
                <span
                  class="report-design-grid__cell-text"
                  :style="{ textAlign: textAlignOf(slot.cell) }"
                  :title="isPlainTextOrEmpty(slot.cell) ? undefined : fullCellText(slot.cell)"
                  data-test="cell-text"
                >{{ displayCellText(slot.cell) }}</span>
                <template v-if="slot.cell">
                  <span
                    v-if="sourceNameOf(template, slot.cell)"
                    class="report-design-grid__source-badge"
                    :title="`数据来源：${sourceNameOf(template, slot.cell)}`"
                    data-test="cell-source-badge"
                  >{{ sourceNameOf(template, slot.cell) }}</span>
                  <span
                    v-if="numberFormatPattern(slot.cell.style?.numberFormat)"
                    class="report-design-grid__format-badge"
                    :title="`数字格式：${numberFormatPattern(slot.cell.style?.numberFormat)}`"
                    data-test="cell-format-badge"
                  >{{ numberFormatPattern(slot.cell.style?.numberFormat).replace('#,##0', '0') }}</span>
                  <span
                    v-if="conditionBadge(slot.cell)"
                    class="report-design-grid__condition-badge"
                    :class="{ 'report-design-grid__condition-badge--misfit': conditionBadge(slot.cell)!.misfit }"
                    :title="conditionBadge(slot.cell)!.title"
                    data-test="cell-condition-badge"
                  >{{ conditionBadge(slot.cell)!.text }}</span>
                  <span
                    v-if="cellParentBadge(slot.cell, 'left')"
                    class="report-design-grid__parent-badge"
                    title="指定的左父格"
                    data-test="cell-parent-badge"
                  >{{ cellParentBadge(slot.cell, 'left') }}</span>
                  <span
                    v-if="cellParentBadge(slot.cell, 'up')"
                    class="report-design-grid__parent-badge"
                    title="指定的上父格"
                    data-test="cell-up-parent-badge"
                  >{{ cellParentBadge(slot.cell, 'up') }}</span>
                  <span
                    v-if="isTextOnceCell(slot.cell)"
                    class="report-design-grid__once-badge"
                    title="该文字格在扩展块里，但不随它重复，只会出现一次"
                    data-test="cell-once-badge"
                  >仅1次</span>
                </template>
              </div>
            </td>
          </tr>
        </tbody>
      </table>
      <report-parent-lines
        :table="tableRef"
        :template="template"
        :edges="selectedEdges"
      />
    </div>
  </div>
</template>

<style scoped>
.report-design-grid {
  display: flex;
  flex-direction: column;
  gap: 8px;
  min-width: 0;
}

.report-design-grid__toolbar {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 8px 12px;
  padding: 8px 10px;
  border: 1px solid var(--el-border-color-lighter);
  border-radius: 4px;
  background: var(--el-fill-color-blank);
}

.report-design-grid__tool-group {
  display: inline-flex;
  align-items: center;
  gap: 4px;
}

.report-design-grid__spacer {
  flex: 1;
}

.report-design-grid__width {
  font-size: 12px;
  color: var(--el-text-color-secondary);
}

.report-design-grid__width > span {
  min-width: 72px;
  text-align: right;
}

.report-design-grid__width-input {
  width: 72px;
}

.report-design-grid__dimensions {
  font-size: 12px;
  color: var(--el-text-color-secondary);
}

.report-design-grid__formula-bar {
  display: flex;
  align-items: center;
  gap: 8px;
  box-sizing: border-box;
  min-height: 42px;
  padding: 6px 10px;
  border: 1px solid var(--el-border-color-lighter);
  border-radius: 4px;
  background: var(--el-bg-color);
}

.report-design-grid__coord-badge {
  display: inline-flex;
  align-items: center;
  justify-content: center;
  min-width: 44px;
  padding: 2px 6px;
  border-radius: 3px;
  background: var(--el-fill-color-light);
  font-family: ui-monospace, SFMono-Regular, Menlo, Monaco, Consolas, monospace;
  font-size: 12px;
  font-weight: 600;
  color: var(--el-text-color-primary);
}

.report-design-grid__type-badge {
  flex: none;
  font-size: 12px;
  color: var(--el-text-color-secondary);
}

.report-design-grid__bar-input-wrap {
  display: flex;
  flex: 1;
  flex-direction: column;
  min-width: 0;
}

.report-design-grid__bar-error {
  margin-top: 2px;
  font-size: 12px;
  color: var(--el-color-danger);
}

.report-design-grid__bound-summary {
  font-size: 13px;
  color: var(--el-text-color-regular);
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.report-design-grid__scroll {
  position: relative;
  overflow: auto;
  max-height: 540px;
  border: 1px solid var(--el-border-color-light);
  border-radius: 4px;
  background: var(--el-bg-color);
  outline: none;
}

.report-design-grid__table {
  border-collapse: collapse;
  border-spacing: 0;
  table-layout: fixed;
  font-size: 13px;
  color: var(--el-text-color-primary);
}

.report-design-grid__corner,
.report-design-grid__col-header,
.report-design-grid__row-header {
  background: var(--el-fill-color-light);
  color: var(--el-text-color-secondary);
  font-weight: 500;
  font-size: 12px;
  user-select: none;
  border: 1px solid var(--el-border-color-lighter);
  border-bottom: none;
  border-right: none;
  cursor: pointer;
}

.report-design-grid__corner {
  position: sticky;
  top: 0;
  left: 0;
  z-index: 3;
  cursor: default;
}

.report-design-grid__col-header {
  position: sticky;
  top: 0;
  z-index: 2;
  height: 28px;
  text-align: center;
}

.report-design-grid__row-header {
  position: sticky;
  left: 0;
  z-index: 1;
  height: 34px;
  text-align: center;
}

.report-design-grid__header--active {
  background: var(--el-color-primary-light-9);
  color: var(--el-color-primary);
  font-weight: 600;
}

.report-design-grid__cell {
  position: relative;
  height: 34px;
  padding: 0;
  border: 1px solid var(--el-border-color-lighter);
  background: var(--el-bg-color);
  cursor: cell;
  user-select: none;
  vertical-align: middle;
}

.report-design-grid--readonly .report-design-grid__cell {
  cursor: default;
}

.report-design-grid--picking .report-design-grid__cell {
  cursor: crosshair;
}

.report-design-grid__cell--formula {
  background: var(--el-color-success-light-9);
}

.report-design-grid__cell--bound {
  background: var(--el-color-primary-light-9);
}

.report-design-grid__cell--in-range {
  box-shadow: inset 0 0 0 1px var(--el-color-primary-light-3);
  background: var(--el-color-primary-light-8);
}

.report-design-grid__cell--unknown {
  background: var(--el-fill-color);
  color: var(--el-text-color-secondary);
}

.report-design-grid__cell--error {
  background: var(--el-color-danger-light-9);
  box-shadow: inset 0 0 0 2px var(--el-color-danger);
}

.report-design-grid__cell--related-error {
  background: var(--el-color-warning-light-9);
  box-shadow: inset 0 0 0 2px var(--el-color-warning);
}

.report-design-grid__cell--selected {
  box-shadow: inset 0 0 0 2px var(--el-color-primary);
}

.report-design-grid__cell--selected.report-design-grid__cell--error {
  box-shadow: inset 0 0 0 2px var(--el-color-danger);
}

.report-design-grid__cell--selected.report-design-grid__cell--related-error {
  box-shadow: inset 0 0 0 2px var(--el-color-warning);
}

.report-design-grid__cell-inner {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 4px;
  height: 100%;
  padding: 0 6px;
  overflow: hidden;
}

.report-design-grid__cell-text {
  flex: 1;
  min-width: 0;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.report-design-grid__parent-badge {
  flex: none;
  padding: 0 4px;
  border-radius: 3px;
  background: var(--el-color-warning-light-9);
  color: var(--el-color-warning-dark-2);
  font-size: 11px;
  line-height: 18px;
}

.report-design-grid__format-badge {
  flex: none;
  padding: 0 4px;
  border-radius: 3px;
  background: var(--el-color-success-light-9);
  color: var(--el-color-success-dark-2);
  font-size: 10px;
  line-height: 16px;
}

.report-design-grid__condition-badge {
  flex: none;
  padding: 0 4px;
  border-radius: 3px;
  background: var(--el-color-primary-light-8);
  color: var(--el-color-primary-dark-2);
  font-size: 10px;
  font-weight: normal;
  line-height: 16px;
}

.report-design-grid__condition-badge--misfit {
  background: var(--el-color-danger-light-8);
  color: var(--el-color-danger);
}

.report-design-grid__source-badge {
  flex: none;
  max-width: 48px;
  padding: 0 4px;
  overflow: hidden;
  border-radius: 3px;
  background: var(--el-fill-color-dark);
  color: var(--el-text-color-regular);
  font-size: 11px;
  line-height: 16px;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.report-design-grid__once-badge {
  flex: none;
  padding: 0 4px;
  border-radius: 3px;
  background: var(--el-color-info-light-8);
  color: var(--el-text-color-secondary);
  font-size: 10px;
  line-height: 16px;
}

.report-design-grid__inline-input {
  width: 100%;
  height: 100%;
  padding: 0 6px;
  box-sizing: border-box;
  border: none;
  outline: none;
  background: var(--el-bg-color);
  color: var(--el-text-color-primary);
  font: inherit;
}
</style>
