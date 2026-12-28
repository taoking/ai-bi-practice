<script setup lang="ts">
import { ElButton, ElDialog, ElOption, ElSelect } from 'element-plus'
import { computed, ref, watch } from 'vue'
import type { Dataset, DatasetField, ReportDetailSort, ReportTemplate } from '../../api/types'
import { GRANTED_ONLY_NOTICE, NOT_GRANTED_NOTICE } from '../../utils/datasourceAccess'
import { cellIdAllocator, cellLabel, type CellCoord } from '../gridModel'
import { MAX_SOURCES } from '../sourceLimits'
import {
  AGGREGATION_SHORT_LABELS, allowedAggregationsFor, defaultAggregationFor, generateSourceId,
  isDateField, TIME_GRAIN_SHORT_LABELS, uniqueSourceName, usableReportFields,
} from '../templateOps'
import { useDatasetSearch } from '../useDatasetSearch'
import { buildCrosstab, buildGroupDetail, canShare, type Column, type Group } from './build'

const props = defineProps<{
  cross: boolean
  template: ReportTemplate
  start: CellCoord
  datasetsById: ReadonlyMap<number, Dataset>
  loading: ReadonlySet<number>
  denied: ReadonlySet<number>
}>()
const emit = defineEmits<{
  close: []
  insert: [block: ReportTemplate]
  load: [id: number, force?: boolean]
}>()
const { datasetsLoading, searchDatasets, ensureDatasets, datasetOptions, showGrantedOnly, noDataText } = useDatasetSearch()
const sourceId = ref(props.template.sources[0]?.id ?? '')
const newDatasetId = ref<number>()
const existing = computed(() => props.template.sources.find((s) => s.id === sourceId.value))
const datasetId = computed(() => existing.value?.datasetId ?? newDatasetId.value)
const dataset = computed(() => datasetId.value ? props.datasetsById.get(datasetId.value) : undefined)
const fields = computed(() => usableReportFields(dataset.value?.fields ?? []))
const byId = computed(() => new Map(fields.value.map((f) => [f.id, f])))
const detail = ref(!props.cross)
const rows = ref<Group[]>([])
const columns = ref<Group[]>([])
const metrics = ref<Column[]>([])
const sorts = ref<ReportDetailSort[]>([])
const subtotals = ref(true)
const total = ref(true)
const rowTotals = ref(true)
const removedShare = ref(false)
const hasSummary = computed(() => metrics.value.some((m) => m.aggregation))
const hasShare = computed(() => metrics.value.some((m) => m.share))
const canSubtotal = computed(() => hasSummary.value && (detail.value || rows.value.length > 1))
const axes = computed(() => [
  { name: '行分组', items: rows.value, max: 3 },
  ...(props.cross ? [{ name: '列分组', items: columns.value, max: 2 }] : []),
])

function group(f: DatasetField): Group {
  return { fieldId: f.id, title: f.displayName, ...(isDateField(f) && { timeGrain: 'DAY' }) }
}

function metric(f: DatasetField, index: number): Column {
  const optional = detail.value && (index === 0 || f.role === 'DIMENSION')
  return { fieldId: f.id, title: f.displayName, aggregation: optional ? undefined : defaultAggregationFor(f) }
}

watch(datasetId, (id) => { if (id) emit('load', id) }, { immediate: true })
watch(fields, (list) => {
  removedShare.value = false
  if (!list.length) return
  const first = list.find((f) => f.role === 'DIMENSION') ?? list[0]
  rows.value = [group(first)]
  columns.value = [group(list.find(isDateField) ?? first)]
  const measure = list.find((f) => f.role === 'MEASURE') ?? first
  metrics.value = detail.value ? [metric(first, 0), metric(measure, 1)] : [metric(measure, 0)]
  sorts.value = [{ fieldId: first.id, direction: 'ASC' }]
}, { immediate: true })

function normalizeColumns() {
  removedShare.value = detail.value && !!metrics.value[0]?.share
  metrics.value.forEach((m, i) => {
    if (detail.value && !i) m.aggregation = undefined
    if (!detail.value && !m.aggregation) m.aggregation = defaultAggregationFor(byId.value.get(m.fieldId))
    if (!canShare(m.aggregation, detail.value)) m.share = false
  })
}

function addSort() {
  const field = fields.value.find((f) => !sorts.value.some((s) => s.fieldId === f.id))
  if (field) sorts.value.push({ fieldId: field.id, direction: 'ASC' })
}

