<script setup lang="ts">
// The chart editor's config panel (PRD US-50, US-52): chart type, table mode, sort editor,
// row limit ("只显示前 N 条"), style options, and the save button. Everything per type comes from
// the registry (US-41) and contract tables (spec/rules.ts, spec/defaults.ts): no per-type branches.
import { computed, ref, watch } from 'vue'
import { ElAlert, ElButton, ElInput, ElInputNumber, ElRadioButton, ElRadioGroup, ElSwitch } from 'element-plus'
import type { ChartSpec, ChartType, DatasetField, Sort } from '../../api/types'
import { chartTypes, type ChartTypeRegistry, type StyleOptionValue } from '../../charts/index'
import { DEFAULT_MAX_ROWS, defaultLimitOf } from '../../spec/defaults'
import { supportsSorts, type TableMode } from '../../spec/rules'
import type { SpecIssue } from '../../spec/validate'
import { CHART_PUBLISH_NOTICE } from '../../utils/datasourceAccess'
import NotGrantedNotice from '../common/NotGrantedNotice.vue'
import SortEditor from './SortEditor.vue'
import {
  describeDropped,
  isOptionShown,
  MODE_LABELS,
  optionValue,
  specMode,
  specReasonMessages,
  withLimit,
  withOption,
  withSorts,
} from './specDraft'
import TypePicker from './TypePicker.vue'

export interface DroppedNotice {
  title: string
  items: string[]
}

const props = withDefaults(
  defineProps<{
    spec: ChartSpec
    /** All fields of the spec's dataset (for naming dropped items and sort candidates). */
    fields: readonly DatasetField[]
    /** The spec's issues; `[]` = spec itself can be saved. */
    issues: readonly SpecIssue[]
    /** Extra save-blocking reasons from the page (e.g. chart name / description validation). */
    extraReasons?: readonly string[]
    /** Notice raised by the parent (e.g. dropped sorts when removing a field, #146 review). */
    externalNotice?: DroppedNotice | null
    registry?: ChartTypeRegistry
    /** While saving: the button shows it and does not fire again. */
    saving?: boolean
    /** Read-only view (e.g. non-owner EDITOR opening `/charts/:id/edit`). */
    readonly?: boolean
    /** The last save was refused: the user may not use the datasource (US-95). */
    notGranted?: boolean
  }>(),
  {
    extraReasons: () => [],
    externalNotice: null,
    registry: () => chartTypes,
    saving: false,
    readonly: false,
    notGranted: false,
  },
)

const emit = defineEmits<{
  'update:spec': [spec: ChartSpec]
  save: []
  'clear-notice': []
}>()

/** What the last type or mode switch dropped, until closed. */
const localNotice = ref<DroppedNotice | null>(null)
const activeNotice = computed(() => props.externalNotice ?? localNotice.value)

const module = computed(() => props.registry.get(props.spec.chartType))
const modes = computed(() => props.registry.modes(props.spec.chartType))
const mode = computed(() => specMode(props.spec))
const hasSorts = computed(() => supportsSorts(props.spec.chartType))
const defaultLimit = computed(() => defaultLimitOf(props.spec.chartType))
const limitIssues = computed(() => props.issues.filter((i) => i.path === 'limit'))
const styleOptions = computed(() =>
  module.value.styleOptions
    .filter((o) => isOptionShown(props.spec, o, props.registry))
    .map((o) => ({ def: o, value: optionValue(props.spec, o.key, props.registry) })),
)
/** Missing channels, spec issues, and form reasons, each stated once. */
const reasons = computed(() => [
  ...new Set([...props.extraReasons, ...specReasonMessages(props.spec, props.issues, props.registry)]),
])

// Keep the text input in sync with `spec.limit`, preserving invalid text while the user types so
// R2 / R11 validation messages stay visible instead of reverting the input.
const limitDraft = ref(props.spec.limit !== undefined ? String(props.spec.limit) : '')

function parseLimitDraft(raw: string): number | null {
  const trimmed = raw.trim()
  if (trimmed === '') return null
  return Number(trimmed)
}

watch(
  () => props.spec.limit,
  (next) => {
    const parsed = parseLimitDraft(limitDraft.value)
    if (next === undefined) {
      if (parsed !== null) limitDraft.value = ''
    } else if (!Object.is(parsed, next)) {
      limitDraft.value = Number.isNaN(next) ? limitDraft.value : String(next)
    }
  },
)

function onLimitInput(raw: string): void {
  limitDraft.value = raw
  emit('update:spec', withLimit(props.spec, parseLimitDraft(raw)))
}

function showDropped(prev: ChartSpec, dropped: readonly string[], title: string): void {
  emit('clear-notice')
  localNotice.value =
    dropped.length === 0
      ? null
      : {
          title: `${title}，去掉了 ${dropped.length} 项：`,
          items: dropped.map((path) => describeDropped(prev, path, props.fields, props.registry)),
        }
}

function closeNotice(): void {
  localNotice.value = null
  emit('clear-notice')
}

function switchType(to: ChartType): void {
  if (props.readonly) return
  const prev = props.spec
  if (to === prev.chartType) return
  const { spec, dropped } = props.registry.migrate(prev, to)
  showDropped(prev, dropped, `已切换为${props.registry.get(to).label}`)
  emit('update:spec', spec)
}

function switchMode(to: TableMode): void {
  if (props.readonly) return
  const prev = props.spec
  const result = props.registry.switchMode(prev, to, props.fields)
  if (!result) return
  showDropped(prev, result.dropped, `已切换为${MODE_LABELS[to]}模式`)
  emit('update:spec', result.spec)
}

function setSorts(sorts: Sort[]): void {
  if (props.readonly) return
  emit('update:spec', withSorts(props.spec, sorts))
}

