<script setup lang="ts">
// Chart-level sort editor (PRD US-52, openapi.yaml `Sort`, R12, R19):
// up to 3 sort keys on any selected dimension, measure, or non-UNKNOWN detail column,
// ascending or descending, with ordering controls and inline validation error display.
// Pivot tables (`SortRule.directionOnly`, US-53): up to 5, dimensions only, and no ordering
// controls, as the keys only set each dimension's direction.
import { computed } from 'vue'
import { ElButton, ElOption, ElRadioButton, ElRadioGroup, ElSelect } from 'element-plus'
import type { ChartSpec, DatasetField, Sort, SortDirection } from '../../api/types'
import { sortRuleOf } from '../../spec/rules'
import type { SpecIssue } from '../../spec/validate'
import { AGGREGATION_LABELS } from './fieldZoneState'
import { sortCandidates, sortKeyOf, type SortCandidate } from './specDraft'

const props = withDefaults(
  defineProps<{
    spec: ChartSpec
    fields: readonly DatasetField[]
    issues?: readonly SpecIssue[]
    readonly?: boolean
  }>(),
  { issues: () => [], readonly: false },
)

const emit = defineEmits<{
  'update:sorts': [sorts: Sort[]]
}>()

const rule = computed(() => sortRuleOf(props.spec.chartType))
const maxSorts = computed(() => rule.value?.max ?? 0)
/** The order of the keys matters, so they can be moved. */
const ordered = computed(() => rule.value?.directionOnly !== true)
const sorts = computed<readonly Sort[]>(() => ('sorts' in props.spec && props.spec.sorts ? props.spec.sorts : []))
const candidates = computed<SortCandidate[]>(() => sortCandidates(props.spec, props.fields))
const candidateMap = computed(() => new Map(candidates.value.map((c) => [c.key, c])))
const fieldsById = computed(() => new Map(props.fields.map((f) => [f.id, f])))

const usedKeys = computed(() => new Set(sorts.value.map(sortKeyOf)))
const nextAvailable = computed(() => candidates.value.find((c) => !usedKeys.value.has(c.key)) ?? null)
const canAdd = computed(() => !props.readonly && sorts.value.length < maxSorts.value && nextAvailable.value !== null)

const zoneIssues = computed(() => props.issues.filter((i) => i.path === 'sorts'))
const itemIssues = computed(() => {
  const map = new Map<number, SpecIssue[]>()
  for (const issue of props.issues) {
    const m = /^sorts\[(\d+)\](?:\.|$)/.exec(issue.path)
    if (!m) continue
    const idx = Number(m[1])
    const list = map.get(idx) ?? []
    list.push(issue)
    map.set(idx, list)
  }
  return map
})

function labelOfMissing(sort: Sort): string {
  const name = fieldsById.value.get(sort.fieldId)?.displayName ?? `字段 ${sort.fieldId}`
  const agg = sort.aggregation ? `（${AGGREGATION_LABELS[sort.aggregation]}）` : ''
  return `${name}${agg}（已失效）`
}

function optionsFor(index: number): { key: string; label: string; disabled: boolean }[] {
  const current = sorts.value[index]
  const currentKey = current ? sortKeyOf(current) : ''
  const otherUsed = new Set(sorts.value.filter((_, i) => i !== index).map(sortKeyOf))
  const list = candidates.value.map((c) => ({
    key: c.key,
    label: c.label,
    disabled: otherUsed.has(c.key),
  }))
  if (current && !candidateMap.value.has(currentKey)) {
    list.unshift({ key: currentKey, label: labelOfMissing(current), disabled: true })
  }
  return list
}

function addSort(): void {
  const candidate = nextAvailable.value
  if (!canAdd.value || !candidate) return
  const next: Sort = candidate.aggregation
    ? { fieldId: candidate.fieldId, aggregation: candidate.aggregation, direction: candidate.defaultDirection }
    : { fieldId: candidate.fieldId, direction: candidate.defaultDirection }
  emit('update:sorts', [...sorts.value, next])
}

function setKey(index: number, key: string): void {
  const candidate = candidateMap.value.get(key)
  if (!candidate) return
  emit(
    'update:sorts',
    sorts.value.map((s, i) => {
      if (i !== index) return s
      return candidate.aggregation
        ? { fieldId: candidate.fieldId, aggregation: candidate.aggregation, direction: s.direction }
        : { fieldId: candidate.fieldId, direction: s.direction }
    }),
  )
}

function setDirection(index: number, direction: SortDirection): void {
  emit(
    'update:sorts',
    sorts.value.map((s, i) => (i === index ? { ...s, direction } : s)),
  )
}

