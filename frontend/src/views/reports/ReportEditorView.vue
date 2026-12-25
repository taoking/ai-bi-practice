<script setup lang="ts">
// Report designer page (PRD US-96, US-73, US-95; 架构 §3.2, §3.6, §3.7; #536):
// `/reports/new` and `/reports/:id/edit` (ADMIN & EDITOR only; VIEWER blocked by route guard,
// non-owner EDITOR shown the 403 view when backend refuses `getReportTemplate`).
// - Designer state is a `ReportTemplate` plus the selected coordinate.
// - Supports selecting cells, editing/clearing text cells, and inserting/deleting rows and columns
//   while preserving ID-based `leftParent` references (or resetting to `AUTO` with a clear notice
//   when the referenced parent cell is deleted).
// - Switches to read-only mode (save disabled) when a loaded template contains unknown versions,
//   cell types or unrecognized fields.
// - Unsaved-changes guard (`useUnsavedGuard`: `onBeforeRouteLeave` + `beforeunload`),
//   409 conflict reload (`useConflictReload`), in-place `DATASOURCE_NOT_GRANTED` notice, and
//   `cellId`-based error highlighting on 422 `REPORT_INVALID`.
// - Structured with a main grid area and a side inspector panel so #537 can plug in sources,
//   cell binding/parent/sort editors and live preview cleanly.
import { computed, onBeforeUnmount, reactive, ref, shallowRef, watch } from 'vue'
import { onBeforeRouteUpdate, useRouter } from 'vue-router'
import { ElAlert, ElButton, ElInput, ElMessage } from 'element-plus'
import { createReport, getReportTemplate, updateReport } from '../../api/endpoints/reports'
import { isAbortError, isApiError } from '../../api/errors'
import type { ReportProblem, ReportTemplate } from '../../api/types'
import ErrorNotice from '../../components/common/ErrorNotice.vue'
import NotGrantedNotice from '../../components/common/NotGrantedNotice.vue'
import { useUnsavedGuard } from '../../components/sql/useUnsavedGuard'
import { useConflictReload } from '../../composables/useConflictReload'
import { useFieldErrors } from '../../composables/useFieldErrors'
import { inspectTemplateCompatibility } from '../../report/compatibility'
import {
  canonicalizeTemplate,
  cellLabel,
  cellTypeLabel,
  clearCell,
  cloneTemplate,
  createEmptyTemplate,
  deleteColumn,
  deleteRow,
  describeCellContent,
  explicitLeftParentLabel,
  findCellAt,
  findCellById,
  formatParentResetMessage,
  insertColumnLeft,
  insertColumnRight,
  insertRowAbove,
  insertRowBelow,
  setTextCell,
  snapshotReportDraft,
  type CellCoord,
  type GridMutationResult,
} from '../../report/gridModel'
import { classifyReportError, type ReportViewError } from '../../report/renderError'
import ReportDesignGrid from '../../report/ReportDesignGrid.vue'
import { useAuthStore } from '../../stores/auth'
import { isNotGranted } from '../../utils/datasourceAccess'
import { handleApiError } from '../../utils/handleError'
import ForbiddenView from '../ForbiddenView.vue'
import { checkDescription, checkName, DESCRIPTION_MAX, NAME_MAX } from '../datasources/validation'

const props = defineProps<{
  /** Present on `/reports/:id/edit`; undefined on `/reports/new`. */
  reportId?: number
}>()

const LIST_ROUTE = '/reports'

type MetaErrorPath = 'name' | 'description'

const router = useRouter()
const auth = useAuthStore()
const { fieldErrors: serverErrors, onFieldErrors, clearFieldErrors } = useFieldErrors(
  (p): p is MetaErrorPath => p === 'name' || p === 'description',
)

const loadedReportId = ref<number | null>(null)
const version = ref<number | null>(null)
const form = reactive({ name: '', description: '' })
const template = shallowRef<ReportTemplate>(createEmptyTemplate())
const selection = ref<CellCoord>({ row: 1, column: 1 })
const savedSnapshot = ref<string>(snapshotReportDraft('', '', template.value))

const loading = ref(false)
const saving = ref(false)
const forbidden = ref(false)
const notGranted = ref<'open' | 'save' | null>(null)
const loadError = ref<ReportViewError | null>(null)
const saveError = ref<ReportViewError | null>(null)
const parentResetNotice = ref<string | null>(null)
const unsupportedReasons = ref<string[]>([])
const gridRenderable = ref(true)

