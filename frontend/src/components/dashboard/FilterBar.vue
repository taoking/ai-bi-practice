<script setup lang="ts">
// Global filter bar displayed at the top of a dashboard (PRD US-63, US-35).
// - SELECT filters load candidates via `GET /api/dashboards/{id}/filters/{filterId}/values`
//   with debounced remote search, AbortController cancellation and `truncated` notice.
// - DATE_RANGE filters offer start/end date pickers (both ends inclusive, either end optional).
// - "重置" restores each filter's `defaultValues`; runtime values live only in memory (no URL sync).
import { computed, onBeforeUnmount, reactive, watch } from 'vue'
import { ElButton, ElDatePicker, ElOption, ElSelect } from 'element-plus'
import { listDashboardFilterValues } from '../../api/endpoints/dashboards'
import { isAbortError, isApiError, notFoundResourceType } from '../../api/errors'
import type { CellValue, DashboardFilter, DashboardFilterId, Id, ScalarValue } from '../../api/types'
import { describeCandidateError } from '../../utils/candidateError'
import { isResourceNotVisible } from '../../utils/visibility'
import type { ChartError } from '../chart/ChartContainer.vue'
import ErrorNotice from '../common/ErrorNotice.vue'
import {
  areFilterValuesEqual,
  formatFilterOptionLabel,
  initialFilterValueMap,
  normalizeFilterValues,
} from './filters'

const SEARCH_DEBOUNCE_MS = 250
const MAX_VALUES_Q = 64

interface CandidateState {
  values: ScalarValue[]
  loading: boolean
  truncated: boolean
  error: ChartError | null
  loaded: boolean
  lastQuery: string
}

const props = withDefaults(
  defineProps<{
    dashboardId: Id
    filters: DashboardFilter[]
    modelValue: ReadonlyMap<DashboardFilterId, CellValue[]>
    editable?: boolean
  }>(),
  { editable: false },
)

const emit = defineEmits<{
  'update:modelValue': [values: Map<DashboardFilterId, CellValue[]>]
  change: [changedFilterIds: DashboardFilterId[]]
  'stale-filter': [filterId: DashboardFilterId]
  /** No values: the user may see no chart the filter acts on, or not the dashboard any more. */
  'not-visible': []
  configure: []
}>()

const candidateStates = reactive(new Map<DashboardFilterId, CandidateState>())
const dateRangeErrors = reactive(new Map<DashboardFilterId, string>())
const dateDrafts = reactive(new Map<DashboardFilterId, { start: string; end: string }>())
const controllers = new Map<DashboardFilterId, AbortController>()
const timers = new Map<DashboardFilterId, ReturnType<typeof setTimeout>>()

function ensureState(filterId: DashboardFilterId): CandidateState {
  const existing = candidateStates.get(filterId)
  if (existing) return existing
  const state = reactive<CandidateState>({
    values: [],
    loading: false,
    truncated: false,
    error: null,
    loaded: false,
    lastQuery: '',
  })
  candidateStates.set(filterId, state)
  return state
}

function cancelFetch(filterId: DashboardFilterId): void {
  const timer = timers.get(filterId)
  if (timer !== undefined) {
    clearTimeout(timer)
    timers.delete(filterId)
  }
  controllers.get(filterId)?.abort()
  controllers.delete(filterId)
  const state = candidateStates.get(filterId)
  if (state) state.loading = false
}

function clearAllFetches(): void {
  for (const id of [...timers.keys(), ...controllers.keys()]) {
    cancelFetch(id)
  }
}

onBeforeUnmount(() => clearAllFetches())

