<script setup lang="ts">
// Lets the owner decide whether clicking a chart filters the others (PRD US-64, 架构 §3.4). Open while
// `chart` is set. Changes go to the dashboard draft at once and take effect when it is saved.
// - `fields` are what the owner agreed to: taken from the chart when turned on, and changed again
//   only by "按当前维度重新开启". Everything the dialog shows must match what would be saved.
// - Reading the chart's dataset gives the names of fields that left the chart, and tells whether the user
//   may use its datasource (US-95, 架构 §3.6). If not, no fields can be opened, but what the saved
//   dashboard has can be turned off and on again, and charts can be excluded.
import { computed, onBeforeUnmount, ref, shallowRef, watch } from 'vue'
import { ElAlert, ElButton, ElCheckbox, ElCheckboxGroup, ElDialog, ElSwitch } from 'element-plus'
import { getDataset } from '../../api/endpoints/datasets'
import { isAbortError } from '../../api/errors'
import type { DashboardChartSummary, DashboardCrossFilter, DatasetField, Dimension, Id } from '../../api/types'
import { chartTypes } from '../../charts/index'
import { isNotGranted } from '../../utils/datasourceAccess'
import NotGrantedNotice from '../common/NotGrantedNotice.vue'
import { isChartHidden } from './access'
import { cloneCrossFilter, describeField, sameFields, type ChartFrame } from './crossFilters'

const props = defineProps<{
  chart: DashboardChartSummary | null
  crossFilter: DashboardCrossFilter | null
  /** What the saved dashboard has for this chart. */
  savedCrossFilter: DashboardCrossFilter | null
  /** What the chart's card shows; `null` while it has no data. */
  frame: ChartFrame | null
  /** Every chart in the draft layout. */
  charts: readonly DashboardChartSummary[]
}>()

const emit = defineEmits<{
  update: [crossFilter: DashboardCrossFilter | null]
  close: []
}>()

/** The fields a click on the chart gives now; `null` while unknown. */
const available = computed<Dimension[] | null>(() => {
  if (!props.frame) return null
  const { spec, result } = props.frame
  return chartTypes.has(spec.chartType) ? chartTypes.crossFilterFields(spec, result) : []
})

/** Why the chart cannot be a source now; `null` when it can. */
const unavailableReason = computed<string | null>(() => {
  if (!props.frame) return '图表还没有取到数据，取到后才能开启'
  if (available.value && available.value.length > 0) return null
  const { spec, result } = props.frame
  if (!chartTypes.has(spec.chartType)) return '这种图表不能作为联动的来源'
  const type = chartTypes.get(spec.chartType)
  if (!type.crossFilter) return `${type.label}不能作为联动的来源`
  return result.columns.some((c) => c.kind === 'DIMENSION' || c.kind === 'SERIES')
    ? '图表的维度都不能点击：小数字段、没有时间粒度的日期时间字段不支持联动'
    : '图表没有维度（例如明细表的明细模式），不能作为联动的来源'
})

/** Stopped by a change of the chart's dimensions, or about to be: the card may know before the dashboard. */
const outdated = computed(() => {
  const config = props.crossFilter
  if (!config) return false
  return Boolean(config.stale) || (available.value !== null && !sameFields(available.value, config.fields))
})

// ---- Dataset: field names and the usage grant ----

const notGranted = ref(false)
const datasetFields = shallowRef<readonly DatasetField[]>([])
let datasetController: AbortController | null = null

const fieldNames = computed(() => {
  const names = new Map<Id, string>(datasetFields.value.map((f) => [f.id, f.displayName]))
  for (const c of props.frame?.result.columns ?? []) if (c.fieldId != null) names.set(c.fieldId, c.label)
  return names
})

const describe = (fields: readonly Dimension[]): string =>
  fields.map((f) => describeField(f, fieldNames.value.get(f.fieldId))).join('、')

async function loadDataset(datasetId: Id): Promise<void> {
  const c = new AbortController()
  datasetController = c
  try {
    const dataset = await getDataset(datasetId, c.signal)
    if (datasetController === c) datasetFields.value = dataset.fields
  } catch (e) {
    if (datasetController !== c || isAbortError(e)) return
    // In both cases the names are missing: the fields are shown by ID.
    if (isNotGranted(e)) notGranted.value = true
    else console.error('loading field names failed', e)
  }
}

function abort(): void {
  datasetController?.abort()
  datasetController = null
}

watch(
  () => props.chart?.datasetId ?? null,
  (datasetId) => {
    abort()
    datasetFields.value = []
    notGranted.value = false
    if (datasetId !== null) void loadDataset(datasetId)
  },
  { immediate: true },
)

onBeforeUnmount(abort)

// ---- Changes ----

/** The other charts on the same dataset: those a click can filter. */
const targets = computed(() =>
  props.charts.filter((c) => c.id !== props.chart?.id && c.datasetId === props.chart?.datasetId),
)

const includedIds = computed<Id[]>({
  get() {
    const excluded = props.crossFilter?.excludedChartIds ?? []
    return targets.value.filter((c) => !excluded.includes(c.id)).map((c) => c.id)
  },
  set(checked) {
    if (!props.crossFilter) return
    const targetIds = targets.value.map((c) => c.id)
    emit('update', {
      ...props.crossFilter,
      excludedChartIds: [
        ...(props.crossFilter.excludedChartIds ?? []).filter((id) => !targetIds.includes(id)),
        ...targetIds.filter((id) => !checked.includes(id)),
      ],
    })
  },
})

