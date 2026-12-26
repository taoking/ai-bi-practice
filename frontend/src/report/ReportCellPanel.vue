<script setup lang="ts">
// Cell binding, property and left-parent inspector panel (PRD US-96, CR-008 §3.4, 架构 §3.7, #537).
// Allows switching the selected cell among EMPTY / TEXT / GROUP / DETAIL / VALUE / AGGREGATE,
// configuring source, field, expand direction (Sprint 1: DOWN / NONE), GROUP timeGrain & direction,
// AGGREGATE function, DETAIL sorts (1..3 keys), and leftParent (AUTO / NONE / CELL by cell.id).
// Uses `parents.ts` solely to display the resolved default left parent and warn when a TEXT cell
// sits inside a block without anchors (appears only once); persisted `leftParent` stays `AUTO`.
import { computed } from 'vue'
import { ElAlert, ElButton, ElInput, ElOption, ElSelect } from 'element-plus'
import type {
  Aggregation,
  Dataset,
  DatasetField,
  ReportCell,
  ReportDetailSort,
  ReportParent,
  ReportTemplate,
  ReportTextContent,
  ReportTextPart,
  SortDirection,
  TimeGrain,
} from '../api/types'
import { AGGREGATION_LABELS, TIME_GRAIN_LABELS } from '../components/editor/fieldZoneState'
import { TIME_GRAINS } from '../spec/rules'
import { DATA_TYPE_LABELS } from '../utils/format'
import {
  cellLabel,
  cellTypeLabel,
  findCellAt,
  findCellById,
  MAX_TEXT_LENGTH,
  sortCellsByPosition,
  validateTextCellValue,
  type CellCoord,
} from './gridModel'
import { MAX_TEXT_PARTS, parametersOf } from './parameterOps'
import { isValidDownExpander, type TemplateParentAnalysis } from './parents'
import {
  allowedAggregationsFor,
  formatCellSummary,
  isBoundContent,
  isDateField,
  MAX_DETAIL_SORTS,
  selectableFieldsFor,
  SORT_DIRECTION_LABELS,
  usableReportFields,
  type CellEditorKind,
  type DatasetFieldsLookup,
  type ExpandOption,
} from './templateOps'
import { textPartsOf } from './textParts'
import TextPartsEditor from './TextPartsEditor.vue'

const props = defineProps<{
  template: ReportTemplate
  selection: CellCoord
  readonly: boolean
  parentAnalysis: TemplateParentAnalysis
  datasetsById: ReadonlyMap<number, Dataset>
  datasetNotGrantedIds: ReadonlySet<number>
}>()

const emit = defineEmits<{
  'set-kind': [kind: CellEditorKind]
  'edit-text': [text: string]
  /** For text cells with parameters (#565); `edit-text` is for plain text. */
  'set-text-content': [content: ReportTextContent]
  'set-source': [sourceId: string]
  'set-field': [fieldId: number]
  'set-expand': [expand: ExpandOption]
  'set-group-options': [patch: { timeGrain?: TimeGrain | null; direction?: SortDirection }]
  'set-aggregate': [aggregation: Aggregation]
  'set-detail-sorts': [sorts: ReportDetailSort[]]
  'set-left-parent': [leftParent: ReportParent]
}>()

const fieldsLookup: DatasetFieldsLookup = (datasetId) => props.datasetsById.get(datasetId)?.fields

const selectedCell = computed<ReportCell | undefined>(() =>
  findCellAt(props.template, props.selection.row, props.selection.column),
)
const coordText = computed(() => cellLabel(props.selection.row, props.selection.column))

const currentKind = computed<CellEditorKind | 'UNKNOWN'>(() => {
  const cell = selectedCell.value
  if (!cell) return 'EMPTY'
  const t = (cell.content as { type?: unknown } | null | undefined)?.type
  if (t === 'TEXT' || t === 'GROUP' || t === 'DETAIL' || t === 'VALUE' || t === 'AGGREGATE') {
    return t
  }
  return 'UNKNOWN'
})

const selectedTypeText = computed(() =>
  selectedCell.value ? cellTypeLabel(selectedCell.value.content) : '空白',
)

const selectedSummaryText = computed(() =>
  selectedCell.value ? formatCellSummary(props.template, selectedCell.value, fieldsLookup) : '',
)

