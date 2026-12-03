<script setup lang="ts">
// The chart editor's field zone (PRD US-48): the field list on the left, the "维度", "度量" and
// "筛选" zones on the right. v-model is the dimension, measure and filter parts of the spec;
// every change is checked with the rest of the spec through the chart type registry
// (`chartTypes.validate`) and the issues are shown where they belong and emitted as `issues`.
// Sprint 2 feeds it fixed fields (src/test/fixtures/datasets.ts); Sprint 3 the dataset API (CH-02b).
import { computed, ref, watch } from 'vue'
import { ElMessage } from 'element-plus'
import type { Aggregation, ChartType, DatasetField, TimeGrain } from '../../api/types'
import { chartTypes, type ChartTypeRegistry } from '../../charts/index'
import type { SpecIssue } from '../../spec/validate'
import ChannelZone from './ChannelZone.vue'
import FieldPanel from './FieldPanel.vue'
import {
  addField,
  moveBetweenZones,
  moveItem,
  placeIssues,
  removeItem,
  setAggregation,
  setTimeGrain,
  validateFieldZone,
  ZONE_KEYS,
  type DragSource,
  type EditResult,
  type FieldZoneValue,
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
  }>(),
  { specRest: undefined, registry: () => chartTypes, maxRows: undefined },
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
  if (value !== props.modelValue) emit('update:modelValue', value)
}

function apply(result: EditResult): void {
  if (result.ok) update(result.value)
  else ElMessage.warning(result.reason)
}

function add(fieldId: number, zone: ZoneKey, before?: number): void {
  const field = fieldsById.value.get(fieldId)
  if (field) apply(addField(props.modelValue, field, zone, before))
}

function onDrop(zone: ZoneKey, before: number | undefined): void {
  const source = drag.value
  drag.value = null
  if (!source) return
  if (source.kind === 'field') {
    add(source.fieldId, zone, before)
    return
  }
  const item = props.modelValue[source.zone][source.index]
  if (!item) return
  if (source.zone === zone) {
    update(moveItem(props.modelValue, zone, source.index, before ?? props.modelValue[zone].length))
    return
  }
  const field = fieldsById.value.get(item.fieldId)
  if (!field) {
    ElMessage.warning('这个字段已不在数据集里，不能移到别的区')
    return
  }
  apply(moveBetweenZones(props.modelValue, source.zone, source.index, zone, before, field))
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
        v-for="zone in ZONE_KEYS"
        :key="zone"
        :zone="zone"
        :items="modelValue[zone]"
        :fields-by-id="fieldsById"
        :dragging="drag !== null"
        :zone-issues="placed.zones[zone]"
        :item-issues="placed.items[zone]"
        @drop="(before) => onDrop(zone, before)"
        @item-dragstart="(index) => (drag = { kind: 'item', zone, index })"
        @dragend="drag = null"
        @remove="(index) => update(removeItem(modelValue, zone, index))"
        @move="(from, before) => update(moveItem(modelValue, zone, from, before))"
        @aggregation="(index, agg: Aggregation) => update(setAggregation(modelValue, index, agg))"
        @time-grain="(index, grain: TimeGrain | null) => update(setTimeGrain(modelValue, index, grain))"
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