// Sync DATE_RANGE local drafts whenever filters or modelValue change externally (e.g. reset / reload).
watch(
  () => [props.filters, props.modelValue] as const,
  ([filters, valMap], previous) => {
    const filtersById = new Map(filters.map((filter) => [filter.id, filter]))
    for (const oldFilter of previous?.[0] ?? []) {
      const next = filtersById.get(oldFilter.id)
      if (next?.datasetId === oldFilter.datasetId && next.fieldId === oldFilter.fieldId && next.type === oldFilter.type) continue
      cancelFetch(oldFilter.id)
      candidateStates.delete(oldFilter.id)
      dateRangeErrors.delete(oldFilter.id)
      dateDrafts.delete(oldFilter.id)
    }
    for (const f of filters) {
      if (f.type === 'DATE_RANGE') {
        const vals = valMap.get(f.id) ?? []
        const start = typeof vals[0] === 'string' ? vals[0] : ''
        const end = typeof vals[1] === 'string' ? vals[1] : ''
        const current = dateDrafts.get(f.id)
        if (!current || (!dateRangeErrors.has(f.id) && (current.start !== start || current.end !== end))) {
          dateDrafts.set(f.id, { start, end })
        }
      }
    }
  },
  { immediate: true, deep: true },
)

async function fetchCandidates(filter: DashboardFilter, q: string): Promise<void> {
  if (filter.type !== 'SELECT') return
  cancelFetch(filter.id)
  const state = ensureState(filter.id)
  const c = new AbortController()
  controllers.set(filter.id, c)
  state.loading = true
  state.error = null
  try {
    const res = await listDashboardFilterValues(
      props.dashboardId,
      filter.id,
      q ? { q } : {},
      c.signal,
    )
    if (controllers.get(filter.id) !== c) return
    const seen = new Set<ScalarValue>()
    const deduped: ScalarValue[] = []
    for (const v of res.values) {
      if (!seen.has(v)) {
        seen.add(v)
        deduped.push(v)
      }
    }
    state.values = deduped
    state.truncated = res.truncated
    state.loaded = true
    state.lastQuery = q
  } catch (e) {
    if (controllers.get(filter.id) !== c || isAbortError(e)) return
    if (isApiError(e) && notFoundResourceType(e) === 'DASHBOARD_FILTER') {
      emit('stale-filter', filter.id)
      return
    }
    state.error = describeCandidateError(e)
    if (isResourceNotVisible(e)) emit('not-visible')
  } finally {
    if (controllers.get(filter.id) === c) {
      state.loading = false
      controllers.delete(filter.id)
    }
  }
}

function onDropdownVisibleChange(filter: DashboardFilter, visible: boolean): void {
  if (!visible) return
  const state = ensureState(filter.id)
  if (!state.loaded || state.lastQuery !== '') {
    void fetchCandidates(filter, '')
  }
}

function onCandidateSearch(filter: DashboardFilter, raw: string): void {
  const existing = timers.get(filter.id)
  if (existing !== undefined) clearTimeout(existing)
  const q = raw.trim().slice(0, MAX_VALUES_Q)
  const timer = setTimeout(() => {
    timers.delete(filter.id)
    void fetchCandidates(filter, q)
  }, SEARCH_DEBOUNCE_MS)
  timers.set(filter.id, timer)
}

function optionsFor(filter: DashboardFilter): ScalarValue[] {
  const state = candidateStates.get(filter.id)
  const current = props.modelValue.get(filter.id) ?? []
  const seen = new Set<ScalarValue>()
  const out: ScalarValue[] = []
  for (const v of state?.values ?? []) {
    if (!seen.has(v)) {
      seen.add(v)
      out.push(v)
    }
  }
  for (const v of current) {
    if (v !== null && !seen.has(v)) {
      seen.add(v)
      out.push(v)
    }
  }
  return out
}

function selectModelValue(filter: DashboardFilter): ScalarValue | ScalarValue[] | undefined {
  const vals = (props.modelValue.get(filter.id) ?? []).filter((v): v is ScalarValue => v !== null)
  if (filter.multiple) return vals
  return vals.length > 0 ? vals[0] : undefined
}

function updateOne(filter: DashboardFilter, rawValues: CellValue[]): void {
  const normalized = normalizeFilterValues(filter, rawValues)
  const prev = props.modelValue.get(filter.id) ?? []
  if (areFilterValuesEqual(prev, normalized)) return
  const next = new Map(props.modelValue).set(filter.id, normalized)
  emit('update:modelValue', next)
  emit('change', [filter.id])
}