let loadController: AbortController | null = null
/** Monotonically incremented on every load/init/save to isolate stale save responses across route switches. */
let saveSeq = 0
let disposed = false

function isRenderableTemplateShape(raw: unknown): raw is ReportTemplate {
  if (!raw || typeof raw !== 'object' || Array.isArray(raw)) return false
  const obj = raw as Record<string, unknown>
  if (typeof obj.rowCount !== 'number' || !Number.isInteger(obj.rowCount) || obj.rowCount < 1) return false
  if (typeof obj.columnCount !== 'number' || !Number.isInteger(obj.columnCount) || obj.columnCount < 1) return false
  if (!Array.isArray(obj.cells)) return false
  return obj.cells.every((c) => c !== null && typeof c === 'object' && !Array.isArray(c))
}

const isUnsupportedTemplate = computed(() => unsupportedReasons.value.length > 0)
const canRenderGrid = computed(
  () =>
    !loading.value &&
    !forbidden.value &&
    notGranted.value !== 'open' &&
    loadError.value === null &&
    gridRenderable.value,
)

const canSavePermission = computed(() =>
  loadedReportId.value !== null ? true : auth.can('report.create'),
)
const readonly = computed(() => isUnsupportedTemplate.value || !canSavePermission.value)
/** Editing controls are locked while a save request is in flight so concurrent edits cannot be overwritten. */
const editingDisabled = computed(() => readonly.value || saving.value)

const dirty = computed(() => {
  if (loading.value || forbidden.value || notGranted.value === 'open' || loadError.value !== null) {
    return false
  }
  if (readonly.value) return false
  return snapshotReportDraft(form.name, form.description, template.value) !== savedSnapshot.value
})

const unsavedGuard = useUnsavedGuard({ dirty })

onBeforeRouteUpdate(async () => {
  return unsavedGuard.confirmCanLeave()
})

const localNameError = computed(() => checkName(form.name))
const localDescriptionError = computed(() => checkDescription(form.description.trim()))
const nameError = computed(() => localNameError.value ?? serverErrors.value.name)
const descriptionError = computed(() => localDescriptionError.value ?? serverErrors.value.description)

const canSubmitSave = computed(
  () =>
    canRenderGrid.value &&
    !readonly.value &&
    !saving.value &&
    localNameError.value === null &&
    localDescriptionError.value === null,
)

const errorCellIds = computed<ReadonlySet<string>>(() => {
  const problems = saveError.value?.problems
  if (!problems || problems.length === 0) return new Set()
  const ids = new Set<string>()
  for (const p of problems) {
    if (p.cellId) ids.add(p.cellId)
  }
  return ids
})

const saveProblems = computed<readonly ReportProblem[]>(() => saveError.value?.problems ?? [])

const selectedCell = computed(() =>
  findCellAt(template.value, selection.value.row, selection.value.column),
)
const selectedCoordText = computed(() => cellLabel(selection.value.row, selection.value.column))
const selectedParentSummary = computed(() => {
  const cell = selectedCell.value
  if (!cell) return '—'
  if (!cell.leftParent || cell.leftParent.mode === 'AUTO') return '默认（自动）'
  if (cell.leftParent.mode === 'NONE') return '无（手动）'
  const label = explicitLeftParentLabel(template.value, cell)
  return label ? `指定格子 ${label}` : '指定格子'
})

const pageTitle = computed(() => {
  if (loadedReportId.value !== null) {
    const trimmed = form.name.trim()
    return trimmed ? `编辑报表「${trimmed}」` : `编辑报表 #${loadedReportId.value}`
  }
  return '新建报表'
})

function resetTransientState(): void {
  forbidden.value = false
  notGranted.value = null
  loadError.value = null
  saveError.value = null
  parentResetNotice.value = null
  unsupportedReasons.value = []
  clearFieldErrors()
}

function initNewReport(): void {
  saveSeq += 1
  saving.value = false
  resetTransientState()
  loadedReportId.value = null
  version.value = null
  form.name = ''
  form.description = ''
  const blank = createEmptyTemplate()
  template.value = blank
  gridRenderable.value = true
  selection.value = { row: 1, column: 1 }
  savedSnapshot.value = snapshotReportDraft('', '', blank)
  loading.value = false
}

