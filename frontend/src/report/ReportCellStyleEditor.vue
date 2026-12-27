<script setup lang="ts">
// Alignment and number format of the selected cell (PRD US-96, openapi.yaml `ReportCellStyle`). Only numbers use a
// number format, so it is offered for bound cells and formulas only (`withNumberFormat`).
import { computed } from 'vue'
import { ElCheckbox, ElInputNumber, ElOption, ElSelect } from 'element-plus'
import type { ReportCellStyle, ReportNumberFormat, ReportNumberFormatType, ReportTextAlign } from '../api/types'
import { formatWithNumberFormat } from './format'
import { MAX_NUMBER_DECIMALS } from './styleLimits'
import { decimalPlacesOf, type CellStylePatch } from './styleOps'

const props = defineProps<{
  cellStyle: ReportCellStyle | undefined
  withNumberFormat: boolean
  readonly: boolean
}>()

const emit = defineEmits<{ change: [patch: CellStylePatch] }>()

const FORMAT_LABELS: Readonly<Record<ReportNumberFormatType, string>> = {
  AUTO: '自动（原样显示）',
  INTEGER: '整数',
  DECIMAL: '小数',
  PERCENT: '百分比',
}
const ALIGN_LABELS: Readonly<Record<ReportTextAlign, string>> = { LEFT: '左对齐', CENTER: '居中', RIGHT: '右对齐' }
const EXAMPLE = 1234.5678

const format = computed<ReportNumberFormat>(() => props.cellStyle?.numberFormat ?? { type: 'AUTO' })
const decimals = computed(() => decimalPlacesOf(format.value))
const example = computed(() => formatWithNumberFormat(EXAMPLE, format.value))

function setFormat(patch: Partial<ReportNumberFormat>): void {
  if (props.readonly) return
  emit('change', { numberFormat: { ...format.value, ...patch } })
}

function setType(type: ReportNumberFormatType): void {
  if (props.readonly) return
  // The decimals of one type mean nothing for another one.
  const { grouping } = format.value
  emit('change', { numberFormat: { type, ...(grouping === undefined ? {} : { grouping }) } })
}
</script>

<template>
  <div
    class="style-editor"
    data-test="cell-style-editor"
  >
    <label class="style-editor__field">
      <span class="style-editor__label">对齐</span>
      <el-select
        :model-value="cellStyle?.align ?? 'DEFAULT'"
        size="small"
        :disabled="readonly"
        aria-label="对齐方式"
        data-test="cell-align-select"
        @update:model-value="(v: ReportTextAlign | 'DEFAULT') => emit('change', { align: v === 'DEFAULT' ? null : v })"
      >
        <el-option
          value="DEFAULT"
          label="默认（数字靠右，其他靠左）"
        />
        <el-option
          v-for="(label, value) in ALIGN_LABELS"
          :key="value"
          :value="value"
          :label="label"
          :data-test="`align-opt-${value}`"
        />
      </el-select>
    </label>

    <template v-if="withNumberFormat">
      <label class="style-editor__field">
        <span class="style-editor__label">数字格式（只对数值生效）</span>
        <el-select
          :model-value="format.type"
          size="small"
          :disabled="readonly"
          aria-label="数字格式"
          data-test="number-format-select"
          @update:model-value="setType"
        >
          <el-option
            v-for="(label, value) in FORMAT_LABELS"
            :key="value"
            :value="value"
            :label="label"
            :data-test="`number-format-opt-${value}`"
          />
        </el-select>
      </label>

      <div
        v-if="format.type !== 'AUTO'"
        class="style-editor__row"
      >
        <label
          v-if="decimals !== null"
          class="style-editor__inline"
        >
          <span class="style-editor__label">小数位数</span>
          <el-input-number
            :model-value="decimals"
            size="small"
            class="style-editor__decimals"
            :min="0"
            :max="MAX_NUMBER_DECIMALS"
            :precision="0"
            controls-position="right"
            :disabled="readonly"
            aria-label="小数位数"
            data-test="number-format-decimals"
            @change="(v: number | undefined) => setFormat({ decimals: v ?? undefined })"
          />
        </label>
        <el-checkbox
          v-if="format.type !== 'PERCENT'"
          :model-value="format.grouping !== false"
          size="small"
          :disabled="readonly"
          data-test="number-format-grouping"
          @update:model-value="(v) => setFormat({ grouping: v === true })"
        >
          千分位
        </el-checkbox>
      </div>
      <p
        v-if="format.type !== 'AUTO'"
        class="style-editor__hint"
        data-test="number-format-example"
      >
        例：{{ EXAMPLE }} 显示为 {{ example }}
      </p>
    </template>
  </div>
</template>

<style scoped>
.style-editor {
  display: flex;
  flex-direction: column;
  gap: 8px;
}

.style-editor__field {
  display: flex;
  flex-direction: column;
  gap: 4px;
}

.style-editor__row {
  display: flex;
  align-items: center;
  gap: 12px;
}

.style-editor__inline {
  display: inline-flex;
  align-items: center;
  gap: 6px;
}

.style-editor__decimals {
  width: 88px;
}

.style-editor__label,
.style-editor__hint {
  margin: 0;
  font-size: 12px;
  color: var(--el-text-color-secondary);
}
</style>
