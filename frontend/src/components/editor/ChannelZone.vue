<script setup lang="ts">
// One drop zone of the field zone (US-48): a channel of the chart type ("X 轴", "度量", "系列",
// "列", ...) or "筛选". Shows its items in spec order, takes drops (before an item, or at the end),
// and lets items be removed, reordered (drag, or Alt+↑ / Alt+↓), and — for measures and date
// dimensions / series — re-aggregated or re-grained.
// It only emits; FieldZone.vue applies the changes.
import { computed, nextTick, ref } from 'vue'
import { ElButton, ElOption, ElSelect } from 'element-plus'
import type {
  Aggregation,
  DatasetField,
  DataType,
  Dimension,
  Filter,
  FilterOperator,
  Measure,
  ScalarValue,
  TimeGrain,
} from '../../api/types'
import type { SpecIssue } from '../../spec/validate'
import {
  AGGREGATION_LABELS,
  aggregationsFor,
  DATA_TYPE_ICONS,
  DATA_TYPE_LABELS,
  DRAG_MIME,
  isDimensionZone,
  TIME_GRAIN_LABELS,
  timeGrainsFor,
  ZONE_LABELS,
  type ZoneItem,
  type ZoneKey,
} from './fieldZoneState'
import FilterControl from './FilterControl.vue'

const props = withDefaults(
  defineProps<{
    zone: ZoneKey
    /** Zone name; defaults to `ZONE_LABELS[zone]`. */
    label?: string
    items: readonly ZoneItem[]
    /** All dataset fields by id, hidden ones included. */
    fieldsById: ReadonlyMap<number, DatasetField>
    /** Dataset ID for loading string filter candidate values (US-35, US-52). */
    datasetId?: number
    /** Whether something is being dragged inside the field zone (other drags are ignored). */
    dragging?: boolean
    readonly?: boolean
    zoneIssues?: readonly SpecIssue[]
    itemIssues?: ReadonlyMap<number, readonly SpecIssue[]>
  }>(),
  { label: undefined, datasetId: undefined, dragging: false, readonly: false, zoneIssues: () => [], itemIssues: () => new Map() },
)

const emit = defineEmits<{
  /** Drop before item `before`; `undefined` = at the end. */
  drop: [before: number | undefined]
  itemDragstart: [index: number]
  dragend: []
  remove: [index: number]
  /** Move item `from` before position `before` (`items.length` = to the end). */
  move: [from: number, before: number]
  aggregation: [index: number, aggregation: Aggregation]
  timeGrain: [index: number, timeGrain: TimeGrain | null]
  filterOperator: [index: number, operator: FilterOperator]
  filterValues: [index: number, values: ScalarValue[]]
}>()

/** Index the pointer is over while dragging: an item index, `items.length` (end), or null. */
const over = ref<number | null>(null)

const label = computed(() => props.label ?? ZONE_LABELS[props.zone])

const list = ref<HTMLUListElement | null>(null)

const isMeasure = (item: ZoneItem): item is Measure => 'aggregation' in item
const isFilter = (item: ZoneItem): item is Filter => 'operator' in item
// Detail columns have the same shape as dimensions but no time grain (`ColumnRef`).
const isDimension = (item: ZoneItem): item is Dimension =>
  isDimensionZone(props.zone) && !isMeasure(item) && !isFilter(item)

function fieldName(item: ZoneItem): string {
  return props.fieldsById.get(item.fieldId)?.displayName ?? `字段 ${item.fieldId}（已不存在）`
}

function dataTypeOf(item: ZoneItem): DataType | undefined {
  return props.fieldsById.get(item.fieldId)?.dataType
}

function aggregationOptions(item: Measure, index: number): { value: Aggregation; disabled: boolean }[] {
  const field = props.fieldsById.get(item.fieldId)
  if (!field) return []
  // Another measure already has this field + aggregation (R13): not offered.
  const taken = new Set(
    props.items
      .filter((other, i): other is Measure => i !== index && isMeasure(other) && other.fieldId === item.fieldId)
      .map((m) => m.aggregation),
  )
  return aggregationsFor(field).map((value) => ({ value, disabled: taken.has(value) }))
}

