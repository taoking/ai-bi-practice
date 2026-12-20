<script setup lang="ts">
// CodeMirror 6 SQL editor wrapper (PRD US-34, ADR-001: codemirror@6.0.2 + @codemirror/lang-sql@6.10.0).
// - Dynamically switches PostgreSQL / MySQL / MariaDB dialect via Compartment without losing document text,
//   cursor selection, or undo history.
// - Highlights the failing SQL line with `Decoration.line` and clears stale highlights as soon as
//   the document changes.
// - Binds Ctrl/Cmd + Enter with highest precedence to trigger dry-run without inserting a blank line.
import { computed, onBeforeUnmount, onMounted, ref, shallowRef, watch } from 'vue'
import { basicSetup, EditorView } from 'codemirror'
import { MariaSQL, MySQL, PostgreSQL, sql } from '@codemirror/lang-sql'
import { Compartment, EditorState, Prec, StateEffect, StateField, type Extension } from '@codemirror/state'
import { Decoration, keymap, placeholder as cmPlaceholder, type DecorationSet } from '@codemirror/view'
import type { DatasourceType } from '../../api/types'
import { computeInsertionText } from './sqlInsert'

const props = withDefaults(
  defineProps<{
    modelValue: string
    /** Datasource SQL dialect. */
    dialect?: DatasourceType
    /** 1-based line number to highlight when a SQL error occurs. */
    errorLine?: number | null
    /** Optional counter bumped by the parent to re-highlight the same line on repeated runs. */
    errorRevision?: number
    placeholder?: string
    readonly?: boolean
    disabled?: boolean
    minHeight?: string
    maxHeight?: string
    ariaLabel?: string
  }>(),
  {
    dialect: 'POSTGRESQL',
    errorLine: null,
    errorRevision: 0,
    placeholder: '输入只读 SELECT 查询语句…',
    readonly: false,
    disabled: false,
    minHeight: '220px',
    maxHeight: '420px',
    ariaLabel: 'SQL 编辑器',
  },
)

const emit = defineEmits<{
  'update:modelValue': [value: string]
  run: []
  'clear-error': []
}>()

const setErrorLineEffect = StateEffect.define<number | null>()

const errorLineDecoration = Decoration.line({
  class: 'cm-sql-error-line',
  attributes: { 'data-sql-error-line': 'true' },
})

const errorLineField = StateField.define<DecorationSet>({
  create() {
    return Decoration.none
  },
  update(decorations, tr) {
    for (const effect of tr.effects) {
      if (effect.is(setErrorLineEffect)) {
        const lineNo = effect.value
        if (lineNo === null || !Number.isInteger(lineNo) || lineNo < 1) {
          return Decoration.none
        }
        const targetLine = Math.min(lineNo, tr.state.doc.lines)
        const line = tr.state.doc.line(targetLine)
        return Decoration.set([errorLineDecoration.range(line.from)])
      }
    }
    // Clear stale highlight as soon as the SQL document is edited (US-34).
    if (tr.docChanged) {
      return Decoration.none
    }
    return decorations
  },
  provide: (field) => EditorView.decorations.from(field),
})

function sqlDialectExtension(dialect: DatasourceType): Extension {
  return sql({
    dialect: { POSTGRESQL: PostgreSQL, MYSQL: MySQL, MARIADB: MariaSQL }[dialect],
    upperCaseKeywords: true,
  })
}

function editableExtension(isReadonly: boolean): Extension {
  return [EditorView.editable.of(!isReadonly), EditorState.readOnly.of(isReadonly)]
}

function editorThemeExtension(minHeight: string, maxHeight: string): Extension {
  return EditorView.theme({
    '&': {
      fontSize: '13px',
      border: '1px solid var(--el-border-color)',
      borderRadius: '4px',
      backgroundColor: 'var(--el-bg-color)',
    },
    '&.cm-focused': {
      outline: 'none',
      borderColor: 'var(--el-color-primary)',
    },
    '.cm-scroller': {
      fontFamily: 'ui-monospace, SFMono-Regular, Menlo, Monaco, Consolas, "Liberation Mono", monospace',
      lineHeight: '1.6',
      minHeight,
      maxHeight,
      overflow: 'auto',
    },
    '.cm-content': {
      padding: '8px 0',
      minHeight,
    },
    '.cm-gutters': {
      backgroundColor: 'var(--el-fill-color-lighter)',
      borderRight: '1px solid var(--el-border-color-lighter)',
      color: 'var(--el-text-color-secondary)',
    },
    '.cm-line.cm-sql-error-line': {
      backgroundColor: 'var(--el-color-danger-light-9, rgba(245, 108, 108, 0.14))',
      boxShadow: 'inset 3px 0 0 var(--el-color-danger, #f56c6c)',
    },
  })
}

const hostRef = ref<HTMLElement | null>(null)
const view = shallowRef<EditorView | null>(null)
const highlightedLine = ref<number | null>(null)
const isReadonly = computed(() => props.readonly || props.disabled)

const dialectCompartment = new Compartment()
const editableCompartment = new Compartment()
const placeholderCompartment = new Compartment()
const themeCompartment = new Compartment()
const contentAttrsCompartment = new Compartment()

let syncingFromProp = false

