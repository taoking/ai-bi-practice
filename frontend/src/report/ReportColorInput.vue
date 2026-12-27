<script setup lang="ts">
import { computed, ref, watch } from 'vue'
import { ElButton, ElColorPicker, ElInput } from 'element-plus'
import { isReportColor } from './styleLimits'

const props = defineProps<{ label: string; value?: string | null; readonly: boolean }>()
const emit = defineEmits<{ change: [value: string | null] }>()
const value = computed(() => isReportColor(props.value) ? props.value : undefined)
const invalid = ref(false)
const draft = ref(value.value)
watch(value, (current) => {
  draft.value = current
  invalid.value = false
})

function change(raw: string | null): void {
  if (props.readonly) return
  draft.value = value.value
  invalid.value = !!raw && !isReportColor(raw)
  if (!invalid.value) emit('change', raw ? raw.toUpperCase() : null)
}
</script>

<template>
  <div>
    <div class="report-color">
      <span>{{ label }}</span>
      <el-color-picker
        size="small"
        color-format="hex"
        :show-alpha="false"
        :model-value="value"
        :aria-label="`选择${label}`"
        :disabled="readonly"
        @change="change"
      />
      <el-input
        v-model="draft"
        size="small"
        :aria-label="label"
        :placeholder="props.value === null ? '多个值' : '#RRGGBB'"
        :disabled="readonly"
        @change="change"
        @input="invalid = false"
      />
      <el-button
        size="small"
        :disabled="readonly || props.value === undefined"
        :aria-label="`恢复默认${label}`"
        @click="change(null)"
      >
        默认
      </el-button>
    </div>
    <span
      v-if="invalid"
      role="alert"
    >请输入 #RRGGBB，例如 #2468AC。未应用此次输入。</span>
  </div>
</template>

<style scoped>
.report-color {
  display: grid;
  grid-template-columns: 4em auto 1fr auto;
  gap: 6px;
  align-items: center;
}
[role='alert'] {
  color: var(--el-color-danger);
}
</style>
