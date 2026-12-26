<script setup lang="ts">
// Interactive HTML-table designer grid for reports (架构 §3.7, CR-008 §4.2, #536).
// Pure presentation + interaction over `ReportTemplate` and `selection`:
// - Selection by click or arrow keys; inline double-click or top formula bar text editing;
// - Row/column insert & delete buttons bounded by contract limits (1..200 rows, 1..50 cols);
// - Error highlighting by `cellId` (`errorCellIds`) and optional `cellDisplayLabel` hook for #537.
// Never uses `v-html`: all text is rendered as plain text.
import { computed, nextTick, ref, watch } from 'vue'
import { ElButton, ElInput } from 'element-plus'
import type { ReportCell, ReportTemplate } from '../api/types'
import {
  cellLabel,
  cellTypeLabel,
  columnLabel,
  describeCellContent,
  MAX_COLUMNS,
  MAX_ROWS,
  MAX_TEXT_LENGTH,
  MIN_COLUMNS,
  MIN_ROWS,
  validateTextCellValue,
  type CellCoord,
} from './gridModel'
import { textPartsOf } from './textParts'

const props = withDefaults(
  defineProps<{
    template: ReportTemplate
    selection: CellCoord
    readonly?: boolean
    /** Cell IDs flagged by save/preview validation errors (highlighted in red). */
    errorCellIds?: ReadonlySet<string>
    /** Related conflict cell IDs from `problems[].relatedCellId` (secondary highlight). */
    relatedErrorCellIds?: ReadonlySet<string>
    /** Text cell IDs that sit inside an expansion block with no anchors (appear only once). */
    textOnceCellIds?: ReadonlySet<string>
    /** Optional formatter for cell display text (extension point for #537 field labels). */
    cellDisplayLabel?: (cell: ReportCell) => string
  }>(),
  {
    readonly: false,
    errorCellIds: undefined,
    relatedErrorCellIds: undefined,
    textOnceCellIds: undefined,
    cellDisplayLabel: undefined,
  },
)

const emit = defineEmits<{
  select: [coord: CellCoord]
  'edit-text': [coord: CellCoord, text: string]
  'clear-cell': [coord: CellCoord]
  'insert-row-above': [row: number]
  'insert-row-below': [row: number]
  'delete-row': [row: number]
  'insert-column-left': [column: number]
  'insert-column-right': [column: number]
  'delete-column': [column: number]
}>()

const rowIndices = computed(() => Array.from({ length: props.template.rowCount }, (_, i) => i + 1))
const colIndices = computed(() => Array.from({ length: props.template.columnCount }, (_, i) => i + 1))