async function load(): Promise<void> {
  loadController?.abort()
  loadController = null

  const id = props.reportId
  if (id === undefined) {
    initNewReport()
    return
  }

  // After creating a report we replace the URL to `/reports/:id/edit`; keep the just-saved state.
  if (loadedReportId.value === id && version.value !== null && loadError.value === null && !forbidden.value) {
    loading.value = false
    return
  }

  saveSeq += 1
  saving.value = false
  resetTransientState()
  loadedReportId.value = null
  version.value = null
  gridRenderable.value = false
  const c = new AbortController()
  loadController = c
  loading.value = true
  try {
    const detail = await getReportTemplate(id, c.signal)
    if (disposed || loadController !== c) return

    const compat = inspectTemplateCompatibility(detail.template)
    unsupportedReasons.value = compat.supported ? [] : compat.reasons

    loadedReportId.value = detail.id
    version.value = detail.version
    form.name = detail.name
    form.description = detail.description ?? ''
    if (compat.supported) {
      const cloned = cloneTemplate(detail.template)
      template.value = cloned
      gridRenderable.value = true
      savedSnapshot.value = snapshotReportDraft(form.name, form.description, cloned)
    } else {
      // Keep original structure untouched for read-only viewing when structurally renderable; never allow saving.
      if (isRenderableTemplateShape(detail.template)) {
        template.value = detail.template
        gridRenderable.value = true
      } else {
        template.value = createEmptyTemplate()
        gridRenderable.value = false
      }
      savedSnapshot.value = ''
    }
    selection.value = { row: 1, column: 1 }
  } catch (e) {
    if (disposed || loadController !== c) return
    if (isAbortError(e)) return
    if (isApiError(e) && e.code === 'UNAUTHENTICATED') return
    if (isApiError(e) && (e.code === 'FORBIDDEN' || e.code === 'REPORT_NOT_PUBLISHED')) {
      forbidden.value = true
      return
    }
    if (isNotGranted(e)) {
      notGranted.value = 'open'
      return
    }
    const classified = classifyReportError(e, '报表模板加载失败')
    if (classified) loadError.value = classified
  } finally {
    if (loadController === c) loading.value = false
  }
}

async function reloadFromServer(): Promise<void> {
  if (props.reportId === undefined) return
  loadedReportId.value = null
  version.value = null
  await load()
}

// "重新加载（放弃我的修改）" of the shared conflict dialog (PRD §2.7, US-73).
useConflictReload(() => reloadFromServer())

watch(() => props.reportId, () => void load(), { immediate: true })

watch([() => form.name, () => form.description], () => {
  clearFieldErrors()
  if (notGranted.value === 'save') notGranted.value = null
})

onBeforeUnmount(() => {
  disposed = true
  loadController?.abort()
  loadController = null
})

// ---- Grid mutations ----

function applyMutation(result: GridMutationResult): void {
  if (result.blockedReason) {
    ElMessage.warning(result.blockedReason)
    return
  }
  template.value = result.template
  selection.value = result.selection
  saveError.value = null
  if (notGranted.value === 'save') notGranted.value = null
  if (result.resetParents.length > 0) {
    parentResetNotice.value = formatParentResetMessage(result.resetParents)
  }
}

function onSelect(coord: CellCoord): void {
  selection.value = coord
}

function onEditText(coord: CellCoord, text: string): void {
  if (editingDisabled.value) return
  applyMutation(setTextCell(template.value, coord, text))
}

function onClearCell(coord: CellCoord): void {
  if (editingDisabled.value) return
  applyMutation(clearCell(template.value, coord))
}

function onInsertRowAbove(row: number): void {
  if (editingDisabled.value) return
  applyMutation(insertRowAbove(template.value, row, selection.value))
}

function onInsertRowBelow(row: number): void {
  if (editingDisabled.value) return
  applyMutation(insertRowBelow(template.value, row, selection.value))
}

function onDeleteRow(row: number): void {
  if (editingDisabled.value) return
  applyMutation(deleteRow(template.value, row, selection.value))
}

function onInsertColumnLeft(column: number): void {
  if (editingDisabled.value) return
  applyMutation(insertColumnLeft(template.value, column, selection.value))
}

function onInsertColumnRight(column: number): void {
  if (editingDisabled.value) return
  applyMutation(insertColumnRight(template.value, column, selection.value))
}

function onDeleteColumn(column: number): void {
  if (editingDisabled.value) return
  applyMutation(deleteColumn(template.value, column, selection.value))
}

function focusProblemCell(problem: ReportProblem): void {
  if (!problem.cellId) return
  const cell = findCellById(template.value, problem.cellId)
  if (cell) {
    selection.value = { row: cell.row, column: cell.column }
  }
}