const hasSource = computed(() => props.template.sources.length > 0)
const defaultSource = computed(() => props.template.sources[0])
const defaultSourceFields = computed<readonly DatasetField[]>(() =>
  defaultSource.value ? (props.datasetsById.get(defaultSource.value.datasetId)?.fields ?? []) : [],
)
const canCreateBinding = computed(
  () => hasSource.value && usableReportFields(defaultSourceFields.value).length > 0,
)

const KIND_OPTIONS: ReadonlyArray<{ value: CellEditorKind; label: string; binding: boolean }> = [
  { value: 'EMPTY', label: '空白', binding: false },
  { value: 'TEXT', label: '文字格（TEXT）', binding: false },
  { value: 'GROUP', label: '分组格（GROUP）', binding: true },
  { value: 'DETAIL', label: '明细格（DETAIL）', binding: true },
  { value: 'VALUE', label: '取值格（VALUE）', binding: true },
  { value: 'AGGREGATE', label: '汇总格（AGGREGATE）', binding: true },
]

// ---- Bound cell details ----

const boundContent = computed(() => {
  const cell = selectedCell.value
  return cell && isBoundContent(cell.content) ? cell.content : undefined
})

const boundSource = computed(() => {
  const bc = boundContent.value
  return bc ? props.template.sources.find((s) => s.id === bc.sourceId) : undefined
})

const boundDataset = computed(() =>
  boundSource.value ? props.datasetsById.get(boundSource.value.datasetId) : undefined,
)

const boundSourceNotGranted = computed(() =>
  boundSource.value ? props.datasetNotGrantedIds.has(boundSource.value.datasetId) : false,
)

const boundFields = computed<readonly DatasetField[]>(() => boundDataset.value?.fields ?? [])

const fieldOptions = computed<DatasetField[]>(() => {
  const bc = boundContent.value
  if (!bc) return []
  return selectableFieldsFor(boundFields.value, bc.fieldId)
})

const activeField = computed<DatasetField | undefined>(() => {
  const bc = boundContent.value
  return bc ? boundFields.value.find((f) => f.id === bc.fieldId) : undefined
})

const isActiveFieldDate = computed(() => isDateField(activeField.value))

const allowedAggregations = computed<readonly Aggregation[]>(() =>
  allowedAggregationsFor(activeField.value),
)

const currentExpand = computed<ExpandOption>(() =>
  selectedCell.value?.expand === 'DOWN' ? 'DOWN' : 'NONE',
)

const expandAllowedForKind = computed<readonly ExpandOption[]>(() => {
  if (currentKind.value === 'GROUP' || currentKind.value === 'DETAIL') return ['DOWN']
  return ['NONE']
})

const textValue = computed(() =>
  selectedCell.value?.content.type === 'TEXT' ? selectedCell.value.content.text : '',
)
const textError = computed(() => validateTextCellValue(textValue.value))

const parameters = computed(() => parametersOf(props.template))
const textParts = computed(() => textPartsOf(selectedCell.value?.content))

function insertParameter(parameterId: string): void {
  if (!parameterId) return
  const before: readonly ReportTextPart[] =
    textParts.value.length > 0
      ? textParts.value
      : textValue.value === ''
        ? []
        : [{ type: 'LITERAL', text: textValue.value }]
  emit('set-text-content', { type: 'TEXT', text: '', parts: [...before, { type: 'PARAMETER', parameterId }] })
}

// ---- Detail sorts ----

const detailSorts = computed<readonly ReportDetailSort[]>(() =>
  selectedCell.value?.content.type === 'DETAIL' ? (selectedCell.value.content.sorts ?? []) : [],
)

const usableSortFields = computed(() => usableReportFields(boundFields.value))

function sortFieldOptionsFor(index: number): DatasetField[] {
  const current = detailSorts.value[index]?.fieldId
  const usedElsewhere = new Set(
    detailSorts.value.filter((_, i) => i !== index).map((s) => s.fieldId),
  )
  return selectableFieldsFor(boundFields.value, current).filter(
    (f) => f.id === current || !usedElsewhere.has(f.id),
  )
}

const nextAvailableSortField = computed<DatasetField | undefined>(() => {
  const used = new Set(detailSorts.value.map((s) => s.fieldId))
  return usableSortFields.value.find((f) => !used.has(f.id))
})

const canAddDetailSort = computed(
  () =>
    !props.readonly &&
    detailSorts.value.length < MAX_DETAIL_SORTS &&
    nextAvailableSortField.value !== undefined,
)