function setOption(key: string, value: StyleOptionValue | undefined): void {
  if (props.readonly) return
  emit('update:spec', withOption(props.spec, key, value ?? null))
}
</script>

<template>
  <aside
    class="config-panel"
    data-test="config-panel"
  >
    <section class="config-panel__section">
      <h3 class="config-panel__title">
        图表类型
      </h3>
      <type-picker
        :model-value="spec.chartType"
        :registry="registry"
        :disabled="readonly"
        @update:model-value="switchType"
      />
    </section>

    <el-alert
      v-if="activeNotice"
      type="warning"
      :title="activeNotice.title"
      show-icon
      data-test="dropped-notice"
      @close="closeNotice"
    >
      <ul class="config-panel__list">
        <li
          v-for="(item, i) in activeNotice.items"
          :key="i"
          data-test="dropped-item"
        >
          {{ item }}
        </li>
      </ul>
    </el-alert>

    <section
      v-if="modes.length > 0"
      class="config-panel__section"
    >
      <h3 class="config-panel__title">
        模式
      </h3>
      <el-radio-group
        :model-value="mode"
        :disabled="readonly"
        size="small"
        aria-label="模式"
        data-test="mode-picker"
        @update:model-value="(v) => switchMode(v as TableMode)"
      >
        <el-radio-button
          v-for="m in modes"
          :key="m"
          :value="m"
          :data-test="`mode-${m}`"
        >
          {{ MODE_LABELS[m] }}
        </el-radio-button>
      </el-radio-group>
    </section>

    <section
      v-if="hasSorts"
      class="config-panel__section"
      data-test="sort-section"
    >
      <h3 class="config-panel__title">
        排序
      </h3>
      <sort-editor
        :spec="spec"
        :fields="fields"
        :issues="issues"
        :readonly="readonly"
        @update:sorts="setSorts"
      />
    </section>

    <section
      class="config-panel__section"
      data-test="limit-section"
    >
      <h3 class="config-panel__title">
        只显示前 N 条
      </h3>
      <el-input
        :model-value="limitDraft"
        size="small"
        clearable
        :disabled="readonly"
        :placeholder="`默认 ${defaultLimit}（上限 ${DEFAULT_MAX_ROWS}）`"
        aria-label="只显示前 N 条"
        data-test="limit-input"
        @update:model-value="onLimitInput"
      />
      <p
        v-for="issue in limitIssues"
        :key="issue.path + issue.reason"
        class="config-panel__issue"
        data-test="limit-issue"
      >
        {{ issue.message }}
      </p>
    </section>

    <section
      v-if="styleOptions.length > 0"
      class="config-panel__section"
      data-test="style-options"
    >
      <h3 class="config-panel__title">
        样式
      </h3>
      <div
        v-for="{ def, value } in styleOptions"
        :key="def.key"
        class="config-panel__option"
        :data-test="`option-${def.key}`"
      >
        <span class="config-panel__label">{{ def.label }}</span>
        <el-switch
          v-if="def.control === 'switch'"
          :model-value="value === true"
          :disabled="readonly"
          :aria-label="def.label"
          @update:model-value="(v) => setOption(def.key, Boolean(v))"
        />
        <el-radio-group
          v-else-if="def.control === 'choice'"
          :model-value="value ?? undefined"
          :disabled="readonly"
          size="small"
          :aria-label="def.label"
          @update:model-value="(v) => setOption(def.key, v as StyleOptionValue)"
        >
          <el-radio-button
            v-for="c in def.choices"
            :key="String(c.value)"
            :value="c.value"
            :data-test="`option-${def.key}-${c.value}`"
          >
            {{ c.label }}
          </el-radio-button>
        </el-radio-group>
        <el-input-number
          v-else
          :model-value="typeof value === 'number' ? value : undefined"
          :disabled="readonly"
          :controls="false"
          :placeholder="def.placeholder"
          :aria-label="def.label"
          size="small"
          @update:model-value="(v) => setOption(def.key, v ?? null)"
        />
      </div>
    </section>

    <section
      v-if="!readonly"
      class="config-panel__section config-panel__save"
    >
      <el-alert
        type="warning"
        :closable="false"
        :title="CHART_PUBLISH_NOTICE"
        data-test="publish-notice"
      />
      <not-granted-notice v-if="notGranted">
        图表没有保存，页面上的修改还在。
      </not-granted-notice>
      <el-button
        type="primary"
        :disabled="reasons.length > 0"
        :loading="saving"
        data-test="save"
        @click="!saving && emit('save')"
      >
        保存
      </el-button>
      <div
        v-if="reasons.length > 0"
        class="config-panel__reasons"
        data-test="save-blocked"
      >
        <p>还不能保存：</p>
        <ul class="config-panel__list">
          <li
            v-for="r in reasons"
            :key="r"
            data-test="save-reason"
          >
            {{ r }}
          </li>
        </ul>
      </div>
    </section>
  </aside>
</template>

<style scoped>
.config-panel {
  display: flex;
  flex-direction: column;
  gap: 16px;
  min-width: 0;
}

.config-panel__section {
  display: flex;
  flex-direction: column;
  gap: 8px;
}

.config-panel__title {
  margin: 0;
  font-size: 13px;
  font-weight: 600;
}

.config-panel__list {
  margin: 4px 0 0;
  padding-left: 18px;
}

.config-panel__option {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
  min-height: 32px;
}

.config-panel__label {
  font-size: 13px;
  color: var(--el-text-color-regular);
}

.config-panel__issue {
  margin: 0;
  font-size: 12px;
  color: var(--el-color-danger);
}

.config-panel__reasons {
  font-size: 12px;
  color: var(--el-color-danger);
}

.config-panel__reasons p {
  margin: 0;
}
</style>