function applyErrorLine(lineNo: number | null): void {
  const editor = view.value
  if (!editor) return
  if (lineNo === null || !Number.isInteger(lineNo) || lineNo < 1) {
    highlightedLine.value = null
    editor.dispatch({ effects: setErrorLineEffect.of(null) })
    return
  }
  const targetLine = Math.min(lineNo, editor.state.doc.lines)
  const line = editor.state.doc.line(targetLine)
  highlightedLine.value = targetLine
  editor.dispatch({
    effects: [setErrorLineEffect.of(targetLine), EditorView.scrollIntoView(line.from, { y: 'center' })],
  })
}

onMounted(() => {
  if (!hostRef.value) return
  const runKeymap = Prec.highest(
    keymap.of([
      {
        key: 'Mod-Enter',
        run: () => {
          if (!props.disabled) emit('run')
          return true
        },
      },
    ]),
  )

  const state = EditorState.create({
    doc: props.modelValue,
    extensions: [
      runKeymap,
      basicSetup,
      dialectCompartment.of(sqlDialectExtension(props.dialect)),
      editableCompartment.of(editableExtension(isReadonly.value)),
      placeholderCompartment.of(cmPlaceholder(props.placeholder)),
      themeCompartment.of(editorThemeExtension(props.minHeight, props.maxHeight)),
      contentAttrsCompartment.of(EditorView.contentAttributes.of({ 'aria-label': props.ariaLabel })),
      errorLineField,
      EditorView.updateListener.of((update) => {
        if (!update.docChanged) return
        const next = update.state.doc.toString()
        if (!syncingFromProp) {
          if (highlightedLine.value !== null) {
            highlightedLine.value = null
            emit('clear-error')
          }
          if (next !== props.modelValue) {
            emit('update:modelValue', next)
          }
        }
      }),
    ],
  })

  view.value = new EditorView({ state, parent: hostRef.value })
  if (props.errorLine !== null) {
    applyErrorLine(props.errorLine)
  }
})

watch(
  () => props.modelValue,
  (next) => {
    const editor = view.value
    if (!editor) return
    const current = editor.state.doc.toString()
    if (next === current) return
    syncingFromProp = true
    try {
      const sel = editor.state.selection.main
      const anchor = Math.min(sel.anchor, next.length)
      const head = Math.min(sel.head, next.length)
      editor.dispatch({
        changes: { from: 0, to: current.length, insert: next },
        selection: { anchor, head },
      })
      if (highlightedLine.value !== null && props.errorLine === null) {
        highlightedLine.value = null
      }
    } finally {
      syncingFromProp = false
    }
  },
)

watch(
  () => props.dialect,
  (next) => {
    view.value?.dispatch({
      effects: dialectCompartment.reconfigure(sqlDialectExtension(next)),
    })
  },
)

watch(isReadonly, (next) => {
  view.value?.dispatch({
    effects: editableCompartment.reconfigure(editableExtension(next)),
  })
})

watch(
  () => props.placeholder,
  (next) => {
    view.value?.dispatch({
      effects: placeholderCompartment.reconfigure(cmPlaceholder(next)),
    })
  },
)

watch(
  () => [props.minHeight, props.maxHeight] as const,
  ([minHeight, maxHeight]) => {
    view.value?.dispatch({
      effects: themeCompartment.reconfigure(editorThemeExtension(minHeight, maxHeight)),
    })
  },
)

watch(
  () => props.ariaLabel,
  (next) => {
    view.value?.dispatch({
      effects: contentAttrsCompartment.reconfigure(EditorView.contentAttributes.of({ 'aria-label': next })),
    })
  },
)

watch(
  () => [props.errorLine, props.errorRevision] as const,
  ([line]) => {
    applyErrorLine(line ?? null)
  },
)

onBeforeUnmount(() => {
  view.value?.destroy()
  view.value = null
})

/** Inserts `snippet` at the current cursor / selection with smart spacing and focuses the editor. */
function insertText(snippet: string): void {
  const editor = view.value
  if (!editor || isReadonly.value || !snippet) return
  const { from, to } = editor.state.selection.main
  const doc = editor.state.doc.toString()
  const insert = computeInsertionText(doc, from, to, snippet)
  editor.dispatch({
    changes: { from, to, insert },
    selection: { anchor: from + insert.length },
  })
  editor.focus()
}

function focus(): void {
  view.value?.focus()
}

function getSelection(): { from: number; to: number } {
  const main = view.value?.state.selection.main
  return main ? { from: main.from, to: main.to } : { from: 0, to: 0 }
}

function setSelection(anchor: number, head?: number): void {
  const editor = view.value
  if (!editor) return
  const max = editor.state.doc.length
  const clampedAnchor = Math.max(0, Math.min(anchor, max))
  const clampedHead = head === undefined ? clampedAnchor : Math.max(0, Math.min(head, max))
  editor.dispatch({ selection: { anchor: clampedAnchor, head: clampedHead } })
}

function getView(): EditorView | null {
  return view.value
}

defineExpose({
  insertText,
  focus,
  getSelection,
  setSelection,
  setErrorLine: applyErrorLine,
  getView,
})
</script>

<template>
  <div
    ref="hostRef"
    class="sql-editor"
    :class="{ 'is-disabled': disabled, 'is-readonly': readonly }"
    data-testid="sql-editor"
    :data-dialect="dialect"
    :data-error-line="highlightedLine ?? ''"
  />
</template>

<style scoped>
.sql-editor {
  width: 100%;
  min-width: 0;
}

.sql-editor.is-disabled {
  opacity: 0.72;
}
</style>
