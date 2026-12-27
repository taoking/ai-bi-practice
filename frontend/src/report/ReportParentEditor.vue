<script setup lang="ts">
// One parent of the selected cell in the inspector (PRD US-96, openapi.yaml `ReportCell.leftParent` / `upParent`):
// AUTO / NONE / CELL by cell.id, what AUTO means right now, and a warning when a text cell sits in a block without
// repeating with it. Cells of the other direction are listed but cannot be chosen; a cell that expands the other
// way cannot have this parent at all (`CROSS_PARENT`).
import { computed } from 'vue'
import { ElAlert, ElOption, ElSelect } from 'element-plus'
import type { ReportCell, ReportParent, ReportTemplate } from '../api/types'
import {
  cellLabel,
  declaredParent,
  findCellById,
  PARENT_LABELS,
  sortCellsByPosition,
  type ParentAxis,
} from './gridModel'
import { expandsAlong, type CellParentInfo } from './parents'
import { formatCellSummaryWithSource, type DatasetFieldsLookup } from './templateOps'

const props = defineProps<{
  axis: ParentAxis
  template: ReportTemplate
  cell: ReportCell
  info: CellParentInfo | undefined
  readonly: boolean
  fieldsLookup: DatasetFieldsLookup
}>()

const emit = defineEmits<{ change: [parent: ReportParent] }>()

const WORDS = {
  left: { direction: '向下', cross: '向右', line: '行', nextTo: '同行右侧', where: '右侧' },
  up: { direction: '向右', cross: '向下', line: '列', nextTo: '同列下方', where: '下方' },
} as const

const words = computed(() => WORDS[props.axis])
const label = computed(() => PARENT_LABELS[props.axis])
const crossAxis = computed<ParentAxis>(() => (props.axis === 'left' ? 'up' : 'left'))
/** Both parents are on the page at once. */
const testId = (name: string) => (props.axis === 'left' ? name : `up-${name}`)

const declared = computed(() => declaredParent(props.cell, props.axis))
const mode = computed<ReportParent['mode']>(() => declared.value?.mode ?? 'AUTO')
const declaredCellId = computed(() => (declared.value?.mode === 'CELL' ? declared.value.cellId : undefined))

const summaryOf = (cell: ReportCell) =>
  `${cellLabel(cell.row, cell.column)} · ${formatCellSummaryWithSource(props.template, cell, props.fieldsLookup)}`

const candidates = computed(() => {
  const list: Array<{ id: string; label: string; disabled: boolean }> = []
  for (const cell of sortCellsByPosition(props.template.cells)) {
    if (cell.id === props.cell.id) continue
    if (expandsAlong(props.axis, cell)) {
      list.push({ id: cell.id, label: summaryOf(cell), disabled: false })
    } else if (expandsAlong(crossAxis.value, cell)) {
      list.push({
        id: cell.id,
        label: `${summaryOf(cell)}（${words.value.cross}扩展，不能当${label.value}）`,
        disabled: true,
      })
    }
  }
  // Keep showing a stored parent that is missing or cannot be one.
  const id = declaredCellId.value
  if (id && !list.some((c) => c.id === id)) {
    const target = findCellById(props.template, id)
    list.unshift({ id, label: target ? `${summaryOf(target)}（不可扩展）` : `未知格子 (${id})`, disabled: true })
  }
  return list
})
const firstCandidate = computed(() => candidates.value.find((c) => !c.disabled))
const canChooseCell = computed(() => !props.info?.noParentReason && firstCandidate.value !== undefined)

const noParentText = computed(() => {
  if (!props.info?.noParentReason) return null
  const what =
    props.info.noParentReason === 'value-under-detail' ? '明细行里的取值格' : `${words.value.cross}扩展的格子`
  return `${what}不能有${label.value}，也不能放在${words.value.direction}扩展的块占的${words.value.line}里，请放到这些${words.value.line}以外。`
})

const autoParentText = computed(() => {
  const parent = props.info?.parent
  if (!parent) return '无'
  return `${cellLabel(parent.row, parent.column)}（${formatCellSummaryWithSource(props.template, parent, props.fieldsLookup)}）`
})

const onceInText = computed(() =>
  (props.info?.appearsOnceIn ?? []).map((c) => cellLabel(c.row, c.column)).join('、'),
)

