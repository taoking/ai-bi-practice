<script setup lang="ts">
// SQL editor workbench (PRD US-34, 架构 §3.1):
// - Left: SchemaTree of the active datasource; clicking a table or column inserts a dialect-safe
//   identifier at the current cursor in the editor.
// - Right top: toolbar ("试运行" button, Ctrl/Cmd + Enter hint, dialect badge, 20000-char counter)
//   plus CodeMirror 6 SqlEditor with PG / MySQL dialect switching and error line highlighting.
// - Right bottom: definite-height container (`min-height: 0`) reusing PreviewTable for the first
//   100 dry-run rows, inferred column summary, or structured SQL error banner.
import { computed, ref, watch } from 'vue'
import { ElButton, ElTag } from 'element-plus'
import type { Datasource, QueryResult, SourceTable } from '../../api/types'
import { DATA_TYPE_LABELS } from '../../utils/format'
import ErrorNotice from '../common/ErrorNotice.vue'
import PreviewTable from '../common/PreviewTable.vue'
import SchemaTree, { type SchemaTreeColumnSelection } from '../metadata/SchemaTree.vue'
import SqlEditor from './SqlEditor.vue'
import { extractSqlError, formatErrorLocation, SQL_MAX_LENGTH } from './sqlError'
import { formatColumnRef, formatTableRef } from './sqlInsert'

const DIALECT_LABELS: Readonly<Record<Datasource['type'], string>> = {
  POSTGRESQL: 'PostgreSQL',
  MYSQL: 'MySQL',
  MARIADB: 'MariaDB',
}

const props = withDefaults(
  defineProps<{
    /** Active datasource; determines the schema tree and SQL dialect. */
    datasource: Pick<Datasource, 'id' | 'name' | 'type'>
    /** Current SQL text (v-model). */
    modelValue: string
    /** Dry-run result (first 100 rows and inferred columns). */
    result?: QueryResult | null
    /** Dry-run or save error (ApiError, SqlErrorInfo, or Error). */
    error?: unknown
    /** Whether a dry-run request is currently in flight. */
    running?: boolean
    /** Read-only editor mode (disables editing and schema insertion). */
    readonly?: boolean
    /** Empty text forwarded to SchemaTree. */
    schemaEmptyText?: string
    /** Editor placeholder text. */
    placeholder?: string
    /** Definite height of the bottom preview/error container (for PreviewTable `height="100%"`). */
    resultHeight?: string
  }>(),
  {
    result: null,
    error: undefined,
    running: false,
    readonly: false,
    schemaEmptyText: '没有表结构，请先让管理员同步元数据',
    placeholder: '输入只读 SELECT 查询语句…',
    resultHeight: '320px',
  },
)

const emit = defineEmits<{
  'update:modelValue': [value: string]
  'dry-run': [sql: string]
  'clear-error': []
}>()

const editorRef = ref<InstanceType<typeof SqlEditor> | null>(null)
const treeRef = ref<InstanceType<typeof SchemaTree> | null>(null)

const errorDismissed = ref(false)
const errorRevision = ref(0)

watch(
  () => props.error,
  (next) => {
    errorDismissed.value = false
    if (next !== null && next !== undefined) {
      errorRevision.value += 1
    }
  },
)

const charCount = computed(() => props.modelValue.length)
const isTooLong = computed(() => charCount.value > SQL_MAX_LENGTH)
const isBlank = computed(() => props.modelValue.trim().length === 0)
const canDryRun = computed(() => !props.running && !isBlank.value && !isTooLong.value)

const parsedError = computed(() => extractSqlError(props.error, props.modelValue))
const activeError = computed(() => (errorDismissed.value ? null : parsedError.value))
const activeErrorLine = computed(() => activeError.value?.location?.line ?? null)
const errorLocationText = computed(() =>
  activeError.value?.location ? formatErrorLocation(activeError.value.location) : '',
)

const schemaHint = computed(() =>
  props.datasource.type === 'POSTGRESQL'
    ? '点击表名（含 schema）或字段名插入光标处'
    : '点击表名或字段名插入光标处',
)

function onSqlChange(next: string): void {
  if (parsedError.value && !errorDismissed.value) {
    errorDismissed.value = true
    emit('clear-error')
  }
  emit('update:modelValue', next)
}

function onEditorClearError(): void {
  if (!errorDismissed.value) {
    errorDismissed.value = true
    emit('clear-error')
  }
}

function triggerDryRun(): void {
  if (!canDryRun.value) return
  emit('dry-run', props.modelValue)
}