// ---- Save & navigation ----

async function save(): Promise<void> {
  if (!canSubmitSave.value) return
  const trimmedName = form.name.trim()
  const trimmedDesc = form.description.trim()
  const canonical = canonicalizeTemplate(template.value)
  const targetId = loadedReportId.value
  const currentVersion = version.value
  const seq = ++saveSeq

  saving.value = true
  saveError.value = null
  notGranted.value = null
  clearFieldErrors()
  try {
    if (targetId !== null && currentVersion !== null) {
      const saved = await updateReport(targetId, {
        name: trimmedName,
        description: trimmedDesc === '' ? null : trimmedDesc,
        template: canonical,
        version: currentVersion,
      })
      if (disposed || seq !== saveSeq || props.reportId !== targetId) return
      loadedReportId.value = saved.id
      version.value = saved.version
      form.name = saved.name
      form.description = saved.description ?? ''
      template.value = canonical
      savedSnapshot.value = snapshotReportDraft(form.name, form.description, canonical)
      ElMessage.success('已保存')
    } else {
      const saved = await createReport({
        name: trimmedName,
        ...(trimmedDesc === '' ? {} : { description: trimmedDesc }),
        template: canonical,
      })
      if (disposed || seq !== saveSeq || props.reportId !== undefined) return
      loadedReportId.value = saved.id
      version.value = saved.version
      form.name = saved.name
      form.description = saved.description ?? ''
      template.value = canonical
      savedSnapshot.value = snapshotReportDraft(form.name, form.description, canonical)
      ElMessage.success('已保存')
      await unsavedGuard.runWithoutGuard(() => router.replace(`/reports/${saved.id}/edit`))
    }
  } catch (e) {
    if (disposed || seq !== saveSeq) return
    if (isNotGranted(e)) {
      notGranted.value = 'save'
      return
    }
    if (isApiError(e) && (e.code === 'REPORT_INVALID' || e.code === 'REPORT_TOO_LARGE')) {
      const classified = classifyReportError(e, '报表保存失败')
      if (classified) saveError.value = classified
      return
    }
    handleApiError(e, { onFieldErrors })
  } finally {
    if (!disposed && seq === saveSeq) {
      saving.value = false
    }
  }
}

function backToList(): void {
  void router.push(LIST_ROUTE)
}

function openView(): void {
  const id = loadedReportId.value ?? props.reportId
  if (id !== undefined && id !== null) {
    void router.push(`/reports/${id}`)
  }
}
</script>