function addDetailSort(): void {
  if (!canAddDetailSort.value || !nextAvailableSortField.value) return
  emit('set-detail-sorts', [
    ...detailSorts.value,
    { fieldId: nextAvailableSortField.value.id, direction: 'ASC' },
  ])
}

function updateSortField(index: number, fieldId: number): void {
  if (props.readonly) return
  emit(
    'set-detail-sorts',
    detailSorts.value.map((s, i) => (i === index ? { ...s, fieldId } : s)),
  )
}

function updateSortDirection(index: number, direction: SortDirection): void {
  if (props.readonly) return
  emit(
    'set-detail-sorts',
    detailSorts.value.map((s, i) => (i === index ? { ...s, direction } : s)),
  )
}

function removeDetailSort(index: number): void {
  if (props.readonly) return
  emit(
    'set-detail-sorts',
    detailSorts.value.filter((_, i) => i !== index),
  )
}

function moveDetailSort(index: number, delta: -1 | 1): void {
  if (props.readonly) return
  const target = index + delta
  if (target < 0 || target >= detailSorts.value.length) return
  const copy = [...detailSorts.value]
  const [item] = copy.splice(index, 1)
  copy.splice(target, 0, item)
  emit('set-detail-sorts', copy)
}

// ---- Left parent ----

const parentInfo = computed(() =>
  selectedCell.value ? props.parentAnalysis.byCellId.get(selectedCell.value.id) : undefined,
)

const leftParentMode = computed<'AUTO' | 'NONE' | 'CELL'>(() => {
  const lp = selectedCell.value?.leftParent
  if (lp?.mode === 'NONE' || lp?.mode === 'CELL') return lp.mode
  return 'AUTO'
})

const parentCandidates = computed<Array<{ id: string; label: string }>>(() => {
  const current = selectedCell.value
  if (!current) return []
  const candidates: Array<{ id: string; label: string }> = []
  const seen = new Set<string>()
  for (const cell of sortCellsByPosition(props.template.cells)) {
    if (cell.id === current.id) continue
    if (!isValidDownExpander(cell)) continue
    seen.add(cell.id)
    const coord = cellLabel(cell.row, cell.column)
    const summary = formatCellSummary(props.template, cell, fieldsLookup)
    candidates.push({ id: cell.id, label: `${coord} · ${summary}` })
  }
  // Preserve an already-stored explicit CELL id even if it currently points to a non-expanding or missing cell
  if (current.leftParent?.mode === 'CELL' && current.leftParent.cellId && !seen.has(current.leftParent.cellId)) {
    const existingTarget = findCellById(props.template, current.leftParent.cellId)
    candidates.unshift({
      id: current.leftParent.cellId,
      label: existingTarget
        ? `${cellLabel(existingTarget.row, existingTarget.column)} · ${formatCellSummary(props.template, existingTarget, fieldsLookup)}（不可扩展）`
        : `未知格子 (${current.leftParent.cellId})`,
    })
  }
  return candidates
})

const resolvedAutoParentText = computed(() => {
  const info = parentInfo.value
  if (!info) return '无'
  if (!info.leftParent) return '无'
  const coord = cellLabel(info.leftParent.row, info.leftParent.column)
  const summary = formatCellSummary(props.template, info.leftParent, fieldsLookup)
  return `${coord}（${summary}）`
})

const parentSummaryText = computed(() => {
  const cell = selectedCell.value
  if (!cell) return '—'
  if (leftParentMode.value === 'AUTO') {
    const target = parentInfo.value?.leftParent
    return target ? `默认（自动 → ${cellLabel(target.row, target.column)}）` : '默认（自动 → 无）'
  }
  if (leftParentMode.value === 'NONE') return '无（手动）'
  const targetId = cell.leftParent?.mode === 'CELL' ? cell.leftParent.cellId : undefined
  const target = targetId ? findCellById(props.template, targetId) : undefined
  return target ? `指定格子 ${cellLabel(target.row, target.column)}` : '指定格子（未选择）'
})

const enclosingExpandersText = computed(() => {
  const expanders = parentInfo.value?.enclosingBlockExpanders ?? []
  return expanders.map((c) => cellLabel(c.row, c.column)).join('、')
})

