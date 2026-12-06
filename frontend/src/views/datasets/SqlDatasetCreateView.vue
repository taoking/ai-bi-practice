<script setup lang="ts">
// New SQL dataset (PRD US-33, US-34, US-19; ADMIN only, 架构 §3.2):
// pick a datasource → write a read-only SELECT in SqlWorkbench (SchemaTree + dialect highlighting)
// → dry-run to inspect the first 100 rows and inferred columns → name / describe → save and open
// the created dataset detail page.
import { computed, onBeforeUnmount, reactive, ref, shallowRef, watch } from 'vue'
import { useRouter } from 'vue-router'
import {
  ElAlert,
  ElButton,
  ElForm,
  ElFormItem,
  ElInput,
  ElMessage,
  ElOption,
  ElSelect,
  type FormInstance,
  type FormRules,
} from 'element-plus'
import { createSqlDataset, dryRunSqlDataset } from '../../api/endpoints/datasets'
import { listDatasources } from '../../api/endpoints/datasources'
import { isAbortError, isApiError, notFoundResourceType } from '../../api/errors'
import type { Datasource, QueryResult } from '../../api/types'
import { SQL_MAX_LENGTH, SqlWorkbench, useUnsavedGuard } from '../../components/sql'
import { useFieldErrors } from '../../composables/useFieldErrors'
import { normalizeSearch } from '../../composables/useList'
import { useAuthStore } from '../../stores/auth'
import { handleApiError, showErrorToast } from '../../utils/handleError'
import { DATASOURCE_TYPE_LABELS } from '../datasources/labels'
import { checkDescription, checkName, DESCRIPTION_MAX, formValidator, NAME_MAX } from '../datasources/validation'
import { isSqlWorkbenchError, splitSqlValidationErrors } from './sqlErrors'

const LIST_ROUTE = '/datasets'
/** Datasources offered per search (the API's largest page). */
const DATASOURCE_PAGE_SIZE = 100

const router = useRouter()
const auth = useAuthStore()
const canSyncMetadata = computed(() => auth.can('datasource.manage'))
const { fieldErrors, onFieldErrors, clearFieldErrors } = useFieldErrors(['name', 'description'])

// ---- Datasource ----

const datasources = shallowRef<Datasource[]>([])
const datasourceTotal = ref(0)
const datasourcesLoading = ref(false)
const datasource = shallowRef<Datasource | null>(null)
let datasourceController: AbortController | null = null

/** Loads the datasources matching `q` (by name, as the API's `q`), sorted by name. */
async function searchDatasources(q = ''): Promise<void> {
  datasourceController?.abort()
  const c = new AbortController()
  datasourceController = c
  datasourcesLoading.value = true
  try {
    const query = normalizeSearch(q)
    const page = await listDatasources(
      { page: 1, size: DATASOURCE_PAGE_SIZE, sort: 'name,asc', ...(query ? { q: query } : {}) },
      c.signal,
    )
    if (datasourceController !== c) return
    datasources.value = page.items
    datasourceTotal.value = page.total
  } catch (e) {
    if (datasourceController !== c) return
    handleApiError(e)
  } finally {
    if (datasourceController === c) datasourcesLoading.value = false
  }
}

/** The selected one stays in the options while a search shows others. */
const datasourceOptions = computed(() => {
  const picked = datasource.value
  if (!picked || datasources.value.some((d) => d.id === picked.id)) return datasources.value
  return [picked, ...datasources.value]
})

const datasourceId = computed<number | undefined>({
  get: () => datasource.value?.id,
  set: (id) => {
    datasource.value = datasourceOptions.value.find((d) => d.id === id) ?? null
  },
})

/** No metadata yet: SchemaTree will be empty, though the admin can still write SQL directly. */
const notSynced = computed(() => datasource.value !== null && !datasource.value.sync.lastSucceededAt)

const notSyncedText = computed(() => {
  const s = datasource.value?.sync
  if (s?.status === 'RUNNING') return '这个数据源正在第一次同步元数据，左侧表结构暂为空，但可直接编写 SQL。'
  return '这个数据源还没有同步元数据，左侧表结构暂为空，但可直接编写 SQL。'
})

const treeEmptyText = computed(() =>
  notSynced.value ? '没有表结构，请先同步元数据' : '数据源里没有表或视图',
)

function openDatasource(): void {
  if (datasource.value) void router.push(`/datasources/${datasource.value.id}`)
}

// ---- SQL workbench & form ----

const sql = ref('')
const dryRunResult = shallowRef<QueryResult | null>(null)
const sqlError = shallowRef<unknown>(null)
const dryRunning = ref(false)
let dryRunController: AbortController | null = null

