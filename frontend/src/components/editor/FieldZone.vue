<script setup lang="ts">
// The chart editor's field zone (PRD US-48): the field list on the left, the zones on the right —
// the chart type's channels (`zones`, from the registry's `ChannelDef`s) and "筛选"; without
// `zones`, "维度", "度量" and "筛选". v-model is the channel and filter parts of the spec; every
// change is checked with the rest of the spec through the chart type registry
// (`chartTypes.validate`) and the issues are shown where they belong and emitted as `issues`.
// The chart editor (#146) feeds it the fields of GET /api/datasets/{id}.
import { computed, ref, watch } from 'vue'
import { ElMessage } from 'element-plus'
import type { Aggregation, ChartType, DatasetField, FilterOperator, ScalarValue, TimeGrain } from '../../api/types'
import { chartTypes, type ChartTypeRegistry } from '../../charts/index'
import type { SpecIssue } from '../../spec/validate'
import ChannelZone from './ChannelZone.vue'
import FieldPanel from './FieldPanel.vue'
import {
  addField,
  DEFAULT_ZONES,
  isDimensionZone,
  itemsOf,
  moveBetweenZones,
  moveItem,
  placeIssues,
  removeItem,
  setAggregation,
  setFilterOperator,
  setFilterValues,
  setTimeGrain,
  validateFieldZone,
  type DragSource,
  type EditResult,
  type FieldZoneValue,
  type ZoneDef,
  type ZoneKey,
} from './fieldZoneState'

const props = withDefaults(
  defineProps<{
    modelValue: FieldZoneValue
    /** All fields of the dataset, hidden ones included (the list leaves them out). */
    fields: readonly DatasetField[]
    datasetId: number
    chartType: ChartType
    /** The rest of the spec (e.g. `mode`, `sorts`, `limit`), checked together with the field zone. */
    specRest?: Readonly<Record<string, unknown>>
    /** Defaults to the app's registry; tests and previews may pass their own. */
    registry?: ChartTypeRegistry
    maxRows?: number
    /** The zones shown, in order; the editor passes the chart type's channels plus "筛选". */
    zones?: readonly ZoneDef[]
    /** Read-only view (e.g. non-owner EDITOR opening `/charts/:id/edit`). */
    readonly?: boolean
  }>(),
  { specRest: undefined, registry: () => chartTypes, maxRows: undefined, zones: () => DEFAULT_ZONES, readonly: false },
)

const emit = defineEmits<{
  'update:modelValue': [value: FieldZoneValue]
  /** The spec's issues after each change (and once on mount); `[]` = valid. */
  issues: [issues: SpecIssue[]]
}>()

const fieldsById = computed(() => new Map(props.fields.map((f) => [f.id, f])))

const issues = computed(() =>
  validateFieldZone(props.modelValue, {
    registry: props.registry,
    chartType: props.chartType,
    datasetId: props.datasetId,
    fields: props.fields,
    specRest: props.specRest,
    maxRows: props.maxRows,
  }),
)
const placed = computed(() => placeIssues(issues.value))

watch(issues, (list) => emit('issues', list), { immediate: true })

const drag = ref<DragSource | null>(null)

function update(value: FieldZoneValue): void {
  if (props.readonly) return
  if (value !== props.modelValue) emit('update:modelValue', value)
}

function apply(result: EditResult): void {
  if (result.ok) update(result.value)
  else ElMessage.warning(result.reason)
}

function add(fieldId: number, zone: ZoneKey, before?: number): void {
  const field = fieldsById.value.get(fieldId)
  if (field) apply(addField(props.modelValue, field, zone, before, props.zones))
}

function onDrop(zone: ZoneKey, before: number | undefined): void {
  const source = drag.value
  drag.value = null
  if (!source) return
  if (source.kind === 'field') {
    add(source.fieldId, zone, before)
    return
  }
  const item = itemsOf(props.modelValue, source.zone)[source.index]
  if (!item) return
  if (source.zone === zone) {
    update(moveItem(props.modelValue, zone, source.index, before ?? itemsOf(props.modelValue, zone).length))
    return
  }
  const field = fieldsById.value.get(item.fieldId)
  if (!field) {
    ElMessage.warning('这个字段已不在数据集里，不能移到别的区')
    return
  }
  apply(moveBetweenZones(props.modelValue, source.zone, source.index, zone, before, field, props.zones))
}

function onTimeGrain(zone: ZoneKey, index: number, grain: TimeGrain | null): void {
  if (isDimensionZone(zone)) update(setTimeGrain(props.modelValue, index, grain, zone))
}
</script>

<template>
  <div
    class="field-zone"
    data-test="field-zone"
  >
    <field-panel
      class="field-zone__panel"
      :fields="fields"
      :zones="zones"
      :readonly="readonly"
      @add="(fieldId, zone) => add(fieldId, zone)"
      @dragstart="(fieldId) => (drag = { kind: 'field', fieldId })"
      @dragend="drag = null"
    />
    <div class="field-zone__zones">
      <ul
        v-if="placed.other.length > 0"
        class="field-zone__issues"
        data-test="spec-issues"
      >
        <li
          v-for="issue in placed.other"
          :key="issue.path + issue.reason"
          data-test="spec-issue"
        >
          {{ issue.message }}
        </li>
      </ul>
      <channel-zone
        v-for="z in zones"
        :key="z.key"
        :zone="z.key"
        :label="z.label"
        :items="itemsOf(modelValue, z.key)"
        :fields-by-id="fieldsById"
        :dataset-id="datasetId"
        :dragging="drag !== null"
        :readonly="readonly"
        :zone-issues="placed.zones[z.key]"
        :item-issues="placed.items[z.key]"
        @drop="(before) => onDrop(z.key, before)"
        @item-dragstart="(index) => (drag = { kind: 'item', zone: z.key, index })"
        @dragend="drag = null"
        @remove="(index) => update(removeItem(modelValue, z.key, index))"
        @move="(from, before) => update(moveItem(modelValue, z.key, from, before))"
        @aggregation="(index, agg: Aggregation) => update(setAggregation(modelValue, index, agg))"
        @time-grain="(index, grain: TimeGrain | null) => onTimeGrain(z.key, index, grain)"
        @filter-operator="(index, op: FilterOperator) => update(setFilterOperator(modelValue, index, op))"
        @filter-values="(index, vals: ScalarValue[]) => update(setFilterValues(modelValue, index, vals))"
      />
    </div>
  </div>
</template>

<style scoped>
.field-zone {
  display: grid;
  grid-template-columns: 220px minmax(0, 1fr);
  gap: 16px;
  align-items: start;
}

.field-zone__zones {
  display: flex;
  flex-direction: column;
  gap: 12px;
  min-width: 0;
}

.field-zone__issues {
  margin: 0;
  padding: 8px 8px 8px 24px;
  border-radius: 4px;
  font-size: 12px;
  color: var(--el-color-danger);
  background: var(--el-color-danger-light-9);
}
</style>