function onLeftParentModeChange(mode: 'AUTO' | 'NONE' | 'CELL'): void {
  if (props.readonly || !selectedCell.value) return
  if (mode === 'AUTO') {
    emit('set-left-parent', { mode: 'AUTO' })
  } else if (mode === 'NONE') {
    emit('set-left-parent', { mode: 'NONE' })
  } else {
    const currentId =
      selectedCell.value.leftParent?.mode === 'CELL' ? selectedCell.value.leftParent.cellId : undefined
    const fallbackId = currentId ?? parentInfo.value?.leftParent?.id ?? parentCandidates.value[0]?.id
    if (fallbackId) {
      emit('set-left-parent', { mode: 'CELL', cellId: fallbackId })
    }
  }
}

function onLeftParentCellChange(cellId: string): void {
  if (props.readonly || !selectedCell.value || !cellId) return
  emit('set-left-parent', { mode: 'CELL', cellId })
}

function formatFieldOptionLabel(field: DatasetField): string {
  const typeLabel = DATA_TYPE_LABELS[field.dataType] ?? field.dataType
  const flags: string[] = [typeLabel]
  if (field.hidden) flags.push('已隐藏')
  if (field.dataType === 'UNKNOWN') flags.push('不支持')
  return `${field.displayName}（${flags.join(' · ')}）`
}
</script>

