<script setup lang="ts">
// New single-table dataset (PRD US-30; ADMIN and EDITOR, 架构 §3.2): pick a datasource → pick a
// table in the SchemaTree (#144) → name it (the table name by default) → save. The backend builds
// the fields from the synced metadata with the US-30 defaults; the page then opens the dataset.
// A datasource whose metadata was never synced has no tables: the page says "请先让管理员同步元数据"
// (an ADMIN gets a link to the datasource page to sync it).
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
import { createTableDataset } from '../../api/endpoints/datasets'
import { listDatasources } from '../../api/endpoints/datasources'
import { isApiError, notFoundResourceType } from '../../api/errors'
import type { Datasource, SourceTable } from '../../api/types'
import SchemaTree from '../../components/metadata/SchemaTree.vue'
import TablePreview from '../../components/metadata/TablePreview.vue'
import { useFieldErrors } from '../../composables/useFieldErrors'
import { normalizeSearch } from '../../composables/useList'
import { useAuthStore } from '../../stores/auth'
import { GRANTED_ONLY_NOTICE } from '../../utils/datasourceAccess'
import { handleApiError, showErrorToast } from '../../utils/handleError'
import { DATASOURCE_TYPE_LABELS } from '../datasources/labels'
import { checkDescription, checkName, DESCRIPTION_MAX, formValidator, NAME_MAX } from '../datasources/validation'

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
/** The API lists no datasource at all, as opposed to a search that found nothing. */
const noDatasource = ref(false)
const showGrantedOnly = computed(() => auth.role === 'EDITOR' && noDatasource.value)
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
    if (!query || page.total > 0) noDatasource.value = page.total === 0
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

/** No metadata yet: never synced, or only failed / running syncs so far (US-30). */
const notSynced = computed(() => datasource.value !== null && !datasource.value.sync.lastSucceededAt)

const notSyncedText = computed(() => {
  const s = datasource.value?.sync
  if (s?.status === 'RUNNING') return '这个数据源正在第一次同步元数据，完成后刷新本页再选表。'
  return '这个数据源还没有同步元数据，请先让管理员同步元数据。'
})

const treeEmptyText = computed(() =>
  notSynced.value ? '没有表结构，请先让管理员同步元数据' : '数据源里没有表或视图',
)

function openDatasource(): void {
  if (datasource.value) void router.push(`/datasources/${datasource.value.id}`)
}

// ---- Table and form ----

const table = shallowRef<SourceTable | null>(null)
const tree = ref<InstanceType<typeof SchemaTree> | null>(null)
const formRef = ref<FormInstance>()
const form = reactive({ name: '', description: '' })
/** The name filled in from the last picked table; replaced by the next pick unless the user changed it. */
let autoName = ''
const submitting = ref(false)
let disposed = false

const rules: FormRules<typeof form> = {
  name: [{ required: true, validator: formValidator(checkName), trigger: 'blur' }],
  description: [{ validator: formValidator((v: string) => checkDescription(v.trim())), trigger: 'blur' }],
}

function pickTable(t: SourceTable): void {
  table.value = t
  if (form.name.trim() === '' || form.name === autoName) {
    form.name = t.name
    autoName = t.name
    formRef.value?.clearValidate('name')
  }
}

watch(
  () => datasource.value?.id,
  () => {
    table.value = null
    clearFieldErrors()
  },
)

watch(form, () => clearFieldErrors())