const cellByPos = computed(() => {
  const map = new Map<string, ReportCell>()
  if (!Array.isArray(props.template?.cells)) return map
  for (const cell of props.template.cells) {
    if (!cell || typeof cell !== 'object') continue
    map.set(`${cell.row}:${cell.column}`, cell)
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
const selectedCoordLabel = computed(() => cellLabel(props.selection.row, props.selection.column))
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
const canClearCell = computed(() => !props.readonly && selectedCell.value !== undefined)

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

function cellParentBadge(cell: ReportCell | undefined): string | null {
  if (!cell || cell.leftParent?.mode !== 'CELL' || !cell.leftParent.cellId) return null
  const parent = cellById.value.get(cell.leftParent.cellId)
  return parent ? cellLabel(parent.row, parent.column) : '?'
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

function cellKindClass(cell: ReportCell | undefined): string | null {
  if (!cell) return null
  const type = cellContentType(cell)
  if (type === 'TEXT') return 'report-design-grid__cell--text'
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
  emit('select', { row, column })
}

function onGridKeydown(event: KeyboardEvent): void {
  if (inlineCoord.value) return
  const { row, column } = props.selection
  switch (event.key) {
    case 'ArrowUp':
      event.preventDefault()
      if (row > 1) selectCoord(row - 1, column)
      break
    case 'ArrowDown':
      event.preventDefault()
      if (row < props.template.rowCount) selectCoord(row + 1, column)
      break
    case 'ArrowLeft':
      event.preventDefault()
      if (column > 1) selectCoord(row, column - 1)
      break
    case 'ArrowRight':
      event.preventDefault()
      if (column < props.template.columnCount) selectCoord(row, column + 1)
      break
    case 'Enter':
      if (canEditSelectedAsText.value) {
        event.preventDefault()
        void startInlineEdit(row, column)
      }
      break
    case 'Delete':
    case 'Backspace':
      if (canClearCell.value) {
        event.preventDefault()
        emit('clear-cell', { row, column })
      }
      break
  }
}
</script>

<template>
  <div
    class="report-design-grid"
    :class="{ 'report-design-grid--readonly': readonly }"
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
          @click="emit('insert-row-above', selection.row)"
        >
          上方插入行
        </el-button>
        <el-button
          size="small"
          :disabled="!canInsertRow"
          data-test="insert-row-below"
          @click="emit('insert-row-below', selection.row)"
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
          @click="emit('insert-column-left', selection.column)"
        >
          左侧插入列
        </el-button>
        <el-button
          size="small"
          :disabled="!canInsertColumn"
          data-test="insert-col-right"
          @click="emit('insert-column-right', selection.column)"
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
          :disabled="!canClearCell"
          data-test="clear-cell"
          @click="emit('clear-cell', { row: selection.row, column: selection.column })"
        >
          清空单元格
        </el-button>
      </div>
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
        <span
          v-else
          class="report-design-grid__bound-summary"
          data-test="bound-cell-summary"
        >
          {{ displayCellText(selectedCell) }}
        </span>
      </div>
    </div>

    <div
      class="report-design-grid__scroll"
      tabindex="0"
      data-test="grid-table-container"
      @keydown="onGridKeydown"
    >
      <table
        class="report-design-grid__table"
        data-testid="report-design-table"
      >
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
              :class="{ 'report-design-grid__header--active': selection.column === col }"
              :data-col-header="columnLabel(col)"
              @click="selectCoord(selection.row, col)"
            >
              {{ columnLabel(col) }}
            </th>
          </tr>
        </thead>
        <tbody>
          <tr
            v-for="row in rowIndices"
            :key="row"
            :data-row-index="row"
          >
            <th
              scope="row"
              class="report-design-grid__row-header"
              :class="{ 'report-design-grid__header--active': selection.row === row }"
              :data-row-header="row"
              @click="selectCoord(row, selection.column)"
            >
              {{ row }}
            </th>
            <td
              v-for="col in colIndices"
              :key="col"
              class="report-design-grid__cell"
              :class="[
                cellKindClass(cellAt(row, col)),
                {
                  'report-design-grid__cell--selected': selection.row === row && selection.column === col,
                  'report-design-grid__cell--error': isErrorCell(cellAt(row, col)),
                  'report-design-grid__cell--related-error': isRelatedErrorCell(cellAt(row, col)),
                },
              ]"
              :data-row="row"
              :data-col="col"
              :data-coord="cellLabel(row, col)"
              :data-cell-id="cellAt(row, col)?.id"
              :data-cell-type="cellContentType(cellAt(row, col))"
              @click="selectCoord(row, col)"
              @dblclick="startInlineEdit(row, col)"
            >
              <input
                v-if="isInlineTarget(row, col)"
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
                  data-test="cell-text"
                >{{ displayCellText(cellAt(row, col)) }}</span>
                <span
                  v-if="cellParentBadge(cellAt(row, col))"
                  class="report-design-grid__parent-badge"
                  :title="`左父格：${cellParentBadge(cellAt(row, col))}`"
                  data-test="cell-parent-badge"
                >← {{ cellParentBadge(cellAt(row, col)) }}</span>
                <span
                  v-if="isTextOnceCell(cellAt(row, col))"
                  class="report-design-grid__once-badge"
                  title="该文字格没有固定格，在扩展块行内只会出现一次"
                  data-test="cell-once-badge"
                >仅1次</span>
              </div>
            </td>
          </tr>
        </tbody>
      </table>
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

.report-design-grid__dimensions {
  font-size: 12px;
  color: var(--el-text-color-secondary);
}

.report-design-grid__formula-bar {
  display: flex;
  align-items: center;
  gap: 8px;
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
  overflow: auto;
  max-height: 540px;
  border: 1px solid var(--el-border-color-light);
  border-radius: 4px;
  background: var(--el-bg-color);
  outline: none;
}

.report-design-grid__table {
  border-collapse: separate;
  border-spacing: 0;
  table-layout: fixed;
  width: max-content;
  min-width: 100%;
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
  border-right: 1px solid var(--el-border-color-lighter);
  border-bottom: 1px solid var(--el-border-color-lighter);
  cursor: pointer;
}

.report-design-grid__corner {
  position: sticky;
  top: 0;
  left: 0;
  z-index: 3;
  width: 44px;
  min-width: 44px;
  cursor: default;
}

.report-design-grid__col-header {
  position: sticky;
  top: 0;
  z-index: 2;
  width: 132px;
  min-width: 132px;
  height: 28px;
  text-align: center;
}

.report-design-grid__row-header {
  position: sticky;
  left: 0;
  z-index: 1;
  width: 44px;
  min-width: 44px;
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
  border-right: 1px solid var(--el-border-color-lighter);
  border-bottom: 1px solid var(--el-border-color-lighter);
  background: var(--el-bg-color);
  cursor: cell;
  vertical-align: middle;
}

.report-design-grid--readonly .report-design-grid__cell {
  cursor: default;
}

.report-design-grid__cell--bound {
  background: var(--el-color-primary-light-9);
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
