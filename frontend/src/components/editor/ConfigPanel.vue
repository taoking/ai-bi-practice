<script setup lang="ts">
// The chart editor's config panel (PRD US-50): chart type, the table's mode, style options, and the
// save button. Everything per type comes from the registry (US-41): the type list, `migrateFrom`
// on a type switch, `modes` / `switchMode`, `styleOptions`. No per-type branches here.
// - Switching type keeps what the target type's `migrateFrom` keeps; each dropped item is listed
//   until the notice is closed or the next switch. `limit` and style options are the module's
//   business (US-50: not carried, not reported).
// - Channels short of their minimum are listed ("「X 轴」还需要 1 个字段"), whatever the type.
// - Save is disabled while the spec has issues (R1～R19 and the modules' own checks, from the
//   parent), and the issues are listed. Saving itself is the parent's (`save`; the API is #148).
import { computed, ref } from 'vue'
import { ElAlert, ElButton, ElInputNumber, ElRadioButton, ElRadioGroup, ElSwitch } from 'element-plus'
import type { ChartSpec, ChartType, DatasetField } from '../../api/types'
import { chartTypes, type ChartTypeRegistry, type StyleOptionValue } from '../../charts/index'
import type { TableMode } from '../../spec/rules'
import type { SpecIssue } from '../../spec/validate'
import {
  describeDropped,
  isOptionShown,
  missingChannels,
  MODE_LABELS,
  optionValue,
  specMode,
  withOption,
} from './specDraft'
import TypePicker from './TypePicker.vue'

const props = withDefaults(
  defineProps<{
    spec: ChartSpec
    /** All fields of the spec's dataset (for naming dropped items). */
    fields: readonly DatasetField[]
    /** The spec's issues; `[]` = it can be saved. */
    issues: readonly SpecIssue[]
    registry?: ChartTypeRegistry
    /** While saving: the button shows it and does not fire again. */
    saving?: boolean
  }>(),
  { registry: () => chartTypes, saving: false },
)

const emit = defineEmits<{
  'update:spec': [spec: ChartSpec]
  save: []
}>()

/** What the last type or mode switch dropped, until closed. */
const notice = ref<{ title: string; items: string[] } | null>(null)

const module = computed(() => props.registry.get(props.spec.chartType))
const modes = computed(() => props.registry.modes(props.spec.chartType))
const mode = computed(() => specMode(props.spec))
const missing = computed(() => missingChannels(props.spec, props.registry))
const styleOptions = computed(() =>
  module.value.styleOptions
    .filter((o) => isOptionShown(props.spec, o, props.registry))
    .map((o) => ({ def: o, value: optionValue(props.spec, o.key, props.registry) })),
)
/** Issue messages, each once (several items can fail the same way). */
const reasons = computed(() => [...new Set(props.issues.map((i) => i.message))])

function showDropped(prev: ChartSpec, dropped: readonly string[], title: string): void {
  notice.value =
    dropped.length === 0
      ? null
      : {
          title: `${title}，去掉了 ${dropped.length} 项：`,
          items: dropped.map((path) => describeDropped(prev, path, props.fields, props.registry)),
        }
}

function switchType(to: ChartType): void {
  const prev = props.spec
  if (to === prev.chartType) return
  const { spec, dropped } = props.registry.migrate(prev, to)
  showDropped(prev, dropped, `已切换为${props.registry.get(to).label}`)
  emit('update:spec', spec)
}

function switchMode(to: TableMode): void {
  const prev = props.spec
  const result = props.registry.switchMode(prev, to, props.fields)
  if (!result) return
  showDropped(prev, result.dropped, `已切换为${MODE_LABELS[to]}模式`)
  emit('update:spec', result.spec)
}

function setOption(key: string, value: StyleOptionValue | undefined): void {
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
        @update:model-value="switchType"
      />
    </section>

    <el-alert
      v-if="notice"
      type="warning"
      :title="notice.title"
      show-icon
      data-test="dropped-notice"
      @close="notice = null"
    >
      <ul class="config-panel__list">
        <li
          v-for="(item, i) in notice.items"
          :key="i"
          data-test="dropped-item"
        >
          {{ item }}
        </li>
      </ul>
    </el-alert>

    <ul
      v-if="missing.length > 0"
      class="config-panel__missing"
      data-test="missing-channels"
    >
      <li
        v-for="text in missing"
        :key="text"
        data-test="missing-channel"
      >
        {{ text }}
      </li>
    </ul>

    <section
      v-if="modes.length > 0"
      class="config-panel__section"
    >
      <h3 class="config-panel__title">
        模式
      </h3>
      <el-radio-group
        :model-value="mode"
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
          :aria-label="def.label"
          @update:model-value="(v) => setOption(def.key, Boolean(v))"
        />
        <el-radio-group
          v-else-if="def.control === 'choice'"
          :model-value="value ?? undefined"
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
          :controls="false"
          :placeholder="def.placeholder"
          :aria-label="def.label"
          size="small"
          @update:model-value="(v) => setOption(def.key, v ?? null)"
        />
      </div>
    </section>

    <section class="config-panel__section config-panel__save">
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

.config-panel__missing {
  margin: 0;
  padding: 8px 8px 8px 24px;
  border-radius: 4px;
  font-size: 12px;
  color: var(--el-color-warning-dark-2);
  background: var(--el-color-warning-light-9);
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

.config-panel__reasons {
  font-size: 12px;
  color: var(--el-color-danger);
}

.config-panel__reasons p {
  margin: 0;
}
</style>
