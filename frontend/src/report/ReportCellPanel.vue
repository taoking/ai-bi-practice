<script setup lang="ts">
// Cell binding, style and parent inspector panel (PRD US-96, CR-008 §3.4, 架构 §3.7, #537, #567).
// Allows switching the selected cell among EMPTY / TEXT / GROUP / DETAIL / VALUE / AGGREGATE / FORMULA,
// configuring source, field, expand direction, GROUP timeGrain & direction, AGGREGATE function,
// DETAIL sorts (1..3 keys), alignment and number format, and both parents (ReportParentEditor.vue). For a GROUP cell
// and for cells that repeat with one of another source: the links between the sources (#592, ReportLinkField.vue).
// A formula is written in the bar above the grid (#593, ReportFormulaInput.vue); here is what can be written.
import { computed } from 'vue'
import { ElButton, ElInput, ElOption, ElSelect } from 'element-plus'
import type {
  Aggregation,
  Dataset,
  DatasetField,
  ReportCell,
  ReportDetailSort,
  ReportParent,
  ReportSource,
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
  MAX_TEXT_LENGTH,
  PARENT_LABELS,
  validateTextCellValue,
  type CellCoord,
  type ParentAxis,
} from './gridModel'
import type { LinkToReview } from './linkReview'
import { cellRange, rangeLabel } from './mergeOps'
import { MAX_TEXT_PARTS, parametersOf } from './parameterOps'
import { parentEdges } from './parentLines'
import { PARENT_AXES, type TemplateParentAnalysis } from './parents'
import type { ReportViewError } from './renderError'
import ReportCellStyleEditor from './ReportCellStyleEditor.vue'
import ReportLinkField from './ReportLinkField.vue'
import ReportParentEditor from './ReportParentEditor.vue'
import { foreignGroupsOf, neededLinks } from './sourceLinks'
import type { CellStylePatch } from './styleOps'
import {
  allowedAggregationsFor,
  defaultSourceOf,
  formatCellSummaryWithSource,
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
  datasetErrors: ReadonlyMap<number, ReportViewError>
  /** Links to check because their group got another field. */
  reviewLinks?: readonly LinkToReview[]
  /** What is wrong with the formula of the selected cell. */
  formulaProblem?: string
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
  'set-parent': [axis: ParentAxis, parent: ReportParent]
  'set-style': [patch: CellStylePatch]
  /** `null` removes the link. */
  'set-link': [sourceId: string, cellId: string, fieldId: number | null]
}>()

const fieldsLookup: DatasetFieldsLookup = (datasetId) => props.datasetsById.get(datasetId)?.fields

const selectedCell = computed<ReportCell | undefined>(() =>
  findCellAt(props.template, props.selection.row, props.selection.column),
)
const coordText = computed(() =>
  selectedCell.value
    ? rangeLabel(cellRange(selectedCell.value))
    : cellLabel(props.selection.row, props.selection.column),
)

const currentKind = computed<CellEditorKind | 'UNKNOWN'>(() => {
  const cell = selectedCell.value
  if (!cell) return 'EMPTY'
  const t = (cell.content as { type?: unknown } | null | undefined)?.type
  if (t === 'TEXT' || t === 'GROUP' || t === 'DETAIL' || t === 'VALUE' || t === 'AGGREGATE' || t === 'FORMULA') {
    return t
  }
  return 'UNKNOWN'
})

const selectedTypeText = computed(() =>
  selectedCell.value ? cellTypeLabel(selectedCell.value.content) : '空白',
)

const selectedSummaryText = computed(() =>
  selectedCell.value ? formatCellSummaryWithSource(props.template, selectedCell.value, fieldsLookup) : '',
)

const hasSource = computed(() => props.template.sources.length > 0)
const defaultSource = computed(() => defaultSourceOf(props.template, fieldsLookup))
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
  { value: 'FORMULA', label: '公式格（FORMULA）', binding: false },
]

