<script setup lang="ts">
// One link between sources (#592, 架构 §3.7): which field of `source` matches the `GROUP` cell `cellId` of another
// one. Used in the cell panel and in the source panel. The user chooses; nothing is guessed from names.
import { computed } from 'vue'
import { ElOption, ElSelect } from 'element-plus'
import type { Dataset, DatasetField, ReportCell, ReportSource, ReportTemplate } from '../api/types'
import { TIME_GRAIN_LABELS } from '../components/editor/fieldZoneState'
import { DATA_TYPE_LABELS } from '../utils/format'
import { cellLabel, findCellById } from './gridModel'
import { isGroupCell } from './lostLinks'
import { linkFieldOptions, linkTo, linkTypeMessage } from './sourceLinks'
import { isDateField } from './templateOps'

const props = withDefaults(
  defineProps<{
    template: ReportTemplate
    source: ReportSource
    cellId: string
    /** Cells of `source` that repeat with the `GROUP` cell: with any, a field has to be chosen. */
    usedBy?: readonly ReportCell[]
    datasetsById: ReadonlyMap<number, Dataset>
    readonly?: boolean
  }>(),
  { usedBy: () => [], readonly: false },
)

const emit = defineEmits<{
  /** `null` removes the link. */
  change: [fieldId: number | null]
}>()

const target = computed(() => {
  const cell = findCellById(props.template, props.cellId)
  return isGroupCell(cell) ? cell : undefined
})
const targetLabel = computed(() => (target.value ? cellLabel(target.value.row, target.value.column) : ''))
const targetSource = computed(() => props.template.sources.find((s) => s.id === target.value?.content.sourceId))

const fields = computed(() => props.datasetsById.get(props.source.datasetId)?.fields)
const targetField = computed(() => {
  const all = targetSource.value && props.datasetsById.get(targetSource.value.datasetId)?.fields
  return all?.find((f) => f.id === target.value?.content.fieldId)
})
/** `A3「区域」`, with the grain when there is one. */
const targetText = computed(() => {
  if (!target.value) return '已删除的分组格'
  const grain = target.value.content.timeGrain
  const name = targetField.value ? `「${targetField.value.displayName}」` : ''
  return `${targetLabel.value}${name}${grain ? `（${TIME_GRAIN_LABELS[grain]}）` : ''}`
})

const fieldId = computed(() => linkTo(props.source, props.cellId)?.fieldId)
const field = computed(() => fields.value?.find((f) => f.id === fieldId.value))
const options = computed<DatasetField[]>(() =>
  fields.value && targetField.value ? linkFieldOptions(fields.value, targetField.value, fieldId.value) : [],
)
const loaded = computed(() => fields.value !== undefined && targetField.value !== undefined)

const usedByText = computed(() => {
  const names = props.usedBy.slice(0, 5).map((c) => cellLabel(c.row, c.column)).join('、')
  return props.usedBy.length > 5 ? `${names} 等 ${props.usedBy.length} 个格子` : names
})

const error = computed(() => {
  if (!target.value) return '要对上的分组格已经不在了，请清空这一项。'
  if (loaded.value && fieldId.value !== undefined) {
    if (!field.value) return '原来选的字段已经不在数据集里了，请重新选择。'
    return linkTypeMessage(field.value, targetField.value!, targetLabel.value)
  }
  if (fieldId.value === undefined && props.usedBy.length > 0) {
    return `${usedByText.value} 会跟着 ${targetLabel.value} 重复，还没有选用哪个字段对上，选好才能预览和保存。`
  }
  return null
})

const hint = computed(() => {
  if (!target.value) return null
  if (!loaded.value) return '还没有读到字段列表，暂时不能选。'
  const type = DATA_TYPE_LABELS[targetField.value!.dataType]
  if (options.value.length === 0) {
    return `「${props.source.name}」里没有${type}字段，对不上 ${targetLabel.value}。两边的字段类型必须相同。`
  }
  const grain = target.value.content.timeGrain
  if (isDateField(targetField.value) && grain) {
    return `${targetLabel.value} ${TIME_GRAIN_LABELS[grain]}分组，选的字段也会${TIME_GRAIN_LABELS[grain]}去对。只列出${type}字段。`
  }
  return null
})

function onChange(value: number | undefined | null | ''): void {
  if (props.readonly) return
  emit('change', typeof value === 'number' ? value : null)
}
</script>

<template>
  <div
    class="link-field"
    data-test="source-link"
    :data-link-source="source.id"
    :data-link-cell="cellId"
  >
    <label class="link-field__label">
      <span>「{{ source.name }}」的哪个字段对上 {{ targetText }}</span>
      <el-select
        :model-value="fieldId"
        size="small"
        filterable
        clearable
        :disabled="readonly || (target !== undefined && !loaded)"
        :placeholder="usedBy.length > 0 ? '请选择字段' : '不关联'"
        :aria-label="`「${source.name}」的哪个字段对上 ${targetText}`"
        data-test="source-link-field"
        @update:model-value="onChange"
      >
        <el-option
          v-for="f in options"
          :key="f.id"
          :value="f.id"
          :label="`${f.displayName}（${DATA_TYPE_LABELS[f.dataType]}）`"
          :data-test="`link-field-opt-${f.id}`"
        />
        <el-option
          v-if="fieldId !== undefined && !options.some((f) => f.id === fieldId)"
          :value="fieldId"
          :label="`字段 #${fieldId}`"
        />
      </el-select>
    </label>
    <p
      v-if="error"
      class="link-field__error"
      data-test="source-link-error"
    >
      {{ error }}
    </p>
    <p
      v-if="hint"
      class="link-field__hint"
      data-test="source-link-hint"
    >
      {{ hint }}
    </p>
  </div>
</template>

<style scoped>
.link-field {
  display: flex;
  flex-direction: column;
  gap: 4px;
}

.link-field__label {
  display: flex;
  flex-direction: column;
  gap: 4px;
  font-size: 12px;
  color: var(--el-text-color-secondary);
  overflow-wrap: anywhere;
}

.link-field__error,
.link-field__hint {
  margin: 0;
  font-size: 12px;
  line-height: 1.5;
  color: var(--el-text-color-secondary);
}

.link-field__error {
  color: var(--el-color-danger);
}
</style>
