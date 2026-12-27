<script setup lang="ts">
import { computed, ref } from 'vue'
import { ElButton, ElCheckbox, ElInputNumber } from 'element-plus'
import type { ReportBorder, ReportTemplate } from '../api/types'
import { rangeLabel, type GridRange } from './mergeOps'
import { BORDER_LABELS, DEFAULT_APPEARANCE, selectionStyle, type BorderTarget, type RangeStylePatch } from './rangeStyle'
import { MAX_FONT_SIZE, MIN_FONT_SIZE } from './styleLimits'
import ReportColorInput from './ReportColorInput.vue'

const props = defineProps<{ template: ReportTemplate; range: GridRange; readonly: boolean }>()
const emit = defineEmits<{ change: [patch: RangeStylePatch] }>()
const style = computed(() => selectionStyle(props.template, props.range))
const weight = ref<ReportBorder['style']>('THIN')
const color = ref<string>()
const sides = { top: '上', right: '右', bottom: '下', left: '左' }
const flags = { bold: '加粗', italic: '斜体' }
const colors = { color: '字色', backgroundColor: '底色' }
function apply(target: BorderTarget) {
  emit('change', { border: { target, line: { style: weight.value, color: color.value } } })
}
</script>

<template>
  <section
    class="appearance"
    data-test="range-style"
  >
    <div class="line">
      <strong>选区样式 · {{ rangeLabel(range) }}</strong>
      <el-button
        size="small"
        :disabled="readonly"
        @click="emit('change', DEFAULT_APPEARANCE)"
      >
        恢复默认
      </el-button>
    </div>
    <div class="line">
      字号（磅）
      <el-input-number
        size="small"
        aria-label="字号（磅）"
        controls-position="right"
        :disabled="readonly"
        :model-value="style.fontSize === null ? undefined : style.fontSize"
        :placeholder="style.fontSize === null ? '多个值' : '默认'"
        :min="MIN_FONT_SIZE"
        :max="MAX_FONT_SIZE"
        :precision="0"
        @change="(n) => emit('change', { fontSize: n ?? null })"
      />
      <el-button
        size="small"
        aria-label="恢复默认字号"
        :disabled="readonly"
        @click="emit('change', { fontSize: null })"
      >
        默认
      </el-button>
    </div>
    <div>
      <el-checkbox
        v-for="(label, key) in flags"
        :key="key"
        :disabled="readonly"
        :indeterminate="style[key] === null"
        :model-value="style[key] === true"
        @change="(v) => emit('change', { [key]: v === true })"
      >
        {{ label }}{{ style[key] === null ? '（多个值）' : '' }}
      </el-checkbox>
    </div>
    <report-color-input
      v-for="(label, key) in colors"
      :key="`${key}-${rangeLabel(range)}`"
      :label="label"
      :value="style[key]"
      :readonly="readonly"
      @change="(v) => emit('change', { [key]: v })"
    />
    <div class="line">
      <strong>边框</strong>
      <label>
        线条
        <select
          v-model="weight"
          :disabled="readonly"
          aria-label="边框粗细"
        >
          <option
            v-for="(label, key) in BORDER_LABELS"
            :key="key"
            :value="key"
          >{{ label }}</option>
        </select>
      </label>
      <el-button
        size="small"
        :disabled="readonly"
        @click="apply('all')"
      >
        全部
      </el-button>
      <el-button
        size="small"
        :disabled="readonly"
        @click="apply('outside')"
      >
        外框
      </el-button>
      <el-button
        size="small"
        :disabled="readonly"
        @click="emit('change', { border: { target: 'all', line: null } })"
      >
        无
      </el-button>
    </div>
    <report-color-input
      label="边框颜色"
      :readonly="readonly"
      :value="color ?? '#000000'"
      @change="(v) => color = v ?? undefined"
    />
    <span>选好粗细和颜色后，点击要设置的边。</span>
    <div
      v-for="{ side, value } in style.sides"
      :key="side"
      class="line"
    >
      <el-button
        size="small"
        :disabled="readonly"
        @click="apply(side)"
      >
        {{ sides[side] }}边
      </el-button>
      <span>{{ value === null ? '多个值' : value ?? '无' }}</span>
      <el-button
        size="small"
        :aria-label="`清除${sides[side]}边`"
        :disabled="readonly || value === undefined"
        @click="emit('change', { border: { target: side, line: null } })"
      >
        清除
      </el-button>
    </div>
  </section>
</template>

<style scoped>
.appearance {
  display: grid;
  gap: 8px;
  padding: 12px 14px;
  border: 1px solid var(--el-border-color-lighter);
  border-radius: 4px;
  font-size: 12px;
  color: var(--el-text-color-regular);
}
.line {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 4px;
  flex-wrap: wrap;
}
.line .el-button {
  margin: 0;
}
</style>
