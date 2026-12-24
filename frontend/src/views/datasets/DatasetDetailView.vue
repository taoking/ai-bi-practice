<script setup lang="ts">
// Dataset detail (PRD US-30～34; ADMIN and EDITOR, 架构 §3.2): name, datasource, source,
// owner, update time; the "字段" tab edits field metadata (US-31), the "预览" tab shows the first
// 100 rows (US-32), and for SQL datasets the "SQL" tab is shown ONLY to ADMIN (`dataset.sql`,
// US-33) so EDITOR never sees the SQL tab or any SQL text.
// - Field editing and deleting follow auth.can('dataset.edit' / 'dataset.delete', dataset): the
//   owner or an ADMIN (AC-01). Others see the fields read-only.
// - Saving fields or SQL sends `version` (PRD §2.7); 409 opens the conflict dialog whose "重新加载"
//   reloads this page. 422 `DATASET_FIELD_IN_USE` on SQL save opens the shared references dialog.
// - Unsaved SQL edits are protected by `useUnsavedGuard` (US-34).
// - No usage grant for the datasource (US-95, 架构 §3.6), even for the owner: the page says so in place
//   and stays; edits not yet saved are kept.
import { computed, onBeforeUnmount, reactive, ref, shallowRef, watch } from 'vue'
import { useRouter } from 'vue-router'
import {
  ElButton,
  ElCheckbox,
  ElInput,
  ElMessage,
  ElOption,
  ElSelect,
  ElTabPane,
  ElTable,
  ElTableColumn,
  ElTabs,
  ElTag,
} from 'element-plus'
import {
  deleteDataset,
  dryRunSqlDataset,
  getDataset,
  updateDataset,
  updateSqlDatasetSql,
} from '../../api/endpoints/datasets'
import { isAbortError, isApiError } from '../../api/errors'
import type { Dataset, DatasetField, FieldRole, QueryResult } from '../../api/types'
import { isSqlDirty, SQL_MAX_LENGTH, SqlWorkbench, useUnsavedGuard } from '../../components/sql'
import NotGrantedNotice from '../../components/common/NotGrantedNotice.vue'
import { useConflictReload } from '../../composables/useConflictReload'
import { useFieldErrors } from '../../composables/useFieldErrors'
import { useAuthStore } from '../../stores/auth'
import { useUiStore } from '../../stores/ui'
import { isNotGranted } from '../../utils/datasourceAccess'
import { AGGREGATION_LABELS, DATA_TYPE_LABELS, formatDateTime } from '../../utils/format'
import { handleApiError } from '../../utils/handleError'
import { checkDescription, checkName, DESCRIPTION_MAX, NAME_MAX } from '../datasources/validation'
import { DATASOURCE_TYPE_LABELS } from '../datasources/labels'
import { confirmDelete, explainDeleteError, sourceLabel } from './datasetLabels'
import DatasetPreview from './DatasetPreview.vue'
import {
  aggregationsFor,
  DISPLAY_NAME_MAX,
  draftErrors,
  FIELD_PATH,
  fieldChanged,
  ROLE_LABELS,
  rolesFor,
  toDraft,
  toUpdate,
  withRole,
  type FieldDraft,
  type FieldPath,
} from './fields'
import { isSqlWorkbenchError } from './sqlErrors'

const props = defineProps<{ datasetId: number }>()

const LIST_ROUTE = '/datasets'

type ErrorPath = 'name' | 'description' | FieldPath

const router = useRouter()
const auth = useAuthStore()
const { fieldErrors: serverErrors, onFieldErrors, clearFieldErrors } = useFieldErrors(
  (p): p is ErrorPath => p === 'name' || p === 'description' || FIELD_PATH.test(p),
)

const dataset = shallowRef<Dataset | null>(null)
const form = reactive({ name: '', description: '' })
const drafts = ref<FieldDraft[]>([])
const tab = ref<'fields' | 'preview' | 'sql'>('fields')
const saving = ref(false)
const deleting = ref(false)
/** What was refused for want of a usage grant (US-95). */
const notGranted = ref<'open' | 'save' | 'delete' | null>(null)
let disposed = false

// ---- SQL tab state (ADMIN + kind === 'SQL' only, PRD US-33) ----

const savedSql = ref('')
const sqlDraft = ref('')
const sqlDryRunResult = shallowRef<QueryResult | null>(null)
const sqlError = shallowRef<unknown>(null)
const sqlDryRunning = ref(false)
const sqlSaving = ref(false)
let dryRunController: AbortController | null = null