const duplicateSorts = computed(() => detail.value && new Set(sorts.value.map((s) => s.fieldId)).size !== sorts.value.length)
function insert() {
  if (!dataset.value || !fields.value.length || duplicateSorts.value) return
  const source = existing.value ?? {
    id: generateSourceId(new Set(props.template.sources.map((s) => s.id))),
    name: uniqueSourceName(dataset.value.name, props.template.sources),
    datasetId: dataset.value.id,
  }
  const base = { source, allocate: cellIdAllocator(props.template), subtotals: canSubtotal.value && subtotals.value }
  emit('insert', props.cross ? buildCrosstab({
    ...base, rows: rows.value, columns: columns.value, rowTotals: rowTotals.value, columnTotals: total.value,
    measures: metrics.value.map((m) => ({ ...m, aggregation: m.aggregation! })),
  }) : buildGroupDetail({
    ...base, groups: rows.value, columns: metrics.value, total: total.value,
    detailSorts: detail.value ? sorts.value : undefined,
  }))
}
</script>

<template>
  <el-dialog
    :model-value="true"
    :title="cross ? '插入交叉表' : '插入分组明细'"
    width="min(760px, 94vw)"
    top="6vh"
    append-to-body
    @close="emit('close')"
  >
    <div class="wizard">
      <div class="line">
        <strong>数据来源</strong>
        <select
          v-if="template.sources.length"
          v-model="sourceId"
          aria-label="向导来源"
        >
          <option
            v-for="s in template.sources"
            :key="s.id"
            :value="s.id"
          >
            {{ s.name }}
          </option>
          <option
            value=""
            :disabled="template.sources.length >= MAX_SOURCES"
          >
            新建来源
          </option>
        </select>
        <el-select
          v-if="!existing"
          v-model="newDatasetId"
          filterable
          remote
          :remote-method="searchDatasets"
          :loading="datasetsLoading"
          :no-data-text="noDataText"
          placeholder="搜索并选择数据集"
          aria-label="向导数据集"
          data-test="wizard-dataset"
          @visible-change="(open: boolean) => open && ensureDatasets()"
        >
          <el-option
            v-for="d in datasetOptions(newDatasetId, dataset?.name)"
            :key="d.id"
            :value="d.id"
            :label="d.name"
          />
        </el-select>
      </div>
      <p v-if="!existing && showGrantedOnly">
        {{ GRANTED_ONLY_NOTICE }}
      </p>
      <template v-if="datasetId">
        <p v-if="loading.has(datasetId)">
          正在加载字段…
        </p>
        <p v-else-if="denied.has(datasetId) || !dataset">
          {{ denied.has(datasetId) ? NOT_GRANTED_NOTICE : '字段加载失败' }}
          <el-button
            link
            type="primary"
            @click="emit('load', datasetId, true)"
          >
            重试
          </el-button>
        </p>
        <p v-else-if="!fields.length">
          没有可用字段，请选择其他数据集。
        </p>
        <template v-else>
          <section
            v-for="axis in axes"
            :key="axis.name"
          >
            <div class="line">
              <strong>{{ axis.name }}</strong>
              <el-button
                link
                type="primary"
                :disabled="axis.items.length >= axis.max"
                @click="axis.items.push(group(fields[0]))"
              >
                ＋ 添加{{ axis.name }}
              </el-button>
            </div>
            <div
              v-for="(g, i) in axis.items"
              :key="i"
              class="line"
            >
              <select
                v-model="g.fieldId"
                :aria-label="axis.name + (i + 1)"
                @change="axis.items[i] = group(byId.get(g.fieldId)!)"
              >
                <option
                  v-for="f in fields"
                  :key="f.id"
                  :value="f.id"
                >
                  {{ f.displayName }}
                </option>
              </select>
              <select
                v-if="g.timeGrain"
                v-model="g.timeGrain"
                :aria-label="axis.name + '粒度' + (i + 1)"
              >
                <option
                  v-for="(label, value) in TIME_GRAIN_SHORT_LABELS"
                  :key="value"
                  :value="value"
                >
                  {{ label }}
                </option>
              </select>
              <input
                v-if="axis.items === rows"
                v-model="g.title"
                :aria-label="'行标题' + (i + 1)"
                placeholder="标题"
                maxlength="128"
              >
              <el-button
                link
                :disabled="axis.items.length === 1"
                @click="axis.items.splice(i, 1)"
              >
                移除
              </el-button>
            </div>
          </section>
          <section v-if="!cross">
            <div class="line">
              <label><input
                v-model="detail"
                type="checkbox"
                @change="normalizeColumns"
              > 带明细</label>
              <el-button
                v-if="detail"
                link
                type="primary"
                :disabled="sorts.length >= Math.min(fields.length, 3)"
                @click="addSort"
              >
                ＋ 添加排序
              </el-button>
            </div>
            <template v-if="detail">
              <div
                v-for="(s, i) in sorts"
                :key="i"
                class="line"
              >
                <select
                  v-model="s.fieldId"
                  :aria-label="'排序字段' + (i + 1)"
                >
                  <option
                    v-for="f in fields"
                    :key="f.id"
                    :value="f.id"
                  >
                    {{ f.displayName }}
                  </option>
                </select>
                <select
                  v-model="s.direction"
                  :aria-label="'排序方向' + (i + 1)"
                >
                  <option value="ASC">
                    升序
                  </option>
                  <option value="DESC">
                    降序
                  </option>
                </select>
                <el-button
                  link
                  :disabled="sorts.length === 1"
                  @click="sorts.splice(i, 1)"
                >
                  移除
                </el-button>
              </div>
              <p
                v-if="duplicateSorts"
                role="alert"
              >
                排序字段不能重复
              </p>
            </template>
          </section>
          <section>
            <div class="line">
              <strong>{{ cross ? '指标' : detail ? '明细列与汇总' : '汇总列' }}</strong>
              <el-button
                link
                type="primary"
                :disabled="metrics.length >= (cross ? 5 : 20)"
                @click="metrics.push(metric(fields[0], metrics.length))"
              >
                ＋ 添加{{ cross ? '指标' : '列' }}
              </el-button>
            </div>
            <p v-if="detail">
              第一列留出小计位置，不汇总。其余列的汇总方式用于小计和总计。
            </p>
            <div
              v-for="(m, i) in metrics"
              :key="i"
              class="line"
            >
              <select
                v-model="m.fieldId"
                :aria-label="'字段' + (i + 1)"
                @change="metrics[i] = metric(byId.get(m.fieldId)!, i)"
              >
                <option
                  v-for="f in fields"
                  :key="f.id"
                  :value="f.id"
                >
                  {{ f.displayName }}
                </option>
              </select>
              <input
                v-if="!cross || metrics.length > 1"
                v-model="m.title"
                :aria-label="'标题' + (i + 1)"
                placeholder="标题"
                maxlength="128"
              >
              <select
                v-model="m.aggregation"
                :aria-label="'汇总' + (i + 1)"
                :disabled="detail && !i"
                @change="normalizeColumns"
              >
                <option
                  v-if="detail"
                  :value="undefined"
                >
                  不汇总
                </option>
                <option
                  v-for="a in allowedAggregationsFor(byId.get(m.fieldId))"
                  :key="a"
                  :value="a"
                >
                  {{ AGGREGATION_SHORT_LABELS[a] }}
                </option>
              </select>
              <label v-if="!cross"><input
                v-model="m.share"
                type="checkbox"
                :disabled="!canShare(m.aggregation, detail)"
                :aria-label="'占比' + (i + 1)"
                @change="m.share && (total = true)"
              > 占比</label>
              <el-button
                link
                :disabled="metrics.length === 1"
                @click="metrics.splice(i, 1); normalizeColumns()"
              >
                移除
              </el-button>
              <small v-if="!i && detail && removedShare">带明细时首列不汇总，已取消占比</small>
              <small v-if="detail && m.aggregation === 'COUNT'">带明细时计数列不能计算占比</small>
            </div>
          </section>
          <section class="line">
            <label><input
              :checked="canSubtotal && subtotals"
              type="checkbox"
              :disabled="!canSubtotal"
              @change="subtotals = !subtotals"
            > 小计</label>
            <label><input
              :checked="hasSummary && total"
              type="checkbox"
              :disabled="!hasSummary || hasShare"
              @change="total = !total"
            > {{ cross ? '底部总计' : '总计' }}</label>
            <label v-if="cross"><input
              v-model="rowTotals"
              type="checkbox"
            > 右侧合计</label>
            <span v-if="hasShare">占比要用总计作分母</span>
          </section>
        </template>
      </template>
    </div>
    <template #footer>
      <span class="position">从 {{ cellLabel(start.row, start.column) }} 开始插入</span>
      <el-button @click="emit('close')">
        取消
      </el-button>
      <el-button
        type="primary"
        data-test="wizard-insert"
        :disabled="!fields.length || duplicateSorts || !datasetId || loading.has(datasetId) || denied.has(datasetId)"
        @click="insert"
      >
        插入
      </el-button>
    </template>
  </el-dialog>
</template>

<style scoped>
.wizard { max-height: calc(88vh - 124px); overflow: auto; padding: 2px 10px 2px 2px; }
.line { display: flex; align-items: center; gap: 12px; margin: 6px 0; }
.line > :is(label, strong, small) { flex-shrink: 0; }
section { margin-top: 12px; padding-top: 8px; border-top: 1px solid var(--el-border-color-lighter); }
select, input:not([type]) {
  flex: 1;
  min-width: 0;
  height: 32px;
  border-radius: 4px;
  border: 1px solid var(--el-border-color);
  padding: 0 8px;
  color: inherit;
  background: var(--el-bg-color);
}
select:disabled { color: var(--el-text-color-disabled); background: var(--el-fill-color-light); }
p, small, .position { color: var(--el-text-color-secondary); font-size: 13px; }
p[role="alert"] { color: var(--el-color-danger); }
.position { float: left; line-height: 32px; }
</style>