function moveSort(index: number, delta: -1 | 1): void {
  const target = index + delta
  if (target < 0 || target >= sorts.value.length) return
  const next = [...sorts.value]
  const [item] = next.splice(index, 1)
  next.splice(target, 0, item)
  emit('update:sorts', next)
}

function removeSort(index: number): void {
  emit(
    'update:sorts',
    sorts.value.filter((_, i) => i !== index),
  )
}
</script>

<template>
  <div
    class="sort-editor"
    data-test="sort-editor"
  >
    <p
      v-for="issue in zoneIssues"
      :key="issue.path + issue.reason"
      class="sort-editor__issue"
      data-test="sort-zone-issue"
    >
      {{ issue.message }}
    </p>

    <ul
      v-if="sorts.length > 0"
      class="sort-editor__list"
    >
      <li
        v-for="(sort, i) in sorts"
        :key="`${i}:${sortKeyOf(sort)}`"
        class="sort-editor__item"
        :class="{ 'has-issue': itemIssues.has(i) }"
        data-test="sort-item"
      >
        <div class="sort-editor__row">
          <el-select
            class="sort-editor__field"
            size="small"
            :disabled="readonly"
            :model-value="sortKeyOf(sort)"
            :aria-label="`第 ${i + 1} 个排序字段`"
            data-test="sort-field-select"
            @update:model-value="(k: string) => setKey(i, k)"
          >
            <el-option
              v-for="opt in optionsFor(i)"
              :key="opt.key"
              :value="opt.key"
              :label="opt.label"
              :disabled="opt.disabled"
            />
          </el-select>
          <el-radio-group
            size="small"
            :disabled="readonly"
            :model-value="sort.direction"
            :aria-label="`第 ${i + 1} 个排序方向`"
            data-test="sort-dir-group"
            @update:model-value="(d) => setDirection(i, d as SortDirection)"
          >
            <el-radio-button
              value="ASC"
              data-test="sort-dir-ASC"
            >
              升序
            </el-radio-button>
            <el-radio-button
              value="DESC"
              data-test="sort-dir-DESC"
            >
              降序
            </el-radio-button>
          </el-radio-group>
        </div>
        <div
          v-if="!readonly"
          class="sort-editor__controls"
        >
          <el-button
            v-if="ordered && sorts.length > 1"
            link
            size="small"
            :disabled="i === 0"
            aria-label="上移排序"
            data-test="sort-up"
            @click="moveSort(i, -1)"
          >
            ↑
          </el-button>
          <el-button
            v-if="ordered && sorts.length > 1"
            link
            size="small"
            :disabled="i === sorts.length - 1"
            aria-label="下移排序"
            data-test="sort-down"
            @click="moveSort(i, 1)"
          >
            ↓
          </el-button>
          <el-button
            link
            size="small"
            type="danger"
            aria-label="移除排序"
            data-test="sort-remove"
            @click="removeSort(i)"
          >
            移除
          </el-button>
        </div>
        <p
          v-for="issue in itemIssues.get(i) ?? []"
          :key="issue.path + issue.reason"
          class="sort-editor__issue"
          data-test="sort-item-issue"
        >
          {{ issue.message }}
        </p>
      </li>
    </ul>

    <p
      v-else
      class="sort-editor__empty"
      data-test="sort-empty"
    >
      {{ ordered ? '未设置排序，将按默认规则排序' : '未设置的行、列维度都按升序排列' }}
    </p>

    <el-button
      v-if="!readonly"
      size="small"
      :disabled="!canAdd"
      data-test="sort-add"
      @click="addSort"
    >
      添加排序（{{ sorts.length }}/{{ maxSorts }}）
    </el-button>
  </div>
</template>

<style scoped>
.sort-editor {
  display: flex;
  flex-direction: column;
  gap: 6px;
}

.sort-editor__list {
  display: flex;
  flex-direction: column;
  gap: 6px;
  margin: 0;
  padding: 0;
  list-style: none;
}

.sort-editor__item {
  display: flex;
  flex-direction: column;
  gap: 4px;
  padding: 6px;
  border: 1px solid var(--el-border-color-lighter);
  border-radius: 4px;
}

.sort-editor__item.has-issue {
  border-color: var(--el-color-danger-light-5);
}

.sort-editor__row {
  display: flex;
  align-items: center;
  gap: 6px;
}

.sort-editor__field {
  flex: 1;
  min-width: 0;
}

.sort-editor__controls {
  display: flex;
  justify-content: flex-end;
  gap: 4px;
}

.sort-editor__empty {
  margin: 0;
  font-size: 12px;
  color: var(--el-text-color-placeholder);
}

.sort-editor__issue {
  margin: 0;
  font-size: 12px;
  color: var(--el-color-danger);
}
</style>
