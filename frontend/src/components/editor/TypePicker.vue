<script setup lang="ts">
// Chart type picker (US-50): every type of the registry, in registration order, with its icon and
// name. Any type can be picked whatever fields are set (the config panel then says what is missing).
import { computed } from 'vue'
import { ElRadioButton, ElRadioGroup } from 'element-plus'
import type { ChartType } from '../../api/types'
import { chartTypes, type ChartTypeRegistry } from '../../charts/index'

const props = withDefaults(
  defineProps<{ modelValue: ChartType; registry?: ChartTypeRegistry; disabled?: boolean }>(),
  { registry: () => chartTypes, disabled: false },
)

const emit = defineEmits<{ 'update:modelValue': [type: ChartType] }>()

const types = computed(() => props.registry.list().map((m) => ({ type: m.type, label: m.label, icon: m.icon })))
</script>

<template>
  <el-radio-group
    class="type-picker"
    :model-value="modelValue"
    :disabled="disabled"
    aria-label="图表类型"
    data-test="type-picker"
    @update:model-value="(v) => emit('update:modelValue', v as ChartType)"
  >
    <el-radio-button
      v-for="t in types"
      :key="t.type"
      :value="t.type"
      :data-test="`type-${t.type}`"
    >
      <span class="type-picker__option">
        <component
          :is="t.icon"
          class="type-picker__icon"
          aria-hidden="true"
        />
        <span>{{ t.label }}</span>
      </span>
    </el-radio-button>
  </el-radio-group>
</template>

<style scoped>
.type-picker {
  flex-wrap: wrap;
}

.type-picker__option {
  display: inline-flex;
  align-items: center;
  gap: 4px;
}

.type-picker__icon {
  width: 16px;
  height: 16px;
}
</style>