const canEdit = computed(() => dataset.value !== null && auth.can('dataset.edit', dataset.value))
const canDelete = computed(() => dataset.value !== null && auth.can('dataset.delete', dataset.value))
const isSqlDataset = computed(() => dataset.value?.kind === 'SQL')
const canEditSql = computed(() => isSqlDataset.value && auth.can('dataset.sql'))
const sqlDatasource = computed(() => {
  const ds = dataset.value
  if (!ds || !canEditSql.value) return null
  return { id: ds.datasourceId, name: ds.datasourceName, type: ds.datasourceType }
})

const sqlDirty = computed(() => canEditSql.value && isSqlDirty(sqlDraft.value, savedSql.value))
const sqlBlank = computed(() => sqlDraft.value.trim().length === 0)
const sqlTooLong = computed(() => sqlDraft.value.length > SQL_MAX_LENGTH)
const canSaveSql = computed(
  () => canEditSql.value && sqlDirty.value && !sqlSaving.value && !sqlBlank.value && !sqlTooLong.value,
)

const unsavedGuard = useUnsavedGuard({ dirty: sqlDirty })

function applyFields(ds: Dataset): void {
  form.name = ds.name
  form.description = ds.description ?? ''
  drafts.value = ds.fields.map(toDraft)
  clearFieldErrors()
}

function apply(ds: Dataset, options: { keepSqlDraft?: boolean } = {}): void {
  const preserveDraft = Boolean(options.keepSqlDraft && sqlDirty.value)
  dataset.value = ds
  applyFields(ds)
  if (ds.kind === 'SQL' && auth.can('dataset.sql')) {
    savedSql.value = ds.sql ?? ''
    if (!preserveDraft) sqlDraft.value = savedSql.value
  } else {
    savedSql.value = ''
    sqlDraft.value = ''
    if (tab.value === 'sql') tab.value = 'fields'
  }
  if (!preserveDraft) sqlError.value = null
}

async function load(): Promise<void> {
  dryRunController?.abort()
  dryRunController = null
  sqlDryRunning.value = false
  sqlDryRunResult.value = null
  sqlError.value = null
  dataset.value = null
  notGranted.value = null
  const id = props.datasetId
  try {
    const ds = await getDataset(id)
    // Left the page, or moved on to another dataset, while this was loading.
    if (disposed || id !== props.datasetId) return
    apply(ds)
  } catch (e) {
    if (disposed || id !== props.datasetId) return
    if (isNotGranted(e)) {
      notGranted.value = 'open'
      return
    }
    handleApiError(e)
    void unsavedGuard.runWithoutGuard(() => router.push(LIST_ROUTE))
  }
}

watch(canEditSql, (allowed) => {
  // Only drop SQL tab/draft when a loaded dataset is not editable as SQL (ignore transient null while reloading).
  if (!allowed && dataset.value !== null) {
    savedSql.value = ''
    sqlDraft.value = ''
    sqlDryRunResult.value = null
    sqlError.value = null
    if (tab.value === 'sql') tab.value = 'fields'
  }
})

// "重新加载（放弃我的修改）" of the conflict dialog (PRD §2.7).
useConflictReload(() => load())

const fields = computed<DatasetField[]>(() => dataset.value?.fields ?? [])

const localErrors = computed<Partial<Record<ErrorPath, string>>>(() => {
  const errors: Partial<Record<ErrorPath, string>> = { ...draftErrors(fields.value, drafts.value) }
  const name = checkName(form.name)
  if (name) errors.name = name
  const description = checkDescription(form.description.trim())
  if (description) errors.description = description
  return errors
})

/** Front-end errors first; the backend's for what the front end did not catch. */
function errorOf(path: ErrorPath): string | undefined {
  return localErrors.value[path] ?? serverErrors.value[path]
}

const hasErrors = computed(() => Object.keys(localErrors.value).length > 0)

const dirty = computed(() => {
  const ds = dataset.value
  if (!ds) return false
  return (
    form.name.trim() !== ds.name ||
    form.description.trim() !== (ds.description ?? '') ||
    ds.fields.some((f, i) => drafts.value[i] !== undefined && fieldChanged(f, drafts.value[i]))
  )
})

// An edit makes the backend's last answer stale.
watch([() => ({ ...form }), drafts], () => clearFieldErrors(), { deep: true })