<template>
  <forbidden-view
    v-if="forbidden"
    data-test="report-editor-forbidden"
  />
  <section
    v-else
    class="report-editor"
    data-test="report-editor"
  >
    <header class="report-editor__header">
      <el-button
        link
        data-test="back-to-list"
        @click="backToList"
      >
        ← 报表
      </el-button>
      <h1
        class="report-editor__title"
        data-test="editor-title"
      >
        {{ pageTitle }}
      </h1>
      <span
        v-if="dirty"
        class="report-editor__dirty-tag"
        data-test="dirty-indicator"
      >
        未保存
      </span>
      <span class="report-editor__spacer" />
      <el-button
        v-if="loadedReportId !== null || reportId !== undefined"
        size="small"
        data-test="open-view"
        @click="openView"
      >
        查看
      </el-button>
      <el-button
        v-if="canRenderGrid"
        type="primary"
        size="small"
        :loading="saving"
        :disabled="!canSubmitSave"
        data-test="save"
        @click="save"
      >
        保存
      </el-button>
    </header>

    <p
      v-if="loading"
      class="report-editor__loading"
      data-test="editor-loading"
    >
      加载中…
    </p>

    <div
      v-else-if="notGranted === 'open'"
      class="report-editor__notice-box"
      data-test="open-not-granted"
    >
      <not-granted-notice>
        <p class="report-editor__notice-text">
          没有数据源使用授权，无法打开此报表进行编辑。
        </p>
        <div class="report-editor__notice-actions">
          <el-button
            v-if="reportId !== undefined"
            size="small"
            type="primary"
            link
            data-test="not-granted-open-view"
            @click="openView"
          >
            前往查看页
          </el-button>
          <el-button
            size="small"
            link
            data-test="not-granted-back"
            @click="backToList"
          >
            返回报表列表
          </el-button>
        </div>
      </not-granted-notice>
    </div>

    <div
      v-else-if="loadError"
      class="report-editor__notice-box"
      :data-error-kind="loadError.kind"
      data-test="load-error"
    >
      <el-alert
        :type="loadError.kind === 'not-found' ? 'info' : 'error'"
        :closable="false"
        show-icon
        :title="loadError.kind === 'not-found' ? '报表不存在' : '报表模板加载失败'"
      >
        <error-notice
          :message="loadError.message"
          :request-id="loadError.requestId"
        />
        <div class="report-editor__notice-actions">
          <el-button
            v-if="loadError.retryable"
            size="small"
            type="primary"
            data-test="retry-load"
            @click="load"
          >
            重试
          </el-button>
          <el-button
            size="small"
            data-test="error-back"
            @click="backToList"
          >
            返回报表列表
          </el-button>
        </div>
      </el-alert>
    </div>

    <template v-else>
      <el-alert
        v-if="isUnsupportedTemplate"
        type="warning"
        :closable="false"
        show-icon
        title="该报表模板包含当前版本不支持的写法，已进入只读模式，不能保存修改，以避免丢失原有配置。"
        data-test="unsupported-template-notice"
      >
        <ul class="report-editor__reasons">
          <li
            v-for="(reason, idx) in unsupportedReasons"
            :key="idx"
            data-test="unsupported-reason"
          >
            {{ reason }}
          </li>
        </ul>
      </el-alert>

      <not-granted-notice
        v-if="notGranted === 'save'"
        data-test="save-not-granted"
      >
        <p class="report-editor__notice-text">
          没有数据源使用授权，未能保存修改。当前草稿已保留在页面上。
        </p>
      </not-granted-notice>

      <el-alert
        v-if="parentResetNotice"
        type="warning"
        show-icon
        :title="parentResetNotice"
        data-test="parent-reset-notice"
        @close="parentResetNotice = null"
      />

      <el-alert
        v-if="saveError"
        type="error"
        show-icon
        :title="saveError.kind === 'too-large' ? '报表超过上限，未能保存' : '报表模板有错误，未能保存'"
        data-test="save-error"
        @close="saveError = null"
      >
        <error-notice
          :message="saveError.message"
          :request-id="saveError.requestId"
        />
        <p
          v-if="saveError.limitDetail"
          class="report-editor__notice-text"
          data-test="save-limit-detail"
        >
          {{ saveError.limitDetail }}
        </p>
        <ul
          v-if="saveProblems.length > 0"
          class="report-editor__problems"
          data-test="save-problems"
        >
          <li
            v-for="(problem, idx) in saveProblems"
            :key="`${problem.path}-${idx}`"
            data-test="save-problem-item"
          >
            <el-button
              v-if="problem.cellId && findCellById(template, problem.cellId)"
              link
              type="danger"
              size="small"
              data-test="problem-locate"
              @click="focusProblemCell(problem)"
            >
              定位格子
            </el-button>
            <span>{{ problem.message }}</span>
          </li>
        </ul>
      </el-alert>

      <div
        class="report-editor__meta"
        data-test="report-meta"
      >
        <label class="report-editor__meta-field">
          <span class="report-editor__meta-label">名称</span>
          <span class="report-editor__meta-control">
            <el-input
              v-model="form.name"
              size="small"
              :maxlength="NAME_MAX"
              :disabled="editingDisabled"
              placeholder="输入报表名称"
              aria-label="报表名称"
              data-test="report-name-input"
            />
            <span
              v-if="nameError"
              class="report-editor__field-error"
              data-test="error-name"
            >{{ nameError }}</span>
          </span>
        </label>
        <label class="report-editor__meta-field report-editor__meta-field--desc">
          <span class="report-editor__meta-label">说明</span>
          <span class="report-editor__meta-control">
            <el-input
              v-model="form.description"
              size="small"
              :maxlength="DESCRIPTION_MAX"
              :disabled="editingDisabled"
              placeholder="说明（可选）"
              aria-label="报表说明"
              data-test="report-description-input"
            />
            <span
              v-if="descriptionError"
              class="report-editor__field-error"
              data-test="error-description"
            >{{ descriptionError }}</span>
          </span>
        </label>
      </div>

      <div
        v-if="canRenderGrid"
        class="report-editor__workspace"
      >
        <div class="report-editor__main">
          <report-design-grid
            :template="template"
            :selection="selection"
            :readonly="editingDisabled"
            :error-cell-ids="errorCellIds"
            @select="onSelect"
            @edit-text="onEditText"
            @clear-cell="onClearCell"
            @insert-row-above="onInsertRowAbove"
            @insert-row-below="onInsertRowBelow"
            @delete-row="onDeleteRow"
            @insert-column-left="onInsertColumnLeft"
            @insert-column-right="onInsertColumnRight"
            @delete-column="onDeleteColumn"
          />
        </div>

        <!-- Side inspector shell; #537 mounts sources, data binding, leftParent and sort controls here. -->
        <aside
          class="report-editor__side"
          data-test="cell-inspector"
        >
          <h2 class="report-editor__side-title">
            当前单元格 · {{ selectedCoordText }}
          </h2>
          <dl class="report-editor__inspector-list">
            <dt>类型</dt>
            <dd data-test="inspector-type">
              {{ selectedCell ? cellTypeLabel(selectedCell.content) : '空白' }}
            </dd>
            <dt>左父格</dt>
            <dd data-test="inspector-parent">
              {{ selectedParentSummary }}
            </dd>
            <template v-if="selectedCell">
              <dt>内容摘要</dt>
              <dd data-test="inspector-content">
                {{ describeCellContent(selectedCell) }}
              </dd>
            </template>
          </dl>
          <p class="report-editor__side-hint">
            双击网格中的空白格或文字格，或使用上方编辑栏输入文字；增删行列时，格子间的父格引用会自动保持同步。
          </p>
        </aside>
      </div>
    </template>
  </section>