const formRef = ref<FormInstance>()
const form = reactive({ name: '', description: '' })
const submitting = ref(false)
let disposed = false

const rules: FormRules<typeof form> = {
  name: [{ required: true, validator: formValidator(checkName), trigger: 'blur' }],
  description: [{ validator: formValidator((v: string) => checkDescription(v.trim())), trigger: 'blur' }],
}

const sqlBlank = computed(() => sql.value.trim().length === 0)
const sqlTooLong = computed(() => sql.value.length > SQL_MAX_LENGTH)
const canSave = computed(() => datasource.value !== null && !sqlBlank.value && !sqlTooLong.value && !submitting.value)

const dirty = computed(
  () => sql.value.trim().length > 0 || form.name.trim().length > 0 || form.description.trim().length > 0,
)
const unsavedGuard = useUnsavedGuard({ dirty })

watch(
  () => datasource.value?.id,
  () => {
    dryRunController?.abort()
    dryRunController = null
    dryRunning.value = false
    dryRunResult.value = null
    sqlError.value = null
    clearFieldErrors()
  },
)

watch(form, () => clearFieldErrors())

function clearSqlError(): void {
  sqlError.value = null
}

async function runDryRun(currentSql: string): Promise<void> {
  const ds = datasource.value
  if (!ds) return
  dryRunController?.abort()
  const c = new AbortController()
  dryRunController = c
  dryRunning.value = true
  sqlError.value = null
  try {
    const result = await dryRunSqlDataset({ datasourceId: ds.id, sql: currentSql }, c.signal)
    if (disposed || dryRunController !== c || datasource.value?.id !== ds.id) return
    dryRunResult.value = result
  } catch (e) {
    if (disposed || isAbortError(e) || dryRunController !== c || datasource.value?.id !== ds.id) return
    if (isApiError(e) && e.code === 'UNAUTHENTICATED') return
    sqlError.value = e
  } finally {
    if (dryRunController === c) {
      dryRunning.value = false
      dryRunController = null
    }
  }
}

async function save(): Promise<void> {
  const ds = datasource.value
  if (!ds || submitting.value || sqlBlank.value || sqlTooLong.value) return
  const valid = await formRef.value?.validate().catch(() => false)
  if (valid === false) return
  submitting.value = true
  sqlError.value = null
  const description = form.description.trim()
  try {
    const created = await createSqlDataset({
      name: form.name.trim(),
      ...(description ? { description } : {}),
      datasourceId: ds.id,
      sql: sql.value,
    })
    if (disposed) return
    ElMessage.success(`已新建 SQL 数据集「${created.name}」`)
    await unsavedGuard.runWithoutGuard(() => router.push(`/datasets/${created.id}`))
  } catch (e) {
    if (disposed) return
    if (isApiError(e) && e.code === 'UNAUTHENTICATED') return
    if (isApiError(e) && e.code === 'NOT_FOUND' && notFoundResourceType(e) === 'DATASOURCE') {
      showErrorToast({ message: '这个数据源已被删除，请重新选择。', requestId: e.requestId })
      datasource.value = null
      void searchDatasources()
      return
    }
    if (isApiError(e) && e.code === 'VALIDATION_FAILED') {
      const { hasSqlError, otherFieldErrors } = splitSqlValidationErrors(e)
      if (hasSqlError) {
        sqlError.value = e
        if (Object.keys(otherFieldErrors).length > 0) {
          onFieldErrors(otherFieldErrors, e)
        }
        return
      }
      handleApiError(e, { onFieldErrors })
      return
    }
    if (isSqlWorkbenchError(e)) {
      sqlError.value = e
      return
    }
    handleApiError(e, { onFieldErrors })
  } finally {
    submitting.value = false
  }
}

function cancel(): void {
  void router.push(LIST_ROUTE)
}

void searchDatasources()

onBeforeUnmount(() => {
  disposed = true
  datasourceController?.abort()
  dryRunController?.abort()
})
</script>