<template>
  <section
    class="cell-panel"
    data-test="cell-inspector"
  >
    <div class="cell-panel__head">
      <h2 class="cell-panel__title">
        当前单元格 · {{ coordText }}
      </h2>
      <span
        class="cell-panel__type-tag"
        data-test="inspector-type"
      >
        {{ selectedTypeText }}
      </span>
    </div>

    <div class="cell-panel__summary-row">
      <span class="cell-panel__summary-label">左父格</span>
      <span
        class="cell-panel__summary-val"
        data-test="inspector-parent"
      >
        {{ parentSummaryText }}
      </span>
    </div>

    <div
      v-if="selectedCell"
      class="cell-panel__summary-row"
    >
      <span class="cell-panel__summary-label">摘要</span>
      <span
        class="cell-panel__summary-val"
        data-test="inspector-content"
      >
        {{ selectedSummaryText || '（空文字）' }}
      </span>
    </div>

    <!-- Content type selector -->
    <div class="cell-panel__group">
      <label class="cell-panel__field">
        <span class="cell-panel__label">内容类型</span>
        <el-select
          :model-value="currentKind === 'UNKNOWN' ? undefined : currentKind"
          size="small"
          :disabled="readonly || currentKind === 'UNKNOWN'"
          aria-label="单元格内容类型"
          data-test="cell-kind-select"
          @update:model-value="(k: CellEditorKind) => emit('set-kind', k)"
        >
          <el-option
            v-for="opt in KIND_OPTIONS"
            :key="opt.value"
            :value="opt.value"
            :label="opt.label"
            :disabled="opt.binding && !canCreateBinding && !isBoundContent(selectedCell?.content)"
            :data-test="`kind-opt-${opt.value}`"
          />
        </el-select>
      </label>
      <p
        v-if="!canCreateBinding && !boundContent"
        class="cell-panel__hint"
        data-test="need-source-hint"
      >
        请先在上方「数据来源」中添加包含可用字段的数据集，即可配置分组、明细、取值或汇总格。
      </p>
    </div>

    <!-- TEXT content editor -->
    <div
      v-if="currentKind === 'TEXT'"
      class="cell-panel__group"
      data-test="text-config"
    >
      <text-parts-editor
        v-if="textParts.length > 0"
        :parts="textParts"
        :parameters="parameters"
        :readonly="readonly"
        @change="(content) => emit('set-text-content', content)"
      />
      <label
        v-else
        class="cell-panel__field"
      >
        <span class="cell-panel__label">文字内容（允许留空占位）</span>
        <el-input
          :model-value="textValue"
          size="small"
          :maxlength="MAX_TEXT_LENGTH"
          :disabled="readonly"
          placeholder="输入文字内容"
          aria-label="面板文字内容"
          data-test="cell-text-input"
          @update:model-value="(v: string) => emit('edit-text', v)"
        />
        <span
          v-if="textError"
          class="cell-panel__error"
        >{{ textError }}</span>
      </label>
      <el-select
        v-if="parameters.length > 0"
        model-value=""
        size="small"
        :disabled="readonly || textParts.length >= MAX_TEXT_PARTS"
        placeholder="在末尾插入参数"
        aria-label="插入参数"
        data-test="insert-text-parameter"
        @update:model-value="insertParameter"
      >
        <el-option
          v-for="p in parameters"
          :key="p.id"
          :value="p.id"
          :label="`参数：${p.name}`"
        />
      </el-select>
    </div>

    <!-- Bound content editor -->
    <div
      v-else-if="boundContent"
      class="cell-panel__group"
      data-test="binding-config"
    >
      <label class="cell-panel__field">
        <span class="cell-panel__label">数据来源</span>
        <el-select
          :model-value="boundContent.sourceId"
          size="small"
          :disabled="readonly"
          aria-label="绑定数据来源"
          data-test="cell-source-select"
          @update:model-value="(sid: string) => emit('set-source', sid)"
        >
          <el-option
            v-for="s in template.sources"
            :key="s.id"
            :value="s.id"
            :label="s.name"
          />
          <el-option
            v-if="!boundSource"
            :value="boundContent.sourceId"
            :label="`缺失来源 (${boundContent.sourceId})`"
          />
        </el-select>
      </label>

      <label class="cell-panel__field">
        <span class="cell-panel__label">绑定字段</span>
        <el-select
          :model-value="boundContent.fieldId"
          size="small"
          filterable
          :disabled="readonly || !boundDataset"
          :placeholder="boundSourceNotGranted ? '无数据源授权，无法加载字段' : '选择字段'"
          aria-label="绑定字段"
          data-test="cell-field-select"
          @update:model-value="(fid: number) => emit('set-field', fid)"
        >
          <el-option
            v-for="f in fieldOptions"
            :key="f.id"
            :value="f.id"
            :label="formatFieldOptionLabel(f)"
            :data-test="`field-opt-${f.id}`"
          />
          <el-option
            v-if="!boundDataset || !fieldOptions.some((f) => f.id === boundContent!.fieldId)"
            :value="boundContent.fieldId"
            :label="`字段 #${boundContent.fieldId}`"
          />
        </el-select>
      </label>

      <label class="cell-panel__field">
        <span class="cell-panel__label">扩展方向（当前支持向下 / 不扩展）</span>
        <el-select
          :model-value="currentExpand"
          size="small"
          :disabled="readonly"
          aria-label="扩展方向"
          data-test="cell-expand-select"
          @update:model-value="(v: ExpandOption) => emit('set-expand', v)"
        >
          <el-option
            value="DOWN"
            label="向下扩展（DOWN）"
            :disabled="!expandAllowedForKind.includes('DOWN')"
          />
          <el-option
            value="NONE"
            label="不扩展（NONE）"
            :disabled="!expandAllowedForKind.includes('NONE')"
          />
        </el-select>
      </label>

      <!-- GROUP options: timeGrain (for DATE/DATETIME) + direction -->
      <template v-if="boundContent.type === 'GROUP'">
        <label
          v-if="isActiveFieldDate || boundContent.timeGrain"
          class="cell-panel__field"
        >
          <span class="cell-panel__label">
            时间粒度{{ isActiveFieldDate ? '（日期字段必填）' : '（非日期字段需清空）' }}
          </span>
          <el-select
            :model-value="boundContent.timeGrain ?? ''"
            size="small"
            :clearable="!isActiveFieldDate"
            :disabled="readonly"
            placeholder="选择时间粒度"
            aria-label="分组时间粒度"
            data-test="group-time-grain-select"
            @update:model-value="(v: TimeGrain | '') => emit('set-group-options', { timeGrain: v || null })"
          >
            <el-option
              v-for="grain in TIME_GRAINS"
              :key="grain"
              :value="grain"
              :label="TIME_GRAIN_LABELS[grain]"
              :data-test="`grain-opt-${grain}`"
            />
          </el-select>
        </label>

        <label class="cell-panel__field">
          <span class="cell-panel__label">分组排序方向（空值排在最后）</span>
          <el-select
            :model-value="boundContent.direction ?? 'ASC'"
            size="small"
            :disabled="readonly"
            aria-label="分组排序方向"
            data-test="group-direction-select"
            @update:model-value="(v: SortDirection) => emit('set-group-options', { direction: v })"
          >
            <el-option
              value="ASC"
              :label="SORT_DIRECTION_LABELS.ASC"
            />
            <el-option
              value="DESC"
              :label="SORT_DIRECTION_LABELS.DESC"
            />
          </el-select>
        </label>
      </template>

      <!-- AGGREGATE options -->
      <label
        v-else-if="boundContent.type === 'AGGREGATE'"
        class="cell-panel__field"
      >
        <span class="cell-panel__label">汇总方式</span>
        <el-select
          :model-value="boundContent.aggregation"
          size="small"
          :disabled="readonly || allowedAggregations.length === 0"
          aria-label="汇总方式"
          data-test="aggregate-select"
          @update:model-value="(v: Aggregation) => emit('set-aggregate', v)"
        >
          <el-option
            v-for="agg in allowedAggregations"
            :key="agg"
            :value="agg"
            :label="AGGREGATION_LABELS[agg]"
            :data-test="`agg-opt-${agg}`"
          />
        </el-select>
      </label>

      <!-- DETAIL sorts (1..3 keys, required) -->
      <div
        v-else-if="boundContent.type === 'DETAIL'"
        class="cell-panel__sorts"
        data-test="detail-sorts"
      >
        <div class="cell-panel__sorts-head">
          <span class="cell-panel__label">
            明细排序（{{ detailSorts.length }}/{{ MAX_DETAIL_SORTS }}，必填）
          </span>
          <el-button
            link
            type="primary"
            size="small"
            :disabled="!canAddDetailSort"
            data-test="add-detail-sort"
            @click="addDetailSort"
          >
            + 添加排序键
          </el-button>
        </div>

        <p
          v-if="detailSorts.length === 0"
          class="cell-panel__error"
          data-test="detail-sort-required-hint"
        >
          明细格至少需要 1 个排序键。
        </p>

        <ul
          v-else
          class="cell-panel__sort-list"
        >
          <li
            v-for="(sort, idx) in detailSorts"
            :key="`${sort.fieldId}-${idx}`"
            class="cell-panel__sort-item"
            :data-sort-index="idx"
            data-test="detail-sort-item"
          >
            <el-select
              class="cell-panel__sort-field"
              size="small"
              :model-value="sort.fieldId"
              :disabled="readonly || !boundDataset"
              aria-label="明细排序字段"
              data-test="detail-sort-field"
              @update:model-value="(fid: number) => updateSortField(idx, fid)"
            >
              <el-option
                v-for="f in sortFieldOptionsFor(idx)"
                :key="f.id"
                :value="f.id"
                :label="f.displayName"
              />
              <el-option
                v-if="!boundDataset || !sortFieldOptionsFor(idx).some((f) => f.id === sort.fieldId)"
                :value="sort.fieldId"
                :label="`字段 #${sort.fieldId}`"
              />
            </el-select>
            <el-select
              class="cell-panel__sort-dir"
              size="small"
              :model-value="sort.direction"
              :disabled="readonly"
              aria-label="明细排序方向"
              data-test="detail-sort-direction"
              @update:model-value="(dir: SortDirection) => updateSortDirection(idx, dir)"
            >
              <el-option
                value="ASC"
                label="升序"
              />
              <el-option
                value="DESC"
                label="降序"
              />
            </el-select>
            <el-button
              link
              size="small"
              :disabled="readonly || idx === 0"
              aria-label="上移排序键"
              data-test="sort-move-up"
              @click="moveDetailSort(idx, -1)"
            >
              ↑
            </el-button>
            <el-button
              link
              size="small"
              :disabled="readonly || idx === detailSorts.length - 1"
              aria-label="下移排序键"
              data-test="sort-move-down"
              @click="moveDetailSort(idx, 1)"
            >
              ↓
            </el-button>
            <el-button
              link
              type="danger"
              size="small"
              :disabled="readonly"
              aria-label="删除排序键"
              data-test="remove-detail-sort"
              @click="removeDetailSort(idx)"
            >
              删
            </el-button>
          </li>
        </ul>
      </div>
    </div>

    <!-- Left parent settings (for any non-empty cell) -->
    <div
      v-if="selectedCell"
      class="cell-panel__group cell-panel__parent-section"
      data-test="left-parent-panel"
    >
      <label class="cell-panel__field">
        <span class="cell-panel__label">左父格设置</span>
        <el-select
          :model-value="leftParentMode"
          size="small"
          :disabled="readonly"
          aria-label="左父格模式"
          data-test="left-parent-mode-select"
          @update:model-value="onLeftParentModeChange"
        >
          <el-option
            value="AUTO"
            label="自动（默认规则）"
            data-test="parent-mode-AUTO"
          />
          <el-option
            value="NONE"
            label="无（手动独立）"
            data-test="parent-mode-NONE"
          />
          <el-option
            value="CELL"
            label="指定其他格子"
            :disabled="parentCandidates.length === 0"
            data-test="parent-mode-CELL"
          />
        </el-select>
      </label>

      <div
        v-if="leftParentMode === 'AUTO'"
        class="cell-panel__auto-parent"
        data-test="auto-parent-info"
      >
        <p class="cell-panel__hint">
          当前自动跟随：<strong>{{ resolvedAutoParentText }}</strong>
        </p>
        <p
          v-if="parentInfo?.autoSource === 'right-bound'"
          class="cell-panel__hint"
          data-test="auto-parent-right-bound-hint"
        >
          文字格自动跟随同行右侧最近绑定格的左父格（模板仍保存为 AUTO）。
        </p>
      </div>

      <label
        v-else-if="leftParentMode === 'CELL'"
        class="cell-panel__field"
      >
        <span class="cell-panel__label">指定父格（仅向下扩展格）</span>
        <el-select
          :model-value="selectedCell.leftParent?.mode === 'CELL' ? selectedCell.leftParent.cellId : undefined"
          size="small"
          filterable
          :disabled="readonly"
          placeholder="选择左父格"
          aria-label="指定左父格"
          data-test="left-parent-cell-select"
          @update:model-value="onLeftParentCellChange"
        >
          <el-option
            v-for="cand in parentCandidates"
            :key="cand.id"
            :value="cand.id"
            :label="cand.label"
            :data-test="`parent-cell-opt-${cand.id}`"
          />
        </el-select>
      </label>

      <el-alert
        v-if="parentInfo?.textAppearsOnce"
        type="warning"
        :closable="false"
        show-icon
        title="该文字格没有固定格，在扩展块行内只会出现一次"
        data-test="text-once-warning"
      >
        <p class="cell-panel__alert-text">
          当前格子位于扩展格 {{ enclosingExpandersText }} 所占的行内，但没有左父格，运行时只在第一份中显示一次。如需随每组重复，请将左父格改为指定格子或在右侧放置绑定格。
        </p>
      </el-alert>
    </div>
  </section>