function grainOptions(item: Dimension): readonly TimeGrain[] {
  const field = props.fieldsById.get(item.fieldId)
  return field ? timeGrainsFor(field) : []
}

function onItemDragStart(event: DragEvent, index: number): void {
  if (props.readonly) return
  if (event.dataTransfer) {
    event.dataTransfer.setData(DRAG_MIME, `${props.zone}:${index}`)
    event.dataTransfer.effectAllowed = 'copyMove'
  }
  emit('itemDragstart', index)
}

function onDragOver(event: DragEvent, index: number): void {
  if (props.readonly || !props.dragging) return
  event.preventDefault()
  over.value = index
}

function onDrop(event: DragEvent, before: number | undefined): void {
  over.value = null
  if (props.readonly || !props.dragging) return
  event.preventDefault()
  emit('drop', before)
}

/**
 * Alt+↑ / Alt+↓: moves item `index` one step and, once the parent has applied it, puts the focus
 * back on the moved item (its `<li>` is re-created because the key carries the index).
 *
 * The moved item is found again with `indexOf`, so this relies on the parent keeping the item
 * objects' identity when it reorders (`moveItem` does). If the parent rebuilt the items, focus
 * would fall back to position `index`.
 */
async function onMoveKey(index: number, step: -1 | 1): Promise<void> {
  if (props.readonly) return
  const item = props.items[index]
  emit('move', index, step < 0 ? index - 1 : index + 2)
  await nextTick()
  const at = props.items.indexOf(item)
  const items = list.value?.querySelectorAll<HTMLElement>(':scope > [data-test="zone-item"]')
  items?.[at >= 0 ? at : index]?.focus()
}

function onDragLeave(event: DragEvent): void {
  const to = event.relatedTarget
  if (!(to instanceof Node) || !(event.currentTarget as HTMLElement).contains(to)) over.value = null
}
</script>