<template>
  <section class="sql-dataset-create-view">
    <div class="sql-dataset-create-view__head">
      <el-button
        link
        data-test="back"
        @click="cancel"
      >
        ← 数据集
      </el-button>
      <h2 class="sql-dataset-create-view__title">
        新建 SQL 数据集
      </h2>
    </div>

    <div class="sql-dataset-create-view__datasource">
      <span class="sql-dataset-create-view__label">数据源</span>
      <el-select
        v-model="datasourceId"
        class="sql-dataset-create-view__select"
        placeholder="选择数据源"
        filterable
        remote
        :remote-method="searchDatasources"
        :loading="datasourcesLoading"
        no-data-text="没有数据源"
        no-match-text="没有匹配的数据源"
        data-test="datasource-select"
      >
        <el-option
          v-for="d in datasourceOptions"
          :key="d.id"
          :label="d.name"
          :value="d.id"
        >
          <span>{{ d.name }}</span>
          <span class="sql-dataset-create-view__option-type">{{ DATASOURCE_TYPE_LABELS[d.type] }}</span>
        </el-option>
      </el-select>
      <span
        v-if="datasourceTotal > datasources.length"
        class="sql-dataset-create-view__more"
        data-test="datasource-more"
      >只列出前 {{ datasources.length }} 个，输入名称搜索</span>
      <span
        class="sql-dataset-create-view__readonly-tip"
        data-test="readonly-tip"
      >仅支持单条只读 SELECT 语句；数据源请务必使用只读账号</span>
    </div>

    <el-alert
      v-if="notSynced"
      type="info"
      :closable="false"
      show-icon
      data-test="not-synced"
    >
      <template #title>
        {{ notSyncedText }}
        <el-button
          v-if="canSyncMetadata"
          link
          type="primary"
          data-test="go-sync"
          @click="openDatasource"
        >
          去数据源页同步
        </el-button>
      </template>
    </el-alert>

    <div
      v-if="!datasource"
      class="sql-dataset-create-view__hint"
      data-test="pick-datasource"
    >
      先选择一个数据源，再编写只读 SELECT 语句并试运行
    </div>

    <template v-else>
      <el-form
        ref="formRef"
        :model="form"
        :rules="rules"
        label-width="64px"
        class="sql-dataset-create-view__form"
        data-test="form"
        @submit.prevent="save"
      >
        <div class="sql-dataset-create-view__form-row">
          <el-form-item
            label="名称"
            prop="name"
            :error="fieldErrors.name"
            class="sql-dataset-create-view__name-item"
          >
            <el-input
              v-model="form.name"
              :maxlength="NAME_MAX"
              placeholder="输入数据集名称"
              data-test="name-input"
            />
          </el-form-item>
          <el-form-item
            label="描述"
            prop="description"
            :error="fieldErrors.description"
            class="sql-dataset-create-view__desc-item"
          >
            <el-input
              v-model="form.description"
              :maxlength="DESCRIPTION_MAX"
              placeholder="可选"
              data-test="description-input"
            />
          </el-form-item>
          <div class="sql-dataset-create-view__form-actions">
            <el-button
              type="primary"
              native-type="submit"
              :loading="submitting"
              :disabled="!canSave"
              data-test="save"
            >
              保存
            </el-button>
            <el-button
              data-test="cancel"
              @click="cancel"
            >
              取消
            </el-button>
          </div>
        </div>
      </el-form>

      <SqlWorkbench
        v-model="sql"
        :datasource="datasource"
        :result="dryRunResult"
        :error="sqlError"
        :running="dryRunning"
        :schema-empty-text="treeEmptyText"
        @dry-run="runDryRun"
        @clear-error="clearSqlError"
      />
    </template>
  </section>
</template>

<style scoped>
.sql-dataset-create-view {
  display: flex;
  flex-direction: column;
  gap: 12px;
}

.sql-dataset-create-view__head,
.sql-dataset-create-view__datasource {
  display: flex;
  flex-wrap: wrap;
  gap: 12px;
  align-items: center;
}

.sql-dataset-create-view__title {
  margin: 0;
  font-size: 20px;
}

.sql-dataset-create-view__label {
  font-weight: 600;
}

.sql-dataset-create-view__select {
  width: 320px;
}

.sql-dataset-create-view__option-type {
  float: right;
  margin-left: 12px;
  font-size: 12px;
  color: var(--el-text-color-secondary);
}

.sql-dataset-create-view__more,
.sql-dataset-create-view__readonly-tip {
  font-size: 12px;
  color: var(--el-text-color-secondary);
}

.sql-dataset-create-view__hint {
  padding: 24px 0;
  color: var(--el-text-color-secondary);
}

.sql-dataset-create-view__form {
  padding: 12px 16px 0;
  background: var(--el-fill-color-blank);
  border: 1px solid var(--el-border-color-lighter);
  border-radius: 4px;
}

.sql-dataset-create-view__form-row {
  display: flex;
  flex-wrap: wrap;
  gap: 12px;
  align-items: flex-start;
}

.sql-dataset-create-view__name-item {
  flex: 1 1 260px;
  min-width: 240px;
}

.sql-dataset-create-view__desc-item {
  flex: 1.5 1 320px;
  min-width: 260px;
}

.sql-dataset-create-view__form-actions {
  display: flex;
  gap: 8px;
  align-items: center;
  padding-bottom: 18px;
}
</style>