function onSelectTable(table: SourceTable): void {
  if (props.readonly || props.running) return
  editorRef.value?.insertText(formatTableRef(table, props.datasource.type))
}

function onSelectColumn(selection: SchemaTreeColumnSelection): void {
  if (props.readonly || props.running) return
  editorRef.value?.insertText(formatColumnRef(selection.column, props.datasource.type))
}

function insertText(snippet: string): void {
  editorRef.value?.insertText(snippet)
}

function focusEditor(): void {
  editorRef.value?.focus()
}

function reloadSchema(): Promise<void> {
  return treeRef.value?.reload() ?? Promise.resolve()
}

defineExpose({
  insertText,
  focusEditor,
  reloadSchema,
})
</script>

<template>
  <div
    class="sql-workbench"
    data-testid="sql-workbench"
  >
    <aside class="sql-workbench__sidebar">
      <div class="sql-workbench__sidebar-head">
        <span class="sql-workbench__sidebar-title">表结构</span>
        <span class="sql-workbench__sidebar-hint">{{ schemaHint }}</span>
      </div>
      <SchemaTree
        ref="treeRef"
        class="sql-workbench__tree"
        :datasource="datasource"
        :empty-text="schemaEmptyText"
        @select="onSelectTable"
        @select-column="onSelectColumn"
      />
    </aside>

    <section class="sql-workbench__main">
      <div class="sql-workbench__toolbar">
        <el-button
          type="primary"
          size="small"
          :loading="running"
          :disabled="!canDryRun"
          data-testid="sql-dry-run"
          @click="triggerDryRun"
        >
          试运行
        </el-button>
        <span
          class="sql-workbench__shortcut"
          data-testid="sql-shortcut-hint"
        >Ctrl/Cmd + Enter</span>
        <el-tag
          size="small"
          type="info"
          effect="plain"
          data-testid="sql-dialect-badge"
        >
          {{ DIALECT_LABELS[datasource.type] }}
        </el-tag>
        <span class="sql-workbench__spacer" />
        <span
          class="sql-workbench__counter"
          :class="{ 'is-exceeded': isTooLong }"
          data-testid="sql-char-count"
        >{{ charCount }} / {{ SQL_MAX_LENGTH }}</span>
        <slot name="toolbar-extra" />
      </div>

      <div
        v-if="isTooLong"
        class="sql-workbench__length-warning"
        role="alert"
        data-testid="sql-length-warning"
      >
        SQL 长度超过 {{ SQL_MAX_LENGTH }} 字符上限，请精简后再试运行或保存。
      </div>

      <SqlEditor
        ref="editorRef"
        :model-value="modelValue"
        :dialect="datasource.type"
        :error-line="activeErrorLine"
        :error-revision="errorRevision"
        :readonly="readonly"
        :disabled="running"
        :placeholder="placeholder"
        @update:model-value="onSqlChange"
        @run="triggerDryRun"
        @clear-error="onEditorClearError"
      />

      <div
        class="sql-workbench__result"
        :style="{ height: resultHeight }"
        data-testid="sql-result-container"
      >
        <div
          v-if="activeError"
          class="sql-workbench__error"
          role="alert"
          data-testid="sql-error-panel"
        >
          <div
            v-if="errorLocationText"
            class="sql-workbench__error-meta"
          >
            <el-tag
              size="small"
              type="danger"
              effect="light"
              data-testid="sql-error-location"
            >
              {{ errorLocationText }}
            </el-tag>
          </div>
          <ErrorNotice
            :message="activeError.message"
            :request-id="activeError.requestId"
          />
          <div
            v-if="activeError.detail"
            class="sql-workbench__error-detail"
            data-testid="sql-error-detail"
          >
            {{ activeError.detail }}
          </div>
        </div>

        <div
          v-else-if="running && !result"
          class="sql-workbench__placeholder"
          data-testid="sql-result-loading"
        >
          正在试运行 SQL…
        </div>

        <template v-else-if="result">
          <div
            class="sql-workbench__result-head"
            data-testid="sql-result-summary"
          >
            <span class="sql-workbench__result-title">试运行结果</span>
            <span class="sql-workbench__result-meta">
              前 100 行预览 · 返回 {{ result.rowCount }} 行 · {{ result.columns.length }} 列
              <template v-if="running">（刷新中…）</template>
            </span>
          </div>
          <div
            v-if="result.columns.length > 0"
            class="sql-workbench__columns"
            data-testid="sql-inferred-columns"
          >
            <span
              v-for="col in result.columns"
              :key="col.key"
              class="sql-workbench__column-chip"
              data-testid="sql-inferred-column"
            >
              <span class="sql-workbench__column-name">{{ col.label }}</span>
              <span class="sql-workbench__column-type">{{ DATA_TYPE_LABELS[col.dataType] }}</span>
            </span>
          </div>
          <div class="sql-workbench__preview">
            <PreviewTable :result="result" />
          </div>
        </template>

        <div
          v-else
          class="sql-workbench__placeholder"
          data-testid="sql-result-empty"
        >
          点击「试运行」或按 Ctrl/Cmd + Enter 查看前 100 行结果与推导字段；仅支持单条只读 SELECT 语句。
        </div>
      </div>
    </section>
  </div>