function setRole(index: number, role: FieldRole): void {
  const field = fields.value[index]
  const draft = drafts.value[index]
  if (!field || !draft) return
  drafts.value[index] = withRole(draft, field.dataType, role)
}

async function save(): Promise<void> {
  const ds = dataset.value
  if (!ds || saving.value || !dirty.value || hasErrors.value) return
  saving.value = true
  notGranted.value = null
  const description = form.description.trim()
  try {
    const saved = await updateDataset(ds.id, {
      name: form.name.trim(),
      description: description === '' ? null : description,
      fields: drafts.value.map(toUpdate),
      version: ds.version,
    })
    if (disposed || props.datasetId !== ds.id) return
    apply(saved, { keepSqlDraft: true })
    ElMessage.success('已保存')
  } catch (e) {
    // Left the page, or moved on to another dataset: this answer is about one no longer shown.
    if (disposed || props.datasetId !== ds.id) return
    if (isNotGranted(e)) {
      notGranted.value = 'save'
      return
    }
    handleApiError(e, { onFieldErrors })
    // Someone deleted it meanwhile: nothing left to edit.
    if (isApiError(e) && e.code === 'NOT_FOUND') void unsavedGuard.runWithoutGuard(() => router.push(LIST_ROUTE))
  } finally {
    saving.value = false
  }
}

function revert(): void {
  if (dataset.value) applyFields(dataset.value)
  notGranted.value = null
}

async function runSqlDryRun(sql: string): Promise<void> {
  const ds = dataset.value
  if (!ds || !canEditSql.value) return
  dryRunController?.abort()
  const c = new AbortController()
  dryRunController = c
  sqlDryRunning.value = true
  sqlError.value = null
  try {
    const result = await dryRunSqlDataset({ datasourceId: ds.datasourceId, sql }, c.signal)
    if (disposed || dryRunController !== c || props.datasetId !== ds.id) return
    sqlDryRunResult.value = result
  } catch (e) {
    if (disposed || isAbortError(e) || dryRunController !== c || props.datasetId !== ds.id) return
    if (isApiError(e) && e.code === 'UNAUTHENTICATED') return
    sqlError.value = e
  } finally {
    if (dryRunController === c) {
      sqlDryRunning.value = false
      dryRunController = null
    }
  }
}

async function saveSql(): Promise<void> {
  const ds = dataset.value
  if (!ds || !canSaveSql.value) return
  sqlSaving.value = true
  sqlError.value = null
  try {
    const saved = await updateSqlDatasetSql(ds.id, { sql: sqlDraft.value, version: ds.version })
    if (disposed || props.datasetId !== ds.id) return
    apply(saved)
    ElMessage.success('已保存 SQL')
  } catch (e) {
    if (disposed || props.datasetId !== ds.id) return
    if (isApiError(e) && e.code === 'UNAUTHENTICATED') return
    if (isApiError(e) && e.code === 'DATASET_FIELD_IN_USE') {
      useUiStore().openReferences(e)
      return
    }
    if (isApiError(e) && e.code === 'VERSION_CONFLICT') {
      handleApiError(e)
      return
    }
    if (isApiError(e) && e.code === 'NOT_FOUND') {
      handleApiError(e)
      void unsavedGuard.runWithoutGuard(() => router.push(LIST_ROUTE))
      return
    }
    if (
      isSqlWorkbenchError(e) ||
      (isApiError(e) && e.code === 'VALIDATION_FAILED' && e.fieldErrors.some((fe) => fe.field === 'sql'))
    ) {
      sqlError.value = e
      return
    }
    handleApiError(e)
  } finally {
    sqlSaving.value = false
  }
}

function revertSql(): void {
  sqlDraft.value = savedSql.value
  sqlError.value = null
}

async function remove(): Promise<void> {
  const ds = dataset.value
  if (!ds || deleting.value) return
  if (!(await confirmDelete(ds.name))) return
  deleting.value = true
  notGranted.value = null
  try {
    await deleteDataset(ds.id)
    ElMessage.success(`已删除「${ds.name}」`)
    await unsavedGuard.runWithoutGuard(() => router.push(LIST_ROUTE))
  } catch (e) {
    if (isNotGranted(e) && !disposed && props.datasetId === ds.id) {
      notGranted.value = 'delete'
      return
    }
    if (explainDeleteError(ds.name, e) === 'gone') void unsavedGuard.runWithoutGuard(() => router.push(LIST_ROUTE))
  } finally {
    deleting.value = false
  }
}