/** Without a grant, only what is already saved can be turned on. */
const canTurnOn = computed(() =>
  notGranted.value ? props.savedCrossFilter !== null : unavailableReason.value === null,
)

/** The fields that are open, or that turning on would open. */
const shownFields = computed<readonly Dimension[]>(
  () => props.crossFilter?.fields ?? (notGranted.value ? props.savedCrossFilter?.fields : null) ?? available.value ?? [],
)

/** Excluded charts the user may not see: nobody could exclude them again here (US-98). */
function hiddenExcludedIds(): Id[] {
  const hidden = new Set(props.charts.filter(isChartHidden).map((c) => c.id))
  return (props.savedCrossFilter?.excludedChartIds ?? []).filter((id) => hidden.has(id))
}

function onToggle(on: boolean): void {
  if (!on) emit('update', null)
  else if (notGranted.value) {
    if (props.savedCrossFilter) emit('update', cloneCrossFilter(props.savedCrossFilter))
  } else if (available.value?.length) emit('update', { fields: available.value, excludedChartIds: hiddenExcludedIds() })
}

function reopen(): void {
  if (!available.value?.length) return
  emit('update', { fields: available.value, excludedChartIds: props.crossFilter?.excludedChartIds ?? [] })
}
</script>

<template>
  <el-dialog
    :model-value="chart !== null"
    :title="chart ? `联动 · ${chart.name}` : '联动'"
    width="min(560px, 92vw)"
    append-to-body
    data-test="cross-filter-dialog"
    @update:model-value="(open: boolean) => !open && emit('close')"
  >
    <div
      v-if="chart"
      class="cross-filter"
    >
      <not-granted-notice v-if="notGranted">
        不能开启新的联动，也不能改联动字段。关闭联动和取消勾选图表不受影响。
      </not-granted-notice>
      <div class="cross-filter__row">
        <el-switch
          :model-value="crossFilter !== null"
          :disabled="crossFilter === null && !canTurnOn"
          aria-label="联动"
          data-test="cross-filter-switch"
          @update:model-value="(on: string | number | boolean) => onToggle(Boolean(on))"
        />
        <span>点击这张图表，筛选其他图表</span>
      </div>
      <p
        v-if="crossFilter === null && !canTurnOn && unavailableReason !== null"
        class="cross-filter__hint"
        data-test="cross-filter-unavailable"
      >
        {{ unavailableReason }}
      </p>
      <p
        v-else-if="!outdated"
        class="cross-filter__hint"
        data-test="cross-filter-fields"
      >
        {{ crossFilter ? '查看者能按这些字段过滤其他图表' : '开启后，查看者能按这些字段过滤其他图表' }}：{{ describe(shownFields) }}
      </p>

      <el-alert
        v-if="crossFilter && outdated"
        type="warning"
        :closable="false"
        show-icon
        title="联动已停用，图表的维度有改动"
        data-test="cross-filter-outdated"
      >
        <p
          class="cross-filter__line"
          data-test="cross-filter-old-fields"
        >
          原来的维度：{{ describe(crossFilter.fields) }}
        </p>
        <p
          class="cross-filter__line"
          data-test="cross-filter-new-fields"
        >
          现在的维度：{{ unavailableReason ?? describe(available ?? []) }}
        </p>
        <el-button
          size="small"
          :disabled="unavailableReason !== null || notGranted"
          data-test="cross-filter-reopen"
          @click="reopen"
        >
          按当前维度重新开启
        </el-button>
      </el-alert>

      <template v-if="crossFilter">
        <div class="cross-filter__label">
          作用图表范围
        </div>
        <el-checkbox-group
          v-if="targets.length > 0"
          v-model="includedIds"
          data-test="cross-filter-targets"
        >
          <el-checkbox
            v-for="c in targets"
            :key="c.id"
            :value="c.id"
            :data-test="`cross-filter-target-${c.id}`"
          >
            {{ c.name }}
          </el-checkbox>
        </el-checkbox-group>
        <p
          class="cross-filter__hint"
          data-test="cross-filter-scope-hint"
        >
          {{
            targets.length > 0
              ? '默认作用于使用同一数据集的全部其他图表，可以取消勾选个别图表。'
              : '当前没有使用同一数据集的其他图表，以后添加的会自动生效。'
          }}
        </p>
      </template>
    </div>

    <template #footer>
      <span class="cross-filter__footer-hint">保存仪表盘后生效</span>
      <el-button
        type="primary"
        data-test="cross-filter-close"
        @click="emit('close')"
      >
        完成
      </el-button>
    </template>
  </el-dialog>
</template>

<style scoped>
.cross-filter {
  display: flex;
  flex-direction: column;
  gap: 10px;
}

.cross-filter__row {
  display: flex;
  align-items: center;
  gap: 10px;
}

.cross-filter__label {
  margin-top: 6px;
  color: var(--el-text-color-regular);
}

.cross-filter__hint,
.cross-filter__line {
  margin: 0;
  overflow-wrap: anywhere;
}

.cross-filter__line {
  margin-bottom: 4px;
}

.cross-filter__hint,
.cross-filter__footer-hint {
  font-size: 12px;
  color: var(--el-text-color-secondary);
}

.cross-filter__footer-hint {
  margin-right: 12px;
}
</style>
