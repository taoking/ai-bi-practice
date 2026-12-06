<script setup lang="ts">
// Schema tree of one datasource (US-16, US-34): datasource → schema → table / view → column (name, type).
// Shared by the datasource detail page, the single-table dataset create page (#145), and the SQL
// editor workbench (#186).
//
// - Tables come from the last metadata sync in one request (not paged, at most the sync limit);
//   the table name search filters them here, with the same rule as the API's `q` (trimmed,
//   case-insensitive substring), so typing sends no requests.
// - Columns load when a table is expanded and are kept until `reload()` or another datasource.
// - Clicking a table or view emits `select`; clicking a column emits `select-column` with both the
//   parent table and column so the SQL editor can insert it at the cursor.
import { computed, onBeforeUnmount, ref, watch } from 'vue'
import { ElButton, ElInput, ElTree, type LoadFunction } from 'element-plus'
import { listSourceColumns, listSourceTables } from '../../api/endpoints/datasources'
import { isAbortError, isApiError } from '../../api/errors'
import type { Id, SourceColumn, SourceTable, SourceTableList } from '../../api/types'
import { handleApiError } from '../../utils/handleError'
import { DATA_TYPE_LABELS } from '../../utils/format'
import ErrorNotice from '../common/ErrorNotice.vue'

const props = withDefaults(
  defineProps<{
    datasource: { id: Id; name: string }
    /** The selected table, highlighted in the tree. */
    selected?: Pick<SourceTable, 'schema' | 'name'> | null
    /** Shown when the last sync found no tables, or there was no sync yet. */
    emptyText?: string
  }>(),
  { selected: null, emptyText: '没有表结构，请先让管理员同步元数据' },
)

/** Payload emitted when a column node is clicked (US-34 SQL editor insertion). */
export interface SchemaTreeColumnSelection {
  table: SourceTable
  column: SourceColumn
}

const emit = defineEmits<{
  select: [table: SourceTable]
  'select-column': [selection: SchemaTreeColumnSelection]
}>()

/** Longest search, as the API's `q` (openapi.yaml `Q`). */
const MAX_QUERY_LENGTH = 64

type TreeItem =
  | { kind: 'datasource'; key: string; label: string; leaf: false }
  | { kind: 'schema'; key: string; label: string; leaf: false; count: number }
  | { kind: 'table'; key: string; label: string; leaf: false; table: SourceTable }
  | { kind: 'column'; key: string; label: string; leaf: true; table: SourceTable; column: SourceColumn }

const ROOT_KEY = 'datasource'
/** el-tree reads labels and leaf flags from these item fields. */
const TREE_PROPS = { label: 'label', isLeaf: 'leaf' }
const schemaKey = (schema: string) => `schema:${schema}`
const tableKey = (t: Pick<SourceTable, 'schema' | 'name'>) => `table:${JSON.stringify([t.schema, t.name])}`

const tables = ref<SourceTableList | null>(null)
const loading = ref(false)
const loadError = ref<{ message: string; requestId?: string } | null>(null)
const query = ref('')
/** Bumped to rebuild the lazy tree (new search, reload). */
const treeVersion = ref(0)
/** Columns by table key; survive a new search, dropped on reload. */
const columnCache = new Map<string, SourceColumn[]>()
let controller: AbortController | null = null
/** Ignores column responses that belong to an older load. */
let generation = 0

const needle = computed(() => query.value.trim().toLowerCase())

const visibleTables = computed<SourceTable[]>(() => {
  const items = tables.value?.items ?? []
  const q = needle.value
  return q ? items.filter((t) => t.name.toLowerCase().includes(q)) : items
})

/** Schemas in API order (sorted by schema, then table) with their visible tables. */
const schemas = computed(() => {
  const bySchema = new Map<string, SourceTable[]>()
  for (const t of visibleTables.value) {
    const list = bySchema.get(t.schema)
    if (list) list.push(t)
    else bySchema.set(t.schema, [t])
  }
  return bySchema
})

/** Open the datasource node; open schemas too while searching or when there is just one. */
const expandedKeys = computed(() => {
  const keys = [ROOT_KEY]
  if (needle.value || schemas.value.size === 1) keys.push(...[...schemas.value.keys()].map(schemaKey))
  return keys
})

const isEmpty = computed(() => tables.value !== null && tables.value.items.length === 0)
const noMatch = computed(() => !isEmpty.value && tables.value !== null && visibleTables.value.length === 0)

async function loadTables(): Promise<void> {
  controller?.abort()
  const c = new AbortController()
  controller = c
  generation += 1
  columnCache.clear()
  loading.value = true
  loadError.value = null
  try {
    const result = await listSourceTables(props.datasource.id, {}, c.signal)
    if (controller !== c) return
    tables.value = result
    treeVersion.value += 1
  } catch (e) {
    if (isAbortError(e) || controller !== c) return
    tables.value = null
    loadError.value = isApiError(e) ? { message: e.message, requestId: e.requestId } : { message: '表结构加载失败' }
  } finally {
    if (controller === c) loading.value = false
  }
}

const load: LoadFunction = (node, resolve, reject) => {
  const item = node.data as TreeItem | undefined
  if (node.level === 0) {
    resolve([{ kind: 'datasource', key: ROOT_KEY, label: props.datasource.name, leaf: false } satisfies TreeItem])
  } else if (item?.kind === 'datasource') {
    resolve(
      [...schemas.value].map(
        ([schema, list]): TreeItem => ({ kind: 'schema', key: schemaKey(schema), label: schema, leaf: false, count: list.length }),
      ),
    )
  } else if (item?.kind === 'schema') {
    resolve(
      (schemas.value.get(item.label) ?? []).map(
        (table): TreeItem => ({ kind: 'table', key: tableKey(table), label: table.name, leaf: false, table }),
      ),
    )
  } else if (item?.kind === 'table') {
    loadColumns(item.table).then((columns) => {
      if (columns) resolve(columns.map((column) => columnItem(item.table, column)))
      else reject()
    }, reject)
  } else {
    resolve([])
  }
}