</template>

<style scoped>
.report-editor {
  display: flex;
  flex-direction: column;
  gap: 12px;
}

.report-editor__header {
  display: flex;
  align-items: center;
  gap: 12px;
}

.report-editor__title {
  margin: 0;
  font-size: 20px;
}

.report-editor__dirty-tag {
  padding: 2px 6px;
  border-radius: 3px;
  background: var(--el-color-warning-light-9);
  color: var(--el-color-warning-dark-2);
  font-size: 12px;
}

.report-editor__spacer {
  flex: 1;
}

.report-editor__loading {
  padding: 24px 0;
  color: var(--el-text-color-secondary);
}

.report-editor__notice-box {
  max-width: 760px;
}

.report-editor__notice-text {
  margin: 6px 0 0;
  font-size: 13px;
}

.report-editor__notice-actions {
  margin-top: 8px;
  display: flex;
  gap: 8px;
}

.report-editor__reasons,
.report-editor__problems {
  margin: 6px 0 0;
  padding-left: 18px;
  font-size: 13px;
  line-height: 1.6;
}

.report-editor__meta {
  display: flex;
  flex-wrap: wrap;
  gap: 12px;
  align-items: flex-start;
}

.report-editor__meta-field {
  display: flex;
  align-items: flex-start;
  gap: 8px;
  min-width: 260px;
}

.report-editor__meta-field--desc {
  flex: 1;
  min-width: 300px;
}

.report-editor__meta-label {
  flex: none;
  line-height: 24px;
  font-size: 13px;
  color: var(--el-text-color-secondary);
}

.report-editor__meta-control {
  display: flex;
  flex: 1;
  flex-direction: column;
}

.report-editor__field-error {
  margin-top: 2px;
  font-size: 12px;
  color: var(--el-color-danger);
}

.report-editor__workspace {
  display: grid;
  grid-template-columns: minmax(0, 1fr) 280px;
  gap: 16px;
  align-items: start;
}

@media (max-width: 1200px) {
  .report-editor__workspace {
    grid-template-columns: minmax(0, 1fr);
  }
}

.report-editor__main {
  min-width: 0;
}

.report-editor__side {
  padding: 12px;
  border: 1px solid var(--el-border-color-lighter);
  border-radius: 4px;
  background: var(--el-bg-color);
}

.report-editor__side-title {
  margin: 0 0 10px;
  font-size: 14px;
  font-weight: 600;
}

.report-editor__inspector-list {
  display: grid;
  grid-template-columns: 70px minmax(0, 1fr);
  gap: 6px 8px;
  margin: 0;
  font-size: 13px;
}

.report-editor__inspector-list dt {
  color: var(--el-text-color-secondary);
}

.report-editor__inspector-list dd {
  margin: 0;
  word-break: break-word;
}

.report-editor__side-hint {
  margin: 12px 0 0;
  font-size: 12px;
  line-height: 1.5;
  color: var(--el-text-color-secondary);
}
</style>
