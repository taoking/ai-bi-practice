<script setup lang="ts">
// Page settings in the report designer (PRD US-96, 架构 §3.8.1): paper, orientation, margins and the rows repeated on
// every page, for printing and for the exported file. What is wrong with the chosen rows is said here; the backend decides.
import { computed } from 'vue'
import { ElButton, ElInputNumber, ElOption, ElSelect } from 'element-plus'
import type {
  ReportHeaderRows,
  ReportOrientation,
  ReportPageMargins,
  ReportPageSettings,
  ReportPaper,
  ReportTemplate,
} from '../api/types'
import { MARGIN_SIDES, MAX_HEADER_ROWS, MAX_MARGIN, MIN_MARGINS, ORIENTATIONS, PAPERS } from './pageLimits'
import { autoHeaderRows, headerRowsProblem, pageSettingsOf, rowsText, withHeaderRow, type RowRange } from './pageOps'
import type { TemplateParentAnalysis } from './parents'

const props = defineProps<{
  template: ReportTemplate
  readonly: boolean
  parentAnalysis: TemplateParentAnalysis
}>()

/** `null`: all back to the defaults. */
const emit = defineEmits<{ update: [patch: ReportPageSettings | null] }>()

const PAPER_LABELS: Readonly<Record<ReportPaper, string>> = { A3: 'A3', A4: 'A4', A5: 'A5', LETTER: 'Letter（信纸）' }
const ORIENTATION_LABELS: Readonly<Record<ReportOrientation, string>> = { PORTRAIT: '纵向', LANDSCAPE: '横向' }
const MARGIN_LABELS: Readonly<Record<keyof ReportPageMargins, string>> = { top: '上', right: '右', bottom: '下', left: '左' }
const MODE_LABELS: Readonly<Record<ReportHeaderRows['mode'], string>> = {
  AUTO: '自动',
  NONE: '不重复',
  ROWS: '指定行',
}

const settings = computed(() => pageSettingsOf(props.template))
const auto = computed(() => autoHeaderRows(props.template, props.parentAnalysis))
const autoText = computed(() =>
  'rows' in auto.value ? `现在重复${rowsText(auto.value.rows)}。` : `现在不重复：${auto.value.reason}。`,
)
const range = computed<RowRange | null>(() => {
  const { mode, from, to } = settings.value.headerRows
  return mode === 'ROWS' && from !== undefined && to !== undefined ? { from, to } : null
})
const problem = computed(() => headerRowsProblem(props.template, settings.value.headerRows, props.parentAnalysis))

/** A cleared input says nothing; `value-on-clear` puts the old number back. */
function setMargin(side: keyof ReportPageMargins, value: number | null | undefined): void {
  if (typeof value === 'number') emit('update', { margins: { ...settings.value.margins, [side]: value } })
}

function setMode(mode: ReportHeaderRows['mode']): void {
  const rows = 'rows' in auto.value ? auto.value.rows : { from: 1, to: 1 }
  emit('update', { headerRows: mode === 'ROWS' ? { mode, ...rows } : { mode } })
}

function setRow(end: 'from' | 'to', value: number | null | undefined): void {
  if (typeof value !== 'number' || !range.value) return
  emit('update', { headerRows: { mode: 'ROWS', ...withHeaderRow(range.value, end, value) } })
}
</script>

