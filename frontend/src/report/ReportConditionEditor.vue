<script setup lang="ts">
// Conditional formats of the selected cells (#671; PRD US-96, 架构 §2.15.15). Cells of different types take different
// conditions, so they are edited by type. Cells of one type with different conditions are listed as they are; they
// only get the same ones when that is asked for.
import { computed, nextTick, ref, watch } from 'vue'
import { ElButton, ElRadioButton, ElRadioGroup } from 'element-plus'
import type { ReportCell, ReportCondition, ReportProblem, ReportTemplate } from '../api/types'
import { MAX_CELL_CONDITIONS } from './conditionLimits'
import {
  CONDITION_CELL_TYPES,
  conditionCellType,
  conditionPlace,
  conditionSets,
  conditionsOf,
  describeCondition,
  kindsFor,
  newCondition,
  type ConditionCellType,
  type ConditionSet,
} from './conditionOps'
import { cellLabel, type CellCoord } from './gridModel'
import { cellsIn, rangeLabel, type GridRange } from './mergeOps'
import ReportConditionRow from './ReportConditionRow.vue'
import type { DatasetFieldsLookup } from './templateOps'

/** A condition to go to; `index`: `null` for all of the cell. */
export interface LocatedCondition {
  cellId: string
  index: number | null
}

const props = defineProps<{
  template: ReportTemplate
  range: GridRange
  selection: CellCoord
  readonly: boolean
  fieldsLookup: DatasetFieldsLookup
  /** Of saving and of the preview, about any cell. */
  problems: readonly ReportProblem[]
  located: LocatedCondition | null
}>()

const emit = defineEmits<{
  /** `question`: to be asked first, as conditions of other cells go. */
  change: [cellIds: string[], conditions: readonly ReportCondition[], question?: string]
}>()

const MAX_NAMES = 8
function names(cells: readonly ReportCell[]): string {
  const first = cells.slice(0, MAX_NAMES).map((c) => cellLabel(c.row, c.column)).join('、')
  return cells.length > MAX_NAMES ? `${first} 等 ${cells.length} 格` : first
}

const byType = computed(() => {
  const groups = new Map<ConditionCellType, ReportCell[]>()
  for (const cell of cellsIn(props.template, props.range)) {
    const type = conditionCellType(props.template, cell, props.fieldsLookup)
    const group = groups.get(type)
    if (group) group.push(cell)
    else groups.set(type, [cell])
  }
  return groups
})
const scope = computed(() => rangeLabel(props.range))
const picked = ref<ConditionCellType | null>(null)
watch(scope, () => {
  picked.value = null
})
/** What was picked, otherwise the type of the active cell, otherwise the first one that can have conditions. */
const type = computed<ConditionCellType | undefined>(() => {
  if (picked.value && byType.value.has(picked.value)) return picked.value
  const entries = [...byType.value]
  const { row, column } = props.selection
  return (
    entries.find(([, cells]) => cells.some((c) => c.row === row && c.column === column)) ??
    entries.find(([t]) => kindsFor(t).length > 0) ??
    entries[0]
  )?.[0]
})
const cells = computed(() => (type.value && byType.value.get(type.value)) ?? [])
const cellIds = computed(() => cells.value.map((c) => c.id))
const allowed = computed(() => type.value !== undefined && kindsFor(type.value).length > 0)
const sets = computed(() => conditionSets(cells.value))
const conditions = computed(() => (sets.value.length === 1 ? sets.value[0].conditions : []))
const withConditions = computed(() => cells.value.filter((c) => conditionsOf(c).length > 0))

const hints = computed(() => {
  if (type.value === 'text') return ['逐字比较，区分大小写和首尾空格。']
  const list: string[] = []
  if (cells.value.some((c) => c.style?.numberFormat?.type === 'PERCENT')) {
    list.push('百分比格式的格子按原始小数比较：10% 请填 0.1。')
  } else {
    list.push('按实际的值比较，不按显示的样子：显示为 100 的 99.6 不满足“大于等于 100”。')
  }
  if (type.value === 'formula') list.push('公式结果是数字还是文字，这里不判断；条件和结果不符时，预览和保存会指出来。')
  if (type.value === 'unknown') list.push('读不到字段类型，这里不判断；条件和类型不符时，预览和保存会指出来。')
  return list
})