function onSelectChange(filter: DashboardFilter, val: ScalarValue | ScalarValue[] | null | undefined): void {
  if (filter.multiple) {
    updateOne(filter, Array.isArray(val) ? val : [])
  } else if (Array.isArray(val)) {
    updateOne(filter, val.slice(0, 1))
  } else {
    updateOne(filter, val === undefined || val === null ? [] : [val])
  }
}

function onDateChange(filter: DashboardFilter, which: 'start' | 'end', value: string | null): void {
  const draft = dateDrafts.get(filter.id) ?? { start: '', end: '' }
  draft[which] = value ?? ''
  dateDrafts.set(filter.id, draft)
  if (draft.start && draft.end && draft.start > draft.end) {
    dateRangeErrors.set(filter.id, '开始日期不能晚于结束日期')
    return
  }
  dateRangeErrors.delete(filter.id)
  if (!draft.start && !draft.end) {
    updateOne(filter, [])
  } else {
    updateOne(filter, [draft.start || null, draft.end || null])
  }
}

const canReset = computed(() => {
  const defaults = initialFilterValueMap(props.filters)
  return props.filters.some(
    (f) => dateRangeErrors.has(f.id) || !areFilterValuesEqual(props.modelValue.get(f.id) ?? [], defaults.get(f.id) ?? []),
  )
})

function resetAll(): void {
  const defaults = initialFilterValueMap(props.filters)
  const changedIds: DashboardFilterId[] = []
  for (const f of props.filters) {
    dateRangeErrors.delete(f.id)
    if (f.type === 'DATE_RANGE') {
      const def = defaults.get(f.id) ?? []
      dateDrafts.set(f.id, {
        start: typeof def[0] === 'string' ? def[0] : '',
        end: typeof def[1] === 'string' ? def[1] : '',
      })
    }
    if (!areFilterValuesEqual(props.modelValue.get(f.id) ?? [], defaults.get(f.id) ?? [])) {
      changedIds.push(f.id)
    }
  }
  emit('update:modelValue', defaults)
  if (changedIds.length > 0) {
    emit('change', changedIds)
  }
}
</script>