/** openapi.yaml `ReportFormulaContent`. */
const FORMULA_USAGE: ReadonlyArray<{ usage: string; meaning: string }> = [
  { usage: 'C4', meaning: '与当前格对应的那一份 C4' },
  { usage: 'SUM(C4)', meaning: '当前范围内各份 C4 的合计；另有 AVG、COUNT、MIN、MAX' },
  { usage: 'SUM(C4, ALL)', meaning: '整张表的各份 C4' },
  { usage: 'PREV_PERIOD(C4)', meaning: '上一期的 C4；PREV_PERIOD(C4, 12) 是往前第 12 期' },
  { usage: 'PREV_ROW(C4)', meaning: '显示顺序里上一份 C4' },
  { usage: 'RUNNING(C4)', meaning: '从第一份累计到当前' },
  { usage: 'IF(C4 > 0, C4, 0)', meaning: '条件成立时取第二个参数，否则取第三个' },
  { usage: 'IFNULL(C4, 0)', meaning: '为空时用第二个参数代替；ISNULL(C4) 判断是不是空' },
  { usage: 'ROUND(C4, 2)', meaning: '四舍五入到几位小数；ABS(C4) 是绝对值' },
  { usage: '+ - * /　= <> < > <= >=', meaning: '四则运算和比较；文字写在双引号里' },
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

/** Why cells cannot go to a source now, by what to do about it. Names are those of the sources, e.g. `「上月」、「去年」`. */
const SOURCE_BLOCK_TEXTS = {
  LOADING: (names: string) => `正在加载${names}的字段，加载完才能改成这个来源。`,
  NOT_GRANTED: (names: string) => `没有${names}的数据源使用授权，读不到字段，不能改成这个来源。`,
  FAILED: (names: string) => `${names}的字段加载失败，暂时不能改成这个来源，可以在上方「数据来源」里查看原因。`,
  NO_FIELDS: (names: string) => `${names}没有可用的字段，不能改成这个来源。`,
}

function sourceBlock(source: ReportSource): keyof typeof SOURCE_BLOCK_TEXTS | null {
  const { datasetId } = source
  if (datasetId === boundSource.value?.datasetId) return null // the same fields, whatever they are
  const fields = fieldsLookup(datasetId)
  if (fields) return usableReportFields(fields).length > 0 ? null : 'NO_FIELDS'
  if (props.datasetNotGrantedIds.has(datasetId)) return 'NOT_GRANTED'
  return props.datasetErrors.has(datasetId) ? 'FAILED' : 'LOADING'
}

const sourceBlockHints = computed(() => {
  if (props.readonly || !boundContent.value) return []
  const names = new Map<keyof typeof SOURCE_BLOCK_TEXTS, string[]>()
  for (const source of props.template.sources) {
    const block = sourceBlock(source)
    if (block) names.set(block, [...(names.get(block) ?? []), `「${source.name}」`])
  }
  return [...names].map(([block, list]) => SOURCE_BLOCK_TEXTS[block](list.join('、')))
})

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
  selectedCell.value?.expand ?? 'NONE',
)