const ownProblems = computed(() =>
  props.problems.flatMap((p) => {
    const place = conditionPlace(p)
    return place && p.cellId !== undefined && cellIds.value.includes(p.cellId) ? [{ ...place, message: p.message }] : []
  }),
)
/** Each text once: saving and the preview say the same about the same mistake. */
function problemsAt(index: number | null): string[] {
  return [...new Set(ownProblems.value.filter((p) => p.index === index).map((p) => p.message))]
}

// ---- Changes ----

const revision = ref(0)
const inputKey = computed(() => `${scope.value}/${type.value}/${revision.value}/${conditions.value.length}`)

function change(next: readonly ReportCondition[]): void {
  if (!props.readonly) emit('change', cellIds.value, next)
}

function add(): void {
  if (type.value) change([...conditions.value, newCondition(type.value)])
}

function update(index: number, condition: ReportCondition): void {
  change(conditions.value.map((c, i) => (i === index ? condition : c)))
}

function remove(index: number): void {
  revision.value++
  change(conditions.value.filter((_, i) => i !== index))
}

function move(from: number, to: number): void {
  revision.value++
  const next = [...conditions.value]
  next.splice(to, 0, ...next.splice(from, 1))
  change(next)
}

/** Everything the others have goes, so it is said which ones. */
function unify(set: ConditionSet): void {
  if (props.readonly) return
  const lost = withConditions.value.filter((c) => !set.cells.includes(c))
  const question =
    lost.length > 0
      ? `${names(lost)} 现在的条件会换成 ${names(set.cells.slice(0, 1))} 的 ${set.conditions.length} 条。确定吗？`
      : undefined
  emit('change', cellIds.value, set.conditions, question)
}

function clear(): void {
  if (props.readonly) return
  emit('change', cellIds.value, [], `将删掉 ${names(withConditions.value)} 的全部条件。确定吗？`)
}

// ---- Going to one ----

const section = ref<HTMLElement | null>(null)
watch(
  () => props.located,
  async (located) => {
    if (!located) return
    await nextTick()
    const row = located.index === null ? undefined : section.value?.querySelectorAll('li')[located.index]
    ;(row ?? section.value)?.scrollIntoView?.({ block: 'center' })
  },
)
</script>

