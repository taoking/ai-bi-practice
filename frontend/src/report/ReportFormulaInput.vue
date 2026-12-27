<script setup lang="ts">
// Input for the formula of the selected cell (#593, PRD US-96, 架构 §3.7): cells are written by their place (`C4`)
// or inserted by clicking them in the grid (`insertPlace`). What is wrong is said below it while typing, with a
// button that goes there. Before that it is one line high like the inputs of other cells: the grid is below it, and
// would move away between the two clicks of a double click. The state is in `useFormulaDraft`; this has the keyboard
// and the caret.
import { computed, nextTick, ref, watch } from 'vue'
import { ElButton, ElInput } from 'element-plus'
import type { FormulaInputCheck } from './formula/input'

const props = defineProps<{
  text: string
  editing: boolean
  check: FormulaInputCheck
  /** The draft cannot be finished as it is. */
  blocked: boolean
  readonly: boolean
}>()

const emit = defineEmits<{
  start: []
  update: [text: string]
  finish: []
  cancel: []
  /** On to what comes next with the Tab key. */
  leave: []
}>()

/** The last inserted place, until something is typed or the formula is finished: clicking another cell right after it was meant instead. */
let inserted: { start: number; end: number } | null = null

const inputRef = ref<InstanceType<typeof ElInput> | null>(null)
const textarea = (): HTMLTextAreaElement | undefined => inputRef.value?.textarea

const problem = computed(() => props.check.error ?? props.check.missing)
/** An empty formula, or one that only ends too early, is no mistake while it is being typed. */
const isMistake = computed(() => problem.value !== null && !(props.editing && problem.value.incomplete))

watch(
  () => props.editing,
  () => {
    inserted = null
    inputRef.value?.resizeTextarea()
  },
  { flush: 'post' },
)

function select(start: number, end = start): void {
  const el = textarea()
  if (!el) return
  el.focus()
  el.setSelectionRange(start, end)
}

/** With the caret at the end. */
function focusEnd(): void {
  select(props.text.length)
}

/** Selects what the message is about. */
function goToProblem(): void {
  const { index, end } = problem.value ?? {}
  if (typeof index === 'number' && typeof end === 'number') select(index, end)
  else focusEnd()
}

/** Writes the place of a cell at the caret, over what is selected. */
async function insertPlace(place: string): Promise<void> {
  const el = textarea()
  if (!el || props.readonly) return
  let start = el.selectionStart
  const end = el.selectionEnd
  if (inserted && start === end && end === inserted.end) start = inserted.start
  emit('update', props.text.slice(0, start) + place + props.text.slice(end))
  inserted = { start, end: start + place.length }
  await nextTick()
  select(start + place.length)
}

function onInput(value: string): void {
  inserted = null
  emit('update', value)
}

function onKeydown(event: Event | KeyboardEvent): void {
  if (!(event instanceof KeyboardEvent) || event.isComposing) return
  if (event.key === 'Escape' && props.editing) {
    event.preventDefault()
    emit('cancel')
  } else if (event.key === 'Enter' && !event.shiftKey && !event.altKey) {
    event.preventDefault()
    emit('finish')
  } else if (event.key === 'Tab') {
    emit('leave')
  }
}

defineExpose({
  focusEnd,
  goToProblem,
  insertPlace,
  isInput: (target: EventTarget | null) => target !== null && target === textarea(),
})
</script>

<template>
  <div
    class="formula-input"
    :class="{ 'formula-input--editing': editing }"
    data-test="formula-editor"
  >
    <div class="formula-input__row">
      <span
        class="formula-input__sign"
        aria-hidden="true"
      >=</span>
      <el-input
        ref="inputRef"
        class="formula-input__control"
        type="textarea"
        size="small"
        resize="none"
        :autosize="{ minRows: 1, maxRows: editing ? 6 : 1 }"
        :model-value="text"
        :disabled="readonly"
        placeholder="如 C3 / D3 - 1，点表格里的格子可以插入引用"
        spellcheck="false"
        aria-label="公式"
        :aria-describedby="editing ? 'report-formula-message' : undefined"
        :aria-invalid="isMistake"
        data-test="formula-input"
        @update:model-value="onInput"
        @focus="emit('start')"
        @keydown="onKeydown"
      />
      <template v-if="editing">
        <!-- For the mouse; the focus stays in the input, as leaving it would finish the formula. -->
        <el-button
          size="small"
          type="primary"
          tabindex="-1"
          :disabled="blocked"
          data-test="formula-finish"
          @mousedown.prevent
          @click="emit('finish')"
        >
          确认
        </el-button>
        <el-button
          class="formula-input__cancel"
          size="small"
          tabindex="-1"
          data-test="formula-cancel"
          @mousedown.prevent
          @click="emit('cancel')"
        >
          取消
        </el-button>
      </template>
    </div>
    <!-- There all the time, so that the grid does not move when a message comes or goes. -->
    <p
      v-if="editing"
      id="report-formula-message"
      class="formula-input__message"
      :class="{ 'formula-input__message--error': isMistake }"
      aria-live="polite"
      data-test="formula-message"
    >
      <template v-if="problem">
        {{ problem.message }}
        <el-button
          v-if="isMistake && problem.index !== null"
          link
          type="primary"
          size="small"
          data-test="formula-go-to-problem"
          @mousedown.prevent
          @click="goToProblem"
        >
          定位
        </el-button>
      </template>
      <template v-else>
        点表格里的格子插入引用；Enter 确认，Shift+Enter 换行，Esc 取消
      </template>
    </p>
  </div>
</template>

<style scoped>
.formula-input {
  display: flex;
  flex-direction: column;
  gap: 2px;
  min-width: 0;
}

.formula-input__row {
  display: flex;
  align-items: flex-start;
  gap: 6px;
}

.formula-input__sign,
.formula-input__control {
  font-family: ui-monospace, SFMono-Regular, Menlo, Monaco, Consolas, monospace;
}

.formula-input__sign {
  flex: none;
  line-height: 24px;
  color: var(--el-text-color-secondary);
}

.formula-input__control {
  flex: 1;
  min-width: 0;
}

/* One line high, without the padding, where the top of the next line would show. */
.formula-input:not(.formula-input--editing) :deep(.el-textarea__inner) {
  overflow: hidden;
  padding-top: 0;
  padding-bottom: 0;
  line-height: 28px;
  white-space: nowrap;
}

.formula-input__cancel {
  margin-left: 0;
}

.formula-input__message {
  min-height: 20px;
  margin: 0;
  padding-left: 14px;
  font-size: 12px;
  line-height: 20px;
  color: var(--el-text-color-secondary);
}

.formula-input__message--error {
  color: var(--el-color-danger);
}
</style>