function back(): void {
  void router.push(LIST_ROUTE)
}

watch(() => props.datasetId, () => void load(), { immediate: true })

onBeforeUnmount(() => {
  disposed = true
  dryRunController?.abort()
})
</script>

<template>
  <section class="dataset-detail-view">
    <div class="dataset-detail-view__head">
      <el-button
        link
        data-test="back"
        @click="back"
      >
        ← 数据集
      </el-button>
      <template v-if="dataset">
        <h2
          class="dataset-detail-view__title"
          data-test="title"
        >
          {{ dataset.name }}
        </h2>
        <span class="dataset-detail-view__spacer" />
        <el-button
          v-if="canDelete"
          type="danger"
          plain
          :loading="deleting"
          :disabled="deleting"
          data-test="delete"
          @click="remove"
        >
          删除
        </el-button>
      </template>
    </div>

    <not-granted-notice v-if="notGranted === 'open' || notGranted === 'delete'">
      {{ notGranted === 'open' ? '用这个数据集做好的图表和仪表盘仍可以查看。' : '数据集没有删除。' }}
    </not-granted-notice>

    <div
      v-if="!dataset && notGranted === null"
      class="dataset-detail-view__loading"
      data-test="loading"
    >
      加载中…
    </div>
    <template v-else-if="dataset">
      <dl
        class="dataset-detail-view__info"
        data-test="info"
      >
        <dt>数据源</dt>
        <dd data-test="info-datasource">
          {{ dataset.datasourceName }}
          <el-tag size="small">
            {{ DATASOURCE_TYPE_LABELS[dataset.datasourceType] }}
          </el-tag>
        </dd>
        <dt>来源表</dt>
        <dd data-test="info-source">
          {{ sourceLabel(dataset) }}
        </dd>
        <dt>所有者</dt>
        <dd data-test="info-owner">
          {{ dataset.ownerName }}
        </dd>
        <dt>更新时间</dt>
        <dd data-test="info-updated">
          {{ formatDateTime(dataset.updatedAt) }}
        </dd>
      </dl>

      <el-tabs
        v-model="tab"
        class="dataset-detail-view__tabs"
      >
        <el-tab-pane
          label="字段"
          name="fields"
        >
          <div
            v-if="canEdit"
            class="dataset-detail-view__form"
          >
            <label class="dataset-detail-view__row">
              <span class="dataset-detail-view__label">名称</span>
              <span class="dataset-detail-view__control">
                <el-input
                  v-model="form.name"
                  :maxlength="NAME_MAX"
                  data-test="name-input"
                />
                <span
                  v-if="errorOf('name')"
                  class="dataset-detail-view__error"
                  data-test="error-name"
                >{{ errorOf('name') }}</span>
              </span>
            </label>
            <label class="dataset-detail-view__row">
              <span class="dataset-detail-view__label">描述</span>
              <span class="dataset-detail-view__control">
                <el-input
                  v-model="form.description"
                  :maxlength="DESCRIPTION_MAX"
                  placeholder="可选"
                  data-test="description-input"
                />
                <span
                  v-if="errorOf('description')"
                  class="dataset-detail-view__error"
                  data-test="error-description"
                >{{ errorOf('description') }}</span>
              </span>
            </label>
          </div>
          <p
            v-else-if="dataset.description"
            class="dataset-detail-view__description"
            data-test="description"
          >
            {{ dataset.description }}
          </p>

          <el-table
            :data="fields"
            row-key="id"
            border
            size="small"
            data-test="fields"
          >
            <el-table-column
              label="源列名"
              prop="columnName"
              min-width="140"
            >
              <template #default="{ row }">
                <span data-test="column-name">{{ row.columnName }}</span>
              </template>
            </el-table-column>
            <el-table-column
              label="类型"
              width="90"
            >
              <template #default="{ row }">
                <span data-test="data-type">{{ DATA_TYPE_LABELS[(row as DatasetField).dataType] }}</span>
              </template>
            </el-table-column>
            <el-table-column
              label="显示名"
              min-width="170"
            >
              <template #default="{ $index }">
                <template v-if="canEdit && drafts[$index]">
                  <el-input
                    v-model="drafts[$index].displayName"
                    size="small"
                    :maxlength="DISPLAY_NAME_MAX"
                    data-test="display-name-input"
                  />
                  <div
                    v-if="errorOf(`fields[${$index}].displayName`)"
                    class="dataset-detail-view__error"
                    data-test="error-display-name"
                  >
                    {{ errorOf(`fields[${$index}].displayName`) }}
                  </div>
                </template>
                <span
                  v-else
                  data-test="display-name"
                >{{ drafts[$index]?.displayName }}</span>
              </template>
            </el-table-column>
            <el-table-column
              label="角色"
              width="110"
            >
              <template #default="{ row, $index }">
                <template v-if="canEdit && drafts[$index]">
                  <el-select
                    :model-value="drafts[$index].role"
                    size="small"
                    :disabled="rolesFor((row as DatasetField).dataType).length < 2"
                    data-test="role-select"
                    @update:model-value="setRole($index, $event as FieldRole)"
                  >
                    <el-option
                      v-for="r in rolesFor((row as DatasetField).dataType)"
                      :key="r"
                      :label="ROLE_LABELS[r]"
                      :value="r"
                    />
                  </el-select>
                  <!-- Only the backend reports role errors (e.g. an UNKNOWN field as a measure). -->
                  <div
                    v-if="errorOf(`fields[${$index}].role`)"
                    class="dataset-detail-view__error"
                    data-test="error-role"
                  >
                    {{ errorOf(`fields[${$index}].role`) }}
                  </div>
                </template>
                <span
                  v-else
                  data-test="role"
                >{{ drafts[$index] ? ROLE_LABELS[drafts[$index].role] : '' }}</span>
              </template>
            </el-table-column>
            <el-table-column
              label="默认聚合"
              width="130"
            >
              <template #default="{ row, $index }">
                <template v-if="drafts[$index]?.role === 'MEASURE'">
                  <template v-if="canEdit">
                    <el-select
                      v-model="drafts[$index].defaultAggregation"
                      size="small"
                      data-test="aggregation-select"
                    >
                      <el-option
                        v-for="a in aggregationsFor((row as DatasetField).dataType)"
                        :key="a"
                        :label="AGGREGATION_LABELS[a]"
                        :value="a"
                      />
                    </el-select>
                    <div
                      v-if="errorOf(`fields[${$index}].defaultAggregation`)"
                      class="dataset-detail-view__error"
                      data-test="error-aggregation"
                    >
                      {{ errorOf(`fields[${$index}].defaultAggregation`) }}
                    </div>
                  </template>
                  <span
                    v-else
                    data-test="aggregation"
                  >{{ drafts[$index].defaultAggregation ? AGGREGATION_LABELS[drafts[$index].defaultAggregation] : '' }}</span>
                </template>
                <span
                  v-else
                  class="dataset-detail-view__muted"
                  data-test="aggregation"
                >—</span>
              </template>
            </el-table-column>
            <el-table-column
              label="隐藏"
              width="70"
              align="center"
            >
              <template #default="{ $index }">
                <el-checkbox
                  v-if="canEdit && drafts[$index]"
                  v-model="drafts[$index].hidden"
                  data-test="hidden-checkbox"
                />
                <span
                  v-else
                  data-test="hidden"
                >{{ drafts[$index]?.hidden ? '是' : '' }}</span>
              </template>
            </el-table-column>
            <el-table-column
              label="描述"
              min-width="200"
            >
              <template #default="{ $index }">
                <template v-if="canEdit && drafts[$index]">
                  <el-input
                    v-model="drafts[$index].description"
                    size="small"
                    :maxlength="DESCRIPTION_MAX"
                    placeholder="可选"
                    data-test="field-description-input"
                  />
                  <div
                    v-if="errorOf(`fields[${$index}].description`)"
                    class="dataset-detail-view__error"
                    data-test="error-field-description"
                  >
                    {{ errorOf(`fields[${$index}].description`) }}
                  </div>
                </template>
                <span
                  v-else
                  data-test="field-description"
                >{{ drafts[$index]?.description }}</span>
              </template>
            </el-table-column>
          </el-table>

          <not-granted-notice
            v-if="notGranted === 'save'"
            class="dataset-detail-view__save-refused"
          >
            数据集没有保存，页面上的修改还在。
          </not-granted-notice>
          <div
            v-if="canEdit"
            class="dataset-detail-view__actions"
          >
            <span
              v-if="dirty && hasErrors"
              class="dataset-detail-view__error"
              data-test="save-blocked"
            >先改正标红的内容再保存</span>
            <el-button
              :disabled="!dirty || saving"
              data-test="revert"
              @click="revert"
            >
              还原
            </el-button>
            <el-button
              type="primary"
              :loading="saving"
              :disabled="!dirty || hasErrors || saving"
              data-test="save"
              @click="save"
            >
              保存
            </el-button>
          </div>
        </el-tab-pane>
        <el-tab-pane
          label="预览"
          name="preview"
          lazy
        >
          <div class="dataset-detail-view__preview">
            <DatasetPreview
              :dataset-id="dataset.id"
              :kind="dataset.kind"
              :version="dataset.version"
            />
          </div>
        </el-tab-pane>
        <el-tab-pane
          v-if="canEditSql && sqlDatasource"
          label="SQL"
          name="sql"
          lazy
        >
          <div
            class="dataset-detail-view__sql"
            data-test="sql-tab-panel"
          >
            <SqlWorkbench
              v-model="sqlDraft"
              :datasource="sqlDatasource"
              :result="sqlDryRunResult"
              :error="sqlError"
              :running="sqlDryRunning"
              @dry-run="runSqlDryRun"
              @clear-error="sqlError = null"
            />
            <div class="dataset-detail-view__sql-actions">
              <span class="dataset-detail-view__sql-hint">
                保存 SQL 将重新推导字段：保留列沿用原设置，新增列按默认值加入；移除已被引用的列将被阻止。
              </span>
              <el-button
                :disabled="!sqlDirty || sqlSaving"
                data-test="sql-revert"
                @click="revertSql"
              >
                还原
              </el-button>
              <el-button
                type="primary"
                :loading="sqlSaving"
                :disabled="!canSaveSql"
                data-test="sql-save"
                @click="saveSql"
              >
                保存 SQL
              </el-button>
            </div>
          </div>
        </el-tab-pane>
      </el-tabs>
    </template>
  </section>