<template>
  <section
    ref="section"
    class="conditions"
    data-test="condition-editor"
  >
    <div class="conditions__head">
      <strong>条件格式</strong>
      <span data-test="condition-scope">{{ scope }}</span>
    </div>

    <el-radio-group
      v-if="byType.size > 1"
      :model-value="type"
      size="small"
      aria-label="给哪种格子设条件"
      data-test="condition-types"
      @update:model-value="(v) => picked = v as ConditionCellType"
    >
      <el-radio-button
        v-for="[key, group] in byType"
        :key="key"
        :value="key"
        :data-test="`condition-type-${key}`"
      >
        {{ CONDITION_CELL_TYPES[key] }} {{ group.length }}
      </el-radio-button>
    </el-radio-group>

    <p
      v-if="!type"
      class="conditions__hint"
      data-test="condition-reason"
    >
      空白格不能设条件格式，请先填文字或绑定字段。
    </p>
    <template v-else-if="!allowed">
      <p
        class="conditions__hint"
        data-test="condition-reason"
      >
        {{ CONDITION_CELL_TYPES[type] }}不能设条件格式：条件只能比较数字和文字。
      </p>
      <template v-if="withConditions.length > 0">
        <p
          class="conditions__error"
          role="alert"
          data-test="condition-misfit"
        >
          {{ names(withConditions) }} 原来的条件不再适用，没有自动删掉；留着不能预览和保存。请改回数字或文字内容，或删掉条件。
        </p>
        <ol class="conditions__set">
          <template
            v-for="(set, s) in sets"
            :key="s"
          >
            <li
              v-for="(condition, i) in set.conditions"
              :key="i"
            >
              {{ describeCondition(condition) }}
            </li>
          </template>
        </ol>
        <el-button
          size="small"
          :disabled="readonly"
          data-test="condition-clear"
          @click="change([])"
        >
          删掉条件
        </el-button>
      </template>
    </template>

    <template v-else-if="sets.length > 1">
      <p
        class="conditions__hint"
        data-test="condition-mixed"
      >
        这 {{ cells.length }} 个格子的条件不同，不能一起改。可以单独选中一格改，或先统一成其中一种：
      </p>
      <div
        v-for="(set, s) in sets"
        :key="s"
        class="conditions__set"
        data-test="condition-set"
      >
        <span>{{ names(set.cells) }}：</span>
        <span v-if="set.conditions.length === 0">没有条件</span>
        <ol v-else>
          <li
            v-for="(condition, i) in set.conditions"
            :key="i"
          >
            {{ describeCondition(condition) }}
          </li>
        </ol>
        <el-button
          v-if="set.conditions.length > 0"
          size="small"
          :disabled="readonly"
          data-test="condition-unify"
          @click="unify(set)"
        >
          {{ cells.length }} 格都用这种
        </el-button>
      </div>
      <el-button
        size="small"
        :disabled="readonly"
        data-test="condition-clear"
        @click="clear"
      >
        全部删掉
      </el-button>
    </template>

    <template v-else>
      <p
        v-if="cells.length > 1"
        class="conditions__hint"
        data-test="condition-targets"
      >
        同时改 {{ cells.length }} 格：{{ names(cells) }}
      </p>
      <p
        v-for="message in problemsAt(null)"
        :key="message"
        class="conditions__error"
        role="alert"
        data-test="condition-cell-error"
      >
        {{ message }}
      </p>
      <ol
        v-if="conditions.length > 0"
        class="conditions__list"
      >
        <report-condition-row
          v-for="(condition, i) in conditions"
          :key="i"
          :condition="condition"
          :index="i"
          :count="conditions.length"
          :cell-type="type"
          :problems="problemsAt(i)"
          :input-key="inputKey"
          :readonly="readonly"
          @change="(c) => update(i, c)"
          @move="(to) => move(i, to)"
          @remove="remove(i)"
        />
      </ol>
      <p
        v-if="conditions.length > 1"
        class="conditions__hint"
      >
        从上到下，第一条满足的生效。没设的效果保留格子原来的样式。
      </p>
      <p
        v-for="hint in hints"
        :key="hint"
        class="conditions__hint"
        data-test="condition-hint"
      >
        {{ hint }}
      </p>
      <div>
        <el-button
          size="small"
          :disabled="readonly || conditions.length >= MAX_CELL_CONDITIONS"
          data-test="condition-add"
          @click="add"
        >
          添加条件
        </el-button>
        <span
          v-if="conditions.length >= MAX_CELL_CONDITIONS"
          class="conditions__hint"
        >
          最多 {{ MAX_CELL_CONDITIONS }} 条
        </span>
      </div>
    </template>
  </section>
</template>

<style scoped>
.conditions {
  display: grid;
  gap: 8px;
  padding: 12px 14px;
  border: 1px solid var(--el-border-color-lighter);
  border-radius: 4px;
  font-size: 12px;
  color: var(--el-text-color-regular);
}

.conditions__head {
  display: flex;
  justify-content: space-between;
}

.conditions > .el-button {
  justify-self: start;
}

.conditions__hint,
.conditions__error {
  margin: 0;
  color: var(--el-text-color-secondary);
}

.conditions__error {
  color: var(--el-color-danger);
}

.conditions__list {
  display: grid;
  gap: 8px;
  margin: 0;
  padding: 0;
  list-style: none;
}

.conditions__set {
  overflow-wrap: anywhere;
}

.conditions__set ol,
ol.conditions__set {
  margin: 4px 0;
  padding-left: 20px;
}
</style>