<template>
  <div
    class="channel-zone"
    :class="{ 'is-over': over !== null }"
    :data-test="`zone-${zone}`"
    @dragover="onDragOver($event, items.length)"
    @dragleave="onDragLeave"
    @drop="onDrop($event, undefined)"
  >
    <div class="channel-zone__top">
      <div class="channel-zone__header">
        {{ label }}
      </div>
      <span
        v-if="zone === 'filters' && items.length > 1"
        class="channel-zone__and-hint"
        data-test="filter-and-hint"
      >全部满足（AND）</span>
    </div>
    <p
      v-for="issue in zoneIssues"
      :key="issue.path + issue.reason"
      class="channel-zone__issue"
      data-test="zone-issue"
    >
      {{ issue.message }}
    </p>
    <ul
      ref="list"
      class="channel-zone__list"
      :aria-label="label"
    >
      <li
        v-for="(item, i) in items"
        :key="`${i}:${item.fieldId}`"
        class="channel-zone__item"
        :class="{ 'is-before': over === i, 'has-issue': itemIssues.has(i) }"
        tabindex="0"
        :draggable="!readonly"
        data-test="zone-item"
        :data-field-id="item.fieldId"
        :aria-label="`${fieldName(item)}，Alt+↑/↓ 调整顺序`"
        @dragstart.stop="onItemDragStart($event, i)"
        @dragend="emit('dragend')"
        @dragover.stop="onDragOver($event, i)"
        @drop.stop="onDrop($event, i)"
        @keydown.alt.up.prevent="onMoveKey(i, -1)"
        @keydown.alt.down.prevent="onMoveKey(i, 1)"
      >
        <div class="channel-zone__row">
          <span
            v-if="dataTypeOf(item)"
            class="channel-zone__type"
            :title="DATA_TYPE_LABELS[dataTypeOf(item)!]"
          >{{ DATA_TYPE_ICONS[dataTypeOf(item)!] }}</span>
          <span
            class="channel-zone__name"
            data-test="zone-item-name"
          >{{ fieldName(item) }}</span>
          <el-select
            v-if="isMeasure(item)"
            class="channel-zone__select"
            size="small"
            :disabled="readonly"
            :model-value="item.aggregation"
            :aria-label="`${fieldName(item)}的聚合方式`"
            data-test="aggregation-select"
            @update:model-value="(v: Aggregation) => emit('aggregation', i, v)"
          >
            <el-option
              v-for="opt in aggregationOptions(item, i)"
              :key="opt.value"
              :data-test="`agg-${opt.value}`"
              :value="opt.value"
              :label="AGGREGATION_LABELS[opt.value]"
              :disabled="opt.disabled"
            />
          </el-select>
          <el-select
            v-else-if="isDimension(item) && grainOptions(item).length > 0"
            class="channel-zone__select"
            size="small"
            clearable
            :disabled="readonly"
            placeholder="原值"
            :model-value="item.timeGrain ?? ''"
            :aria-label="`${fieldName(item)}的时间粒度`"
            data-test="time-grain-select"
            @update:model-value="(v: TimeGrain | '') => emit('timeGrain', i, v || null)"
          >
            <el-option
              v-for="grain in grainOptions(item)"
              :key="grain"
              :data-test="`grain-${grain}`"
              :value="grain"
              :label="TIME_GRAIN_LABELS[grain]"
            />
          </el-select>
          <el-button
            v-if="!readonly"
            link
            size="small"
            class="channel-zone__remove"
            :aria-label="`移除${fieldName(item)}`"
            data-test="zone-item-remove"
            @click="emit('remove', i)"
          >
            ✕
          </el-button>
        </div>
        <filter-control
          v-if="isFilter(item)"
          :filter="item"
          :field="fieldsById.get(item.fieldId)"
          :dataset-id="datasetId"
          :readonly="readonly"
          @operator="(op) => emit('filterOperator', i, op)"
          @values="(vals) => emit('filterValues', i, vals)"
        />
        <p
          v-for="issue in itemIssues.get(i) ?? []"
          :key="issue.path + issue.reason"
          class="channel-zone__issue"
          data-test="item-issue"
        >
          {{ issue.message }}
        </p>
      </li>
    </ul>
    <p
      v-if="items.length === 0"
      class="channel-zone__placeholder"
      data-test="zone-placeholder"
    >
      把字段拖到这里，或用字段右侧的菜单添加到{{ label }}
    </p>
  </div>
</template>

<style scoped>
.channel-zone {
  min-height: 64px;
  padding: 8px;
  border: 1px dashed var(--el-border-color);
  border-radius: 4px;
}

.channel-zone.is-over {
  border-color: var(--el-color-primary);
  background: var(--el-color-primary-light-9);
}

.channel-zone__top {
  display: flex;
  align-items: baseline;
  justify-content: space-between;
  gap: 8px;
  margin-bottom: 6px;
}

.channel-zone__header {
  font-size: 13px;
  font-weight: 600;
}

.channel-zone__and-hint {
  font-size: 11px;
  font-weight: 400;
  color: var(--el-text-color-secondary);
}

.channel-zone__list {
  display: flex;
  flex-direction: column;
  gap: 4px;
  margin: 0;
  padding: 0;
  list-style: none;
}

.channel-zone__item {
  padding: 4px 6px;
  border: 1px solid var(--el-border-color-lighter);
  border-radius: 4px;
  background: var(--el-bg-color);
  cursor: grab;
}

.channel-zone__item.is-before {
  box-shadow: inset 0 2px 0 var(--el-color-primary);
}

.channel-zone__item.has-issue {
  border-color: var(--el-color-danger-light-5);
}

.channel-zone__row {
  display: flex;
  align-items: center;
  gap: 6px;
}

.channel-zone__type {
  flex: none;
  min-width: 28px;
  font-size: 11px;
  text-align: center;
  color: var(--el-text-color-secondary);
}

.channel-zone__name {
  flex: 1;
  min-width: 0;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.channel-zone__select {
  flex: none;
  width: 110px;
}

.channel-zone__issue {
  margin: 2px 0 0;
  font-size: 12px;
  color: var(--el-color-danger);
}

.channel-zone__placeholder {
  margin: 4px 0;
  font-size: 12px;
  color: var(--el-text-color-placeholder);
}
</style>