</template>

<style scoped>
.dataset-detail-view {
  display: flex;
  flex-direction: column;
  gap: 12px;
}

.dataset-detail-view__head {
  display: flex;
  gap: 12px;
  align-items: center;
}

.dataset-detail-view__title {
  margin: 0;
  font-size: 20px;
}

.dataset-detail-view__spacer {
  flex: 1;
}

.dataset-detail-view__info {
  display: grid;
  grid-template-columns: max-content 1fr max-content 1fr;
  gap: 8px 16px;
  margin: 0;
  color: var(--el-text-color-regular);
}

.dataset-detail-view__info dt {
  color: var(--el-text-color-secondary);
}

.dataset-detail-view__info dd {
  display: flex;
  gap: 8px;
  align-items: center;
  margin: 0;
}

.dataset-detail-view__form {
  display: flex;
  flex-direction: column;
  gap: 8px;
  max-width: 640px;
  margin-bottom: 12px;
}

.dataset-detail-view__row {
  display: flex;
  gap: 12px;
  align-items: flex-start;
}

.dataset-detail-view__label {
  flex: 0 0 48px;
  line-height: 32px;
  color: var(--el-text-color-secondary);
}

.dataset-detail-view__control {
  display: flex;
  flex: 1;
  flex-direction: column;
}

.dataset-detail-view__description {
  margin: 0 0 12px;
  color: var(--el-text-color-regular);
}

.dataset-detail-view__error {
  font-size: 12px;
  line-height: 1.5;
  color: var(--el-color-danger);
}

.dataset-detail-view__muted {
  color: var(--el-text-color-placeholder);
}

.dataset-detail-view__save-refused {
  margin-top: 12px;
}

.dataset-detail-view__actions {
  display: flex;
  gap: 8px;
  align-items: center;
  justify-content: flex-end;
  margin-top: 12px;
}

/* PreviewTable fills its parent, so the parent needs a definite height (#144). */
.dataset-detail-view__preview {
  height: 480px;
}

.dataset-detail-view__sql {
  display: flex;
  flex-direction: column;
  gap: 12px;
}

.dataset-detail-view__sql-actions {
  display: flex;
  flex-wrap: wrap;
  gap: 8px;
  align-items: center;
  justify-content: flex-end;
}

.dataset-detail-view__sql-hint {
  flex: 1;
  font-size: 12px;
  color: var(--el-text-color-secondary);
}

.dataset-detail-view__loading {
  padding: 24px 0;
  color: var(--el-text-color-secondary);
}
</style>