function columnItem(table: SourceTable, column: SourceColumn): TreeItem {
  return { kind: 'column', key: `${tableKey(table)}:${column.ordinal}`, label: column.name, leaf: true, table, column }
}

/** Columns of a table, from the cache or the API; `null` after an error (the node stays closed). */
async function loadColumns(table: SourceTable): Promise<SourceColumn[] | null> {
  const key = tableKey(table)
  const cached = columnCache.get(key)
  if (cached) return cached
  const gen = generation
  try {
    const columns = await listSourceColumns(props.datasource.id, { schema: table.schema, table: table.name })
    if (gen === generation) columnCache.set(key, columns)
    return columns
  } catch (e) {
    // 404 TABLE: the table left the metadata since the tree was loaded (a new sync).
    if (gen === generation) handleApiError(e)
    return null
  }
}

function onNodeClick(data: TreeItem): void {
  if (data.kind === 'table') emit('select', data.table)
  else if (data.kind === 'column') emit('select-column', { table: data.table, column: data.column })
}

function isSelected(item: TreeItem): boolean {
  return item.kind === 'table' && props.selected !== null && item.key === tableKey(props.selected)
}

// A new search rebuilds the tree from the filtered tables.
watch(needle, () => {
  treeVersion.value += 1
})

watch(
  () => props.datasource.id,
  () => {
    query.value = ''
    tables.value = null
    void loadTables()
  },
  { immediate: true },
)

onBeforeUnmount(() => {
  controller?.abort()
  generation += 1
})

/** Reloads tables (e.g. after a sync); drops loaded columns. */
function reload(): Promise<void> {
  return loadTables()
}

defineExpose({ reload })
</script>

<template>
  <div
    class="schema-tree"
    data-testid="schema-tree"
  >
    <el-input
      v-model="query"
      class="schema-tree__search"
      placeholder="按表名搜索"
      clearable
      :maxlength="MAX_QUERY_LENGTH"
      :disabled="!tables || isEmpty"
      data-testid="schema-tree-search"
    />
    <div
      v-if="tables?.truncated"
      class="schema-tree__truncated"
      data-testid="schema-tree-truncated"
    >
      表数超过上限，只同步了前 {{ tables.items.length }} 张表
    </div>
    <div
      v-if="loading && !tables"
      class="schema-tree__message"
      data-testid="schema-tree-loading"
    >
      加载中…
    </div>
    <div
      v-else-if="loadError"
      class="schema-tree__message"
      data-testid="schema-tree-error"
    >
      <ErrorNotice
        :message="loadError.message"
        :request-id="loadError.requestId"
      />
      <el-button
        size="small"
        data-testid="schema-tree-retry"
        @click="reload"
      >
        重试
      </el-button>
    </div>
    <div
      v-else-if="isEmpty"
      class="schema-tree__message"
      data-testid="schema-tree-empty"
    >
      {{ emptyText }}
    </div>
    <div
      v-else-if="noMatch"
      class="schema-tree__message"
      data-testid="schema-tree-no-match"
    >
      没有名称包含「{{ query.trim() }}」的表
    </div>
    <el-tree
      v-if="tables && !isEmpty && !noMatch"
      :key="treeVersion"
      class="schema-tree__tree"
      lazy
      :load="load"
      node-key="key"
      :props="TREE_PROPS"
      :default-expanded-keys="expandedKeys"
      :expand-on-click-node="true"
      @node-click="onNodeClick"
    >
      <template #default="{ data }">
        <span
          class="schema-tree__node"
          :class="[`schema-tree__node--${data.kind}`, { 'is-selected': isSelected(data) }]"
          :data-test="`node-${data.kind}`"
          :data-key="data.key"
        >
          <span class="schema-tree__label">{{ data.label }}</span>
          <span
            v-if="data.kind === 'schema'"
            class="schema-tree__meta"
          >{{ data.count }}</span>
          <span
            v-else-if="data.kind === 'table' && data.table.type === 'VIEW'"
            class="schema-tree__badge"
            data-test="view-badge"
          >视图</span>
          <span
            v-else-if="data.kind === 'column'"
            class="schema-tree__meta"
            :title="data.column.dbType"
            data-test="column-type"
          >{{ DATA_TYPE_LABELS[data.column.dataType as SourceColumn['dataType']] }}</span>
        </span>
      </template>
    </el-tree>
  </div>
</template>

<style scoped>
.schema-tree {
  display: flex;
  flex-direction: column;
  gap: 8px;
  min-height: 0;
}

.schema-tree__truncated {
  font-size: 12px;
  color: var(--el-color-warning);
}

.schema-tree__message {
  display: flex;
  flex-direction: column;
  gap: 8px;
  align-items: flex-start;
  padding: 8px 0;
  color: var(--el-text-color-secondary);
}

.schema-tree__tree {
  flex: 1;
  min-height: 0;
  overflow: auto;
}

.schema-tree__node {
  display: inline-flex;
  gap: 8px;
  align-items: center;
  min-width: 0;
}

.schema-tree__node--table.is-selected .schema-tree__label {
  font-weight: 600;
  color: var(--el-color-primary);
}

.schema-tree__meta {
  font-size: 12px;
  color: var(--el-text-color-secondary);
}

.schema-tree__badge {
  padding: 0 4px;
  font-size: 12px;
  color: var(--el-color-info);
  border: 1px solid var(--el-border-color);
  border-radius: 2px;
}
</style>