const expandAllowedForKind = computed<readonly ExpandOption[]>(() => {
  if (currentKind.value === 'GROUP') return ['DOWN', 'RIGHT']
  if (currentKind.value === 'DETAIL') return ['DOWN']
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

// ---- Links between sources (#592) ----

/**
 * Links of the source of the selected cell to the groups of other sources it repeats with; for a `GROUP` cell
 * also those of the other sources to it, needed or not.
 */
const links = computed(() => {
  const cell = selectedCell.value
  if (!cell || !boundContent.value) return []
  const needed = neededLinks(props.template, props.parentAnalysis)
  const own = boundSource.value
  const usedBy = (sourceId: string, cellId: string) =>
    needed.find((n) => n.sourceId === sourceId && n.target.id === cellId)?.usedBy ?? []
  const wanted = own ? foreignGroupsOf(cell, props.parentAnalysis).map((target) => ({ source: own, cellId: target.id })) : []
  if (boundContent.value.type === 'GROUP') {
    for (const source of props.template.sources) {
      if (source.id !== boundContent.value.sourceId) wanted.push({ source, cellId: cell.id })
    }
  }
  return wanted.map((link) => ({ ...link, usedBy: usedBy(link.source.id, link.cellId) }))
})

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

// ---- Parents ----

const parentInfo = computed(() =>
  selectedCell.value ? props.parentAnalysis.byCellId.get(selectedCell.value.id) : undefined,
)

/** Whether the grid draws a line of this kind: the color is explained next to the parent. */
function hasParentLine(axis: ParentAxis): boolean {
  return parentEdges(selectedCell.value, props.parentAnalysis).some((edge) => edge.axis === axis)
}

function parentSummaryText(axis: ParentAxis): string {
  const info = parentInfo.value?.[axis]
  if (!info) return '—'
  const target = info.parent ? cellLabel(info.parent.row, info.parent.column) : null
  if (info.mode === 'NONE') return '无（手动）'
  if (info.mode === 'CELL') return target ? `指定格子 ${target}` : '指定格子（未选择）'
  return `默认（自动 → ${target ?? '无'}）`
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

    <div
      v-for="axis in PARENT_AXES"
      :key="axis"
      class="cell-panel__summary-row"
    >
      <span class="cell-panel__summary-label">
        {{ PARENT_LABELS[axis] }}
        <span
          v-if="hasParentLine(axis)"
          class="cell-panel__line-key"
          :class="`cell-panel__line-key--${axis}`"
          title="网格里用这种颜色的线连到父格"
          :data-test="`${axis}-parent-line-key`"
        />
      </span>
      <span
        class="cell-panel__summary-val"
        :data-test="axis === 'left' ? 'inspector-parent' : 'inspector-up-parent'"
      >
        {{ parentSummaryText(axis) }}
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

    <div
      v-else-if="currentKind === 'FORMULA'"
      class="cell-panel__group"
      data-test="formula-config"
    >
      <p
        v-if="formulaProblem"
        class="cell-panel__error"
        data-test="formula-problem"
      >
        {{ formulaProblem }}
      </p>
      <p class="cell-panel__hint">
        在表格上方的公式栏里编辑。两个方向都展开时，PREV_PERIOD、PREV_ROW、RUNNING 要写明沿哪个格子，如 RUNNING(C4, A4)。
      </p>
      <details class="cell-panel__usage">
        <summary>可以用的写法</summary>
        <dl class="cell-panel__usage-list">
          <template
            v-for="item in FORMULA_USAGE"
            :key="item.usage"
          >
            <dt>{{ item.usage }}</dt>
            <dd>{{ item.meaning }}</dd>
          </template>
        </dl>
      </details>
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
            :disabled="sourceBlock(s) !== null"
          />
          <el-option
            v-if="!boundSource"
            :value="boundContent.sourceId"
            :label="`缺失来源 (${boundContent.sourceId})`"
          />
        </el-select>
      </label>
      <p
        v-for="text in sourceBlockHints"
        :key="text"
        class="cell-panel__hint"
        data-test="cell-source-blocked"
      >
        {{ text }}
      </p>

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
        <span class="cell-panel__label">扩展方向</span>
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
            data-test="expand-opt-DOWN"
          />
          <el-option
            value="RIGHT"
            label="向右扩展（RIGHT）"
            :disabled="!expandAllowedForKind.includes('RIGHT')"
            data-test="expand-opt-RIGHT"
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

    <div
      v-if="links.length > 0"
      class="cell-panel__group"
      data-test="cell-links"
    >
      <span class="cell-panel__label">来源关联</span>
      <p class="cell-panel__hint">
        不同来源的数据要排在同一行（列），需要指定用哪个字段对上。
      </p>
      <report-link-field
        v-for="link in links"
        :key="`${link.source.id}/${link.cellId}`"
        :template="template"
        :source="link.source"
        :cell-id="link.cellId"
        :used-by="link.usedBy"
        :review-links="reviewLinks"
        :datasets-by-id="datasetsById"
        :readonly="readonly"
        @change="(fieldId) => emit('set-link', link.source.id, link.cellId, fieldId)"
      />
    </div>

    <template v-if="selectedCell">
      <report-cell-style-editor
        class="cell-panel__group"
        :cell-style="selectedCell.style"
        :with-number-format="boundContent !== undefined || currentKind === 'FORMULA'"
        :readonly="readonly"
        @change="(patch) => emit('set-style', patch)"
      />

      <report-parent-editor
        v-for="axis in PARENT_AXES"
        :key="axis"
        class="cell-panel__group"
        :axis="axis"
        :template="template"
        :cell="selectedCell"
        :info="parentInfo?.[axis]"
        :readonly="readonly"
        :fields-lookup="fieldsLookup"
        @change="(parent) => emit('set-parent', axis, parent)"
      />
    </template>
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

.cell-panel__line-key {
  display: inline-block;
  width: 14px;
  margin-left: 2px;
  border-top: 2px solid var(--el-color-primary);
  vertical-align: middle;
}

.cell-panel__line-key--up {
  border-top-color: var(--el-color-success);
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

.cell-panel__usage {
  font-size: 12px;
}

.cell-panel__usage > summary {
  color: var(--el-color-primary);
  cursor: pointer;
}

.cell-panel__usage-list {
  margin: 6px 0 0;
  line-height: 1.5;
}

.cell-panel__usage-list > dt {
  font-family: ui-monospace, SFMono-Regular, Menlo, Monaco, Consolas, monospace;
}

.cell-panel__usage-list > dd {
  margin: 0 0 4px;
  color: var(--el-text-color-secondary);
}

.cell-panel__error {
  margin: 0;
  font-size: 12px;
  color: var(--el-color-danger);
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
</style>