<template>
  <section
    v-if="filters.length > 0 || editable"
    class="filter-bar"
    data-test="filter-bar"
  >
    <div
      v-if="filters.length > 0"
      class="filter-bar__items"
    >
      <div
        v-for="filter in filters"
        :key="filter.id"
        class="filter-bar__item"
        :data-test="`filter-item-${filter.id}`"
      >
        <label class="filter-bar__label">{{ filter.name }}</label>

        <div
          v-if="filter.type === 'SELECT'"
          class="filter-bar__control"
        >
          <el-select
            class="filter-bar__select"
            size="small"
            clearable
            :empty-values="[null, undefined]"
            :value-on-clear="() => undefined"
            filterable
            :multiple="Boolean(filter.multiple)"
            :collapse-tags="Boolean(filter.multiple)"
            :collapse-tags-tooltip="Boolean(filter.multiple)"
            remote
            :remote-method="(q: string) => onCandidateSearch(filter, q)"
            remote-show-suffix
            :loading="candidateStates.get(filter.id)?.loading ?? false"
            :model-value="selectModelValue(filter)"
            :placeholder="filter.multiple ? '全部（可多选）' : '全部'"
            no-data-text="暂无候选值"
            no-match-text="无匹配候选值"
            :aria-label="filter.name"
            :data-test="`filter-select-${filter.id}`"
            @visible-change="(visible: boolean) => onDropdownVisibleChange(filter, visible)"
            @update:model-value="(val: ScalarValue | ScalarValue[] | null | undefined) => onSelectChange(filter, val)"
          >
            <el-option
              v-for="opt in optionsFor(filter)"
              :key="`${typeof opt}:${String(opt)}`"
              :value="opt"
              :label="formatFilterOptionLabel(opt)"
              :data-test="`filter-option-${filter.id}`"
            />
          </el-select>
          <!-- Error first: a failed search keeps the previous, possibly truncated, list. -->
          <ErrorNotice
            v-if="candidateStates.get(filter.id)?.error"
            class="filter-bar__hint filter-bar__hint--error filter-bar__error"
            :message="candidateStates.get(filter.id)?.error?.message ?? ''"
            :request-id="candidateStates.get(filter.id)?.error?.requestId"
            :data-test="`filter-error-${filter.id}`"
          />
          <span
            v-else-if="candidateStates.get(filter.id)?.truncated"
            class="filter-bar__hint"
            :data-test="`filter-truncated-${filter.id}`"
          >
            候选值过多，仅显示前 {{ candidateStates.get(filter.id)?.values.length }} 项，可输入搜索
          </span>
        </div>

        <div
          v-else
          class="filter-bar__control"
        >
          <div class="filter-bar__dates">
            <el-date-picker
              class="filter-bar__date"
              size="small"
              type="date"
              format="YYYY-MM-DD"
              value-format="YYYY-MM-DD"
              clearable
              placeholder="开始日期"
              :model-value="dateDrafts.get(filter.id)?.start || undefined"
              :aria-label="`${filter.name}开始日期`"
              :data-test="`filter-date-start-${filter.id}`"
              @update:model-value="(v: string | null) => onDateChange(filter, 'start', v)"
            />
            <span class="filter-bar__sep">至</span>
            <el-date-picker
              class="filter-bar__date"
              size="small"
              type="date"
              format="YYYY-MM-DD"
              value-format="YYYY-MM-DD"
              clearable
              placeholder="结束日期"
              :model-value="dateDrafts.get(filter.id)?.end || undefined"
              :aria-label="`${filter.name}结束日期`"
              :data-test="`filter-date-end-${filter.id}`"
              @update:model-value="(v: string | null) => onDateChange(filter, 'end', v)"
            />
          </div>
          <span
            v-if="dateRangeErrors.get(filter.id)"
            class="filter-bar__hint filter-bar__hint--error"
            :data-test="`filter-date-error-${filter.id}`"
          >
            {{ dateRangeErrors.get(filter.id) }}
          </span>
        </div>
      </div>
    </div>
    <span
      v-else
      class="filter-bar__empty"
      data-test="filter-bar-empty"
    >
      暂无全局筛选器
    </span>

    <div class="filter-bar__actions">
      <el-button
        v-if="filters.length > 0"
        size="small"
        :disabled="!canReset"
        data-test="filter-bar-reset"
        @click="resetAll"
      >
        重置
      </el-button>
      <el-button
        v-if="editable"
        size="small"
        data-test="filter-bar-configure"
        @click="emit('configure')"
      >
        配置筛选器（{{ filters.length }}/10）
      </el-button>
    </div>
  </section>
</template>

<style scoped>
.filter-bar {
  display: flex;
  flex-wrap: wrap;
  align-items: flex-start;
  justify-content: space-between;
  gap: 12px;
  padding: 12px 14px;
  border: 1px solid var(--el-border-color-lighter);
  border-radius: 6px;
  background: var(--el-bg-color);
}

.filter-bar__items {
  display: flex;
  flex: 1;
  flex-wrap: wrap;
  align-items: flex-start;
  gap: 12px 18px;
  min-width: 0;
}

.filter-bar__item {
  display: flex;
  align-items: flex-start;
  gap: 8px;
}

.filter-bar__label {
  flex: none;
  line-height: 24px;
  font-size: 13px;
  color: var(--el-text-color-regular);
  white-space: nowrap;
}

.filter-bar__control {
  display: flex;
  flex-direction: column;
  gap: 2px;
}

.filter-bar__select {
  width: 210px;
}

.filter-bar__dates {
  display: flex;
  align-items: center;
  gap: 6px;
}

.filter-bar__date {
  width: 140px;
}

.filter-bar__sep {
  font-size: 12px;
  color: var(--el-text-color-secondary);
}

.filter-bar__hint {
  font-size: 11px;
  line-height: 1.4;
  color: var(--el-text-color-secondary);
}

.filter-bar__hint--error {
  color: var(--el-color-danger);
}

.filter-bar__error {
  max-width: 360px;
  overflow-wrap: anywhere;
}

.filter-bar__empty {
  line-height: 24px;
  font-size: 13px;
  color: var(--el-text-color-secondary);
}

.filter-bar__actions {
  display: flex;
  flex: none;
  align-items: center;
  gap: 8px;
}
</style>