<template>
  <section
    class="page-panel"
    data-test="page-panel"
  >
    <div class="page-panel__head">
      <h2 class="page-panel__title">
        页面设置
      </h2>
      <el-button
        size="small"
        link
        type="primary"
        :disabled="readonly || template.page === undefined"
        data-test="page-reset"
        @click="emit('update', null)"
      >
        恢复默认
      </el-button>
    </div>
    <p class="page-panel__hint">
      打印和导出的 Excel 都用它，保存后生效。页码印在下边距里。
    </p>

    <div class="page-panel__row">
      <label class="page-panel__field">
        <span class="page-panel__label">纸张</span>
        <el-select
          :model-value="settings.paper"
          size="small"
          :disabled="readonly"
          aria-label="纸张"
          data-test="page-paper"
          @change="(paper: ReportPaper) => emit('update', { paper })"
        >
          <el-option
            v-for="paper in PAPERS"
            :key="paper"
            :value="paper"
            :label="PAPER_LABELS[paper]"
          />
        </el-select>
      </label>
      <label class="page-panel__field">
        <span class="page-panel__label">方向</span>
        <el-select
          :model-value="settings.orientation"
          size="small"
          :disabled="readonly"
          aria-label="方向"
          data-test="page-orientation"
          @change="(orientation: ReportOrientation) => emit('update', { orientation })"
        >
          <el-option
            v-for="orientation in ORIENTATIONS"
            :key="orientation"
            :value="orientation"
            :label="ORIENTATION_LABELS[orientation]"
          />
        </el-select>
      </label>
    </div>

    <div>
      <span class="page-panel__label">页边距（毫米）</span>
      <div class="page-panel__margins">
        <label
          v-for="side in MARGIN_SIDES"
          :key="side"
          class="page-panel__margin"
        >
          <span class="page-panel__label">{{ MARGIN_LABELS[side] }}</span>
          <el-input-number
            :model-value="settings.margins[side]"
            size="small"
            class="page-panel__number"
            :min="MIN_MARGINS[side]"
            :max="MAX_MARGIN"
            :precision="0"
            :value-on-clear="settings.margins[side]"
            controls-position="right"
            :disabled="readonly"
            :aria-label="`${MARGIN_LABELS[side]}边距`"
            :data-test="`page-margin-${side}`"
            @change="(value: number | undefined) => setMargin(side, value)"
          />
        </label>
      </div>
    </div>

    <div class="page-panel__field">
      <span class="page-panel__label">每页重复的表头行</span>
      <el-select
        :model-value="settings.headerRows.mode"
        size="small"
        :disabled="readonly"
        aria-label="每页重复的表头行"
        data-test="page-header-mode"
        @change="setMode"
      >
        <el-option
          v-for="(label, mode) in MODE_LABELS"
          :key="mode"
          :value="mode"
          :label="label"
        />
      </el-select>
    </div>
    <p
      v-if="settings.headerRows.mode === 'AUTO'"
      class="page-panel__hint"
      data-test="page-header-auto"
    >
      自动：重复第一个向下扩展的格子上面的所有行（最多 {{ MAX_HEADER_ROWS }} 行）。{{ autoText }}
    </p>
    <template v-else-if="range">
      <div class="page-panel__rows">
        <span>第</span>
        <el-input-number
          :model-value="range.from"
          size="small"
          class="page-panel__number"
          :min="1"
          :max="template.rowCount"
          :precision="0"
          :value-on-clear="range.from"
          controls-position="right"
          :disabled="readonly"
          aria-label="重复表头从第几行"
          data-test="page-header-from"
          @change="(value: number | undefined) => setRow('from', value)"
        />
        <span>行到第</span>
        <el-input-number
          :model-value="range.to"
          size="small"
          class="page-panel__number"
          :min="1"
          :max="template.rowCount"
          :precision="0"
          :value-on-clear="range.to"
          controls-position="right"
          :disabled="readonly"
          aria-label="重复表头到第几行"
          data-test="page-header-to"
          @change="(value: number | undefined) => setRow('to', value)"
        />
        <span>行</span>
      </div>
      <p
        v-if="problem"
        class="page-panel__error"
        data-test="page-header-problem"
      >
        {{ problem }}
      </p>
      <p
        v-else-if="range.from > 1"
        class="page-panel__hint"
      >
        上面的行只印一次。
      </p>
    </template>
  </section>
</template>

<style scoped>
.page-panel {
  display: flex;
  flex-direction: column;
  gap: 10px;
  padding: 12px 14px;
  border: 1px solid var(--el-border-color-lighter);
  border-radius: 4px;
  background: var(--el-fill-color-blank);
}

.page-panel__head {
  display: flex;
  align-items: center;
  justify-content: space-between;
}

.page-panel__title {
  margin: 0;
  font-size: 14px;
  font-weight: 600;
}

.page-panel__hint,
.page-panel__error {
  margin: 0;
  font-size: 12px;
  line-height: 1.5;
  color: var(--el-text-color-secondary);
}

.page-panel__error {
  color: var(--el-color-danger);
}

.page-panel__row {
  display: flex;
  gap: 10px;
}

.page-panel__field {
  display: flex;
  flex: 1;
  flex-direction: column;
  gap: 4px;
  min-width: 0;
}

.page-panel__label {
  font-size: 12px;
  color: var(--el-text-color-secondary);
}

.page-panel__margins {
  display: grid;
  grid-template-columns: repeat(2, minmax(0, 1fr));
  gap: 6px 14px;
  margin-top: 4px;
}

.page-panel__margin,
.page-panel__rows {
  display: flex;
  align-items: center;
  gap: 6px;
  font-size: 13px;
}

.page-panel__number {
  width: 90px;
}
</style>