function onModeChange(next: ReportParent['mode']): void {
  if (props.readonly) return
  if (next !== 'CELL') {
    emit('change', { mode: next })
    return
  }
  if (!canChooseCell.value) return
  const cellId = declaredCellId.value ?? props.info?.parent?.id ?? firstCandidate.value?.id
  if (cellId) emit('change', { mode: 'CELL', cellId })
}

function onCellChange(cellId: string): void {
  if (props.readonly || !cellId) return
  emit('change', { mode: 'CELL', cellId })
}
</script>

<template>
  <div
    class="parent-editor"
    :data-test="`${axis}-parent-panel`"
  >
    <label class="parent-editor__field">
      <span class="parent-editor__label">{{ label }}设置</span>
      <el-select
        :model-value="mode"
        size="small"
        :disabled="readonly"
        :aria-label="`${label}模式`"
        :data-test="`${axis}-parent-mode-select`"
        @update:model-value="onModeChange"
      >
        <el-option
          value="AUTO"
          label="自动（默认规则）"
          :data-test="testId('parent-mode-AUTO')"
        />
        <el-option
          value="NONE"
          label="无（手动独立）"
          :data-test="testId('parent-mode-NONE')"
        />
        <el-option
          value="CELL"
          label="指定其他格子"
          :disabled="!canChooseCell"
          :data-test="testId('parent-mode-CELL')"
        />
      </el-select>
    </label>

    <p
      v-if="noParentText"
      class="parent-editor__hint"
      :class="{ 'parent-editor__hint--error': mode === 'CELL' }"
      :data-test="testId('no-parent-hint')"
    >
      {{ noParentText }}
    </p>

    <div
      v-else-if="mode === 'AUTO'"
      class="parent-editor__auto"
      :data-test="testId('auto-parent-info')"
    >
      <p class="parent-editor__hint">
        当前自动跟随：<strong>{{ autoParentText }}</strong>
      </p>
      <p
        v-if="info?.autoSource === 'bound'"
        class="parent-editor__hint"
        :data-test="axis === 'left' ? 'auto-parent-right-bound-hint' : 'up-auto-parent-below-bound-hint'"
      >
        文字格自动跟随{{ words.nextTo }}最近绑定格的{{ label }}（模板仍保存为自动）。
      </p>
    </div>

    <label
      v-if="mode === 'CELL'"
      class="parent-editor__field"
    >
      <span class="parent-editor__label">指定父格（仅{{ words.direction }}扩展格）</span>
      <el-select
        :model-value="declaredCellId"
        size="small"
        filterable
        :disabled="readonly || !canChooseCell"
        :placeholder="`选择${label}`"
        :aria-label="`指定${label}`"
        :data-test="`${axis}-parent-cell-select`"
        @update:model-value="onCellChange"
      >
        <el-option
          v-for="cand in candidates"
          :key="cand.id"
          :value="cand.id"
          :label="cand.label"
          :disabled="cand.disabled"
          :data-test="testId(`parent-cell-opt-${cand.id}`)"
        />
      </el-select>
    </label>

    <el-alert
      v-if="onceInText"
      type="warning"
      :closable="false"
      show-icon
      :title="`该文字格没有${label}，在扩展块的${words.line}里只会出现一次`"
      :data-test="testId('text-once-warning')"
    >
      <p class="parent-editor__alert-text">
        当前格子位于扩展格 {{ onceInText }} 占的{{ words.line }}里，但不随它重复，运行时只在第一份中显示一次。如需随每组重复，请把{{ label }}改为指定格子，或在{{ words.where }}放绑定格。
      </p>
    </el-alert>
  </div>
</template>

<style scoped>
.parent-editor,
.parent-editor__field,
.parent-editor__auto {
  display: flex;
  flex-direction: column;
  gap: 4px;
}

.parent-editor {
  gap: 8px;
}

.parent-editor__label {
  font-size: 12px;
  color: var(--el-text-color-secondary);
}

.parent-editor__hint {
  margin: 0;
  font-size: 12px;
  line-height: 1.5;
  color: var(--el-text-color-secondary);
}

.parent-editor__hint--error {
  color: var(--el-color-danger);
}

.parent-editor__alert-text {
  margin: 4px 0 0;
  font-size: 12px;
  line-height: 1.5;
}
</style>