</template>

<style scoped>
.sql-workbench {
  display: flex;
  gap: 16px;
  min-height: 560px;
}

.sql-workbench__sidebar {
  display: flex;
  flex: 0 0 280px;
  flex-direction: column;
  gap: 8px;
  min-height: 0;
  max-height: 680px;
  padding-right: 16px;
  border-right: 1px solid var(--el-border-color-lighter);
}

.sql-workbench__sidebar-head {
  display: flex;
  flex-direction: column;
  gap: 2px;
}

.sql-workbench__sidebar-title {
  font-size: 14px;
  font-weight: 600;
}

.sql-workbench__sidebar-hint {
  font-size: 12px;
  color: var(--el-text-color-secondary);
}

.sql-workbench__tree {
  flex: 1;
  min-height: 0;
}

.sql-workbench__main {
  display: flex;
  flex: 1;
  flex-direction: column;
  gap: 10px;
  min-width: 0;
  min-height: 0;
}

.sql-workbench__toolbar {
  display: flex;
  flex-wrap: wrap;
  gap: 8px;
  align-items: center;
}

.sql-workbench__shortcut {
  font-size: 12px;
  color: var(--el-text-color-secondary);
}

.sql-workbench__spacer {
  flex: 1;
}

.sql-workbench__counter {
  font-size: 12px;
  font-variant-numeric: tabular-nums;
  color: var(--el-text-color-secondary);
}

.sql-workbench__counter.is-exceeded {
  font-weight: 600;
  color: var(--el-color-danger);
}

.sql-workbench__length-warning {
  padding: 6px 10px;
  font-size: 12px;
  color: var(--el-color-danger);
  background: var(--el-color-danger-light-9);
  border: 1px solid var(--el-color-danger-light-7);
  border-radius: 4px;
}

/* Definite height + min-height: 0 so PreviewTable (`height="100%"`) fills and scrolls cleanly. */
.sql-workbench__result {
  display: flex;
  flex-direction: column;
  gap: 8px;
  min-height: 0;
  padding: 12px;
  box-sizing: border-box;
  border: 1px solid var(--el-border-color-lighter);
  border-radius: 4px;
  background: var(--el-bg-color);
}

.sql-workbench__error {
  display: flex;
  flex-direction: column;
  gap: 6px;
  padding: 10px 12px;
  color: var(--el-color-danger);
  background: var(--el-color-danger-light-9);
  border: 1px solid var(--el-color-danger-light-7);
  border-radius: 4px;
  overflow: auto;
}

.sql-workbench__error-meta {
  display: flex;
  gap: 6px;
  align-items: center;
}

.sql-workbench__error-detail {
  font-size: 12px;
  color: var(--el-text-color-regular);
}

.sql-workbench__result-head {
  display: flex;
  gap: 12px;
  align-items: baseline;
  flex: none;
}

.sql-workbench__result-title {
  font-size: 13px;
  font-weight: 600;
}

.sql-workbench__result-meta {
  font-size: 12px;
  color: var(--el-text-color-secondary);
}

.sql-workbench__columns {
  display: flex;
  flex: none;
  flex-wrap: wrap;
  gap: 6px;
  max-height: 64px;
  overflow: auto;
}

.sql-workbench__column-chip {
  display: inline-flex;
  gap: 4px;
  align-items: center;
  padding: 2px 6px;
  font-size: 12px;
  background: var(--el-fill-color-light);
  border: 1px solid var(--el-border-color-lighter);
  border-radius: 3px;
}

.sql-workbench__column-name {
  font-family: ui-monospace, SFMono-Regular, Menlo, Monaco, Consolas, monospace;
}

.sql-workbench__column-type {
  color: var(--el-text-color-secondary);
}

.sql-workbench__preview {
  flex: 1;
  min-height: 0;
}

.sql-workbench__placeholder {
  display: flex;
  flex: 1;
  align-items: center;
  justify-content: center;
  padding: 16px;
  font-size: 13px;
  color: var(--el-text-color-secondary);
  text-align: center;
}
</style>
