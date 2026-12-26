<script setup lang="ts">
// Editor for the `parts` of a text cell (openapi.yaml `ReportTextContent`): fixed text and parameters in order.
// Changes are emitted as a whole content; without any parameter left it is plain text again.
import { computed } from 'vue'
import { ElButton, ElInput, ElOption, ElSelect } from 'element-plus'
import type { ReportParameter, ReportTextContent, ReportTextPart } from '../api/types'
import { MAX_TEXT_LENGTH } from './gridModel'
import { MAX_TEXT_PARTS, textContentFromParts, validateTextParts } from './parameterOps'

const props = defineProps<{
  parts: readonly ReportTextPart[]
  parameters: readonly ReportParameter[]
  readonly: boolean
}>()

const emit = defineEmits<{ change: [content: ReportTextContent] }>()

const error = computed(() => validateTextParts(props.parts))
const full = computed(() => props.parts.length >= MAX_TEXT_PARTS)

function emitParts(parts: ReportTextPart[]): void {
  emit('change', { type: 'TEXT', text: '', parts })
}

function replaceAt(index: number, part: ReportTextPart): void {
  emitParts(props.parts.map((p, i) => (i === index ? part : p)))
}

function removeAt(index: number): void {
  emit('change', textContentFromParts(props.parts.filter((_, i) => i !== index)))
}

function move(index: number, delta: -1 | 1): void {
  const target = index + delta
  if (target < 0 || target >= props.parts.length) return
  const next = [...props.parts]
  const [part] = next.splice(index, 1)
  next.splice(target, 0, part)
  emitParts(next)
}
</script>

<template>
  <div
    class="text-parts"
    data-test="text-parts"
  >
    <span class="text-parts__label">文字内容（按顺序拼接）</span>
    <ul class="text-parts__list">
      <li
        v-for="(part, index) in parts"
        :key="index"
        class="text-parts__item"
        :data-part-type="part.type"
        data-test="text-part"
      >
        <el-input
          v-if="part.type === 'LITERAL'"
          size="small"
          :model-value="part.text"
          :maxlength="MAX_TEXT_LENGTH"
          :disabled="readonly"
          placeholder="固定文字"
          :aria-label="`第 ${index + 1} 段文字`"
          data-test="text-part-literal"
          @update:model-value="(text: string) => replaceAt(index, { type: 'LITERAL', text })"
        />
        <el-select
          v-else
          size="small"
          :model-value="part.parameterId"
          :disabled="readonly"
          :aria-label="`第 ${index + 1} 段参数`"
          data-test="text-part-parameter"
          @update:model-value="(parameterId: string) => replaceAt(index, { type: 'PARAMETER', parameterId })"
        >
          <el-option
            v-for="p in parameters"
            :key="p.id"
            :value="p.id"
            :label="`参数：${p.name}`"
          />
          <el-option
            v-if="!parameters.some((p) => p.id === part.parameterId)"
            :value="part.parameterId"
            :label="`缺失参数 (${part.parameterId})`"
          />
        </el-select>
        <el-button
          link
          size="small"
          :disabled="readonly || index === 0"
          aria-label="上移"
          data-test="text-part-up"
          @click="move(index, -1)"
        >
          ↑
        </el-button>
        <el-button
          link
          size="small"
          :disabled="readonly || index === parts.length - 1"
          aria-label="下移"
          data-test="text-part-down"
          @click="move(index, 1)"
        >
          ↓
        </el-button>
        <el-button
          link
          type="danger"
          size="small"
          :disabled="readonly"
          data-test="text-part-remove"
          @click="removeAt(index)"
        >
          删除
        </el-button>
      </li>
    </ul>
    <span
      v-if="error"
      class="text-parts__error"
    >{{ error }}</span>
    <div>
      <el-button
        size="small"
        :disabled="readonly || full"
        data-test="text-part-add-literal"
        @click="emitParts([...parts, { type: 'LITERAL', text: '' }])"
      >
        添加文字
      </el-button>
    </div>
  </div>
</template>

<style scoped>
.text-parts {
  display: flex;
  flex-direction: column;
  gap: 6px;
}

.text-parts__label {
  font-size: 12px;
  color: var(--el-text-color-secondary);
}

.text-parts__list {
  display: flex;
  flex-direction: column;
  gap: 6px;
  margin: 0;
  padding: 0;
  list-style: none;
}

.text-parts__item {
  display: flex;
  align-items: center;
  gap: 4px;
}

.text-parts__item :deep(.el-button + .el-button) {
  margin-left: 0;
}

.text-parts__error {
  font-size: 12px;
  color: var(--el-color-danger);
}
</style>