</template>

<style scoped>
.cell-panel {
  display: flex;
  flex-direction: column;
  gap: 10px;
  padding: 12px 14px;
  border: 1px solid var(--el-border-color-lighter);
  border-radius: 4px;
  background: var(--el-fill-color-blank);
}

.cell-panel__head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
}

.cell-panel__title {
  margin: 0;
  font-size: 14px;
  font-weight: 600;
}

.cell-panel__type-tag {
  font-size: 12px;
  color: var(--el-text-color-secondary);
}

.cell-panel__summary-row {
  display: flex;
  justify-content: space-between;
  gap: 8px;
  font-size: 12px;
}

.cell-panel__summary-label {
  flex: none;
  color: var(--el-text-color-secondary);
}

.cell-panel__summary-val {
  color: var(--el-text-color-primary);
  text-align: right;
  word-break: break-word;
}

.cell-panel__group {
  display: flex;
  flex-direction: column;
  gap: 8px;
  padding-top: 8px;
  border-top: 1px solid var(--el-border-color-lighter);
}

.cell-panel__field {
  display: flex;
  flex-direction: column;
  gap: 4px;
}

.cell-panel__label {
  font-size: 12px;
  color: var(--el-text-color-secondary);
}

.cell-panel__hint {
  margin: 0;
  font-size: 12px;
  line-height: 1.5;
  color: var(--el-text-color-secondary);
}

.cell-panel__error {
  margin: 0;
  font-size: 12px;
  color: var(--el-color-danger);
}

.cell-panel__alert-text {
  margin: 4px 0 0;
  font-size: 12px;
  line-height: 1.5;
}

.cell-panel__sorts {
  display: flex;
  flex-direction: column;
  gap: 6px;
}

.cell-panel__sorts-head {
  display: flex;
  align-items: center;
  justify-content: space-between;
}

.cell-panel__sort-list {
  display: flex;
  flex-direction: column;
  gap: 6px;
  margin: 0;
  padding: 0;
  list-style: none;
}

.cell-panel__sort-item {
  display: flex;
  align-items: center;
  gap: 4px;
}

.cell-panel__sort-field {
  flex: 1;
  min-width: 0;
}

.cell-panel__sort-dir {
  flex: none;
  width: 72px;
}

.cell-panel__auto-parent {
  display: flex;
  flex-direction: column;
  gap: 4px;
}
</style>