async function save(): Promise<void> {
  const ds = datasource.value
  const t = table.value
  if (!ds || !t || submitting.value) return
  const valid = await formRef.value?.validate().catch(() => false)
  if (valid === false) return
  submitting.value = true
  const description = form.description.trim()
  try {
    const created = await createTableDataset({
      name: form.name.trim(),
      ...(description ? { description } : {}),
      datasourceId: ds.id,
      schema: t.schema,
      table: t.name,
    })
    if (disposed) return
    ElMessage.success(`已新建数据集「${created.name}」`)
    void router.push(`/datasets/${created.id}`)
  } catch (e) {
    if (disposed) return
    if (isApiError(e) && e.code === 'NOT_FOUND') {
      const missing = notFoundResourceType(e)
      if (missing === 'TABLE') {
        // A new sync dropped it since the tree was loaded.
        showErrorToast({ message: '这张表已不在表结构里，请重新选择。', requestId: e.requestId })
        table.value = null
        void tree.value?.reload()
        return
      }
      if (missing === 'DATASOURCE') {
        showErrorToast({ message: '这个数据源已被删除，请重新选择。', requestId: e.requestId })
        datasource.value = null
        void searchDatasources()
        return
      }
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
})
</script>

<template>
  <section class="dataset-create-view">
    <div class="dataset-create-view__head">
      <el-button
        link
        data-test="back"
        @click="cancel"
      >
        ← 数据集
      </el-button>
      <h2 class="dataset-create-view__title">
        新建数据集
      </h2>
    </div>

    <div class="dataset-create-view__datasource">
      <span class="dataset-create-view__label">数据源</span>
      <el-select
        v-model="datasourceId"
        class="dataset-create-view__select"
        placeholder="选择数据源"
        filterable
        remote
        :remote-method="searchDatasources"
        :loading="datasourcesLoading"
        no-data-text="没有匹配的数据源"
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
          <span class="dataset-create-view__option-type">{{ DATASOURCE_TYPE_LABELS[d.type] }}</span>
        </el-option>
      </el-select>
      <span
        v-if="datasourceTotal > datasources.length"
        class="dataset-create-view__more"
        data-test="datasource-more"
      >只列出前 {{ datasources.length }} 个，输入名称搜索</span>
    </div>
    <p
      v-if="showGrantedOnly"
      class="dataset-create-view__granted-only"
      data-test="granted-only"
    >
      {{ GRANTED_ONLY_NOTICE }}
    </p>

    <el-alert
      v-if="notSynced"
      type="warning"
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
      class="dataset-create-view__hint"
      data-test="pick-datasource"
    >
      先选择一个数据源，再在它的表结构里选一张表或视图
    </div>
    <div
      v-else
      class="dataset-create-view__body"
    >
      <aside class="dataset-create-view__tree">
        <SchemaTree
          ref="tree"
          :datasource="datasource"
          :selected="table"
          :empty-text="treeEmptyText"
          @select="pickTable"
        />
      </aside>
      <main class="dataset-create-view__main">
        <div
          v-if="!table"
          class="dataset-create-view__hint"
          data-test="pick-table"
        >
          在左侧选择一张表或视图
        </div>
        <template v-else>
          <el-form
            ref="formRef"
            :model="form"
            :rules="rules"
            label-width="80px"
            class="dataset-create-view__form"
            data-test="form"
            @submit.prevent="save"
          >
            <el-form-item label="来源表">
              <span data-test="picked-table">{{ table.schema }}.{{ table.name }}<template v-if="table.type === 'VIEW'">（视图）</template></span>
            </el-form-item>
            <el-form-item
              label="名称"
              prop="name"
              :error="fieldErrors.name"
            >
              <el-input
                v-model="form.name"
                :maxlength="NAME_MAX"
                data-test="name-input"
              />
            </el-form-item>
            <el-form-item
              label="描述"
              prop="description"
              :error="fieldErrors.description"
            >
              <el-input
                v-model="form.description"
                :maxlength="DESCRIPTION_MAX"
                placeholder="可选"
                data-test="description-input"
              />
            </el-form-item>
            <el-form-item>
              <el-button
                type="primary"
                native-type="submit"
                :loading="submitting"
                :disabled="submitting"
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
            </el-form-item>
          </el-form>
          <div class="dataset-create-view__preview">
            <TablePreview
              :datasource-id="datasource.id"
              :table="table"
            />
          </div>
        </template>
      </main>
    </div>
  </section>
</template>

<style scoped>
.dataset-create-view {
  display: flex;
  flex-direction: column;
  gap: 12px;
}

.dataset-create-view__head,
.dataset-create-view__datasource {
  display: flex;
  gap: 12px;
  align-items: center;
}

.dataset-create-view__title {
  margin: 0;
  font-size: 20px;
}

.dataset-create-view__label {
  font-weight: 600;
}

.dataset-create-view__select {
  width: 320px;
}

.dataset-create-view__option-type {
  float: right;
  margin-left: 12px;
  font-size: 12px;
  color: var(--el-text-color-secondary);
}

.dataset-create-view__granted-only {
  margin: 0;
}

.dataset-create-view__more,
.dataset-create-view__granted-only {
  font-size: 12px;
  color: var(--el-text-color-secondary);
}

.dataset-create-view__body {
  display: flex;
  gap: 16px;
  min-height: 480px;
}

.dataset-create-view__tree {
  display: flex;
  flex: 0 0 300px;
  flex-direction: column;
  min-height: 0;
  padding-right: 16px;
  border-right: 1px solid var(--el-border-color-lighter);
}

.dataset-create-view__main {
  display: flex;
  flex: 1;
  flex-direction: column;
  gap: 12px;
  min-width: 0;
}

.dataset-create-view__form {
  max-width: 560px;
}

/* TablePreview → PreviewTable fills its parent, so the parent needs a definite height (#144). */
.dataset-create-view__preview {
  height: 360px;
}

.dataset-create-view__hint {
  padding: 24px 0;
  color: var(--el-text-color-secondary);
}
</style>
