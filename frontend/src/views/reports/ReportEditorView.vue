<script setup lang="ts">
// Report designer page (PRD US-96, US-73, US-95; 架构 §3.2, §3.6, §3.7; #536, #537):
// `/reports/new` and `/reports/:id/edit` (ADMIN & EDITOR only; VIEWER blocked by route guard,
// non-owner EDITOR shown the 403 view when backend refuses `getReportTemplate`).
// - Designer state is a `ReportTemplate` plus the selected coordinate.
// - Main area: `ReportDesignGrid` (selection, inline text edit, row/column ops, readable bound cell
//   summaries, error highlighting and text-appears-once badges) + inline `ReportPreviewPanel`
//   (`POST /api/reports/preview` rendered via shared `ReportTable.vue`).
// - Side panels: `ReportSourcePanel` (dataset picker + filters + delete confirmation),
//   `ReportParameterPanel` (report parameters, #565) and `ReportCellPanel` (content kind, bindings, expand, timeGrain,
//   aggregation, detail sorts, alignment and number format, both parents + default parent hints from `report/parents.ts`).
//   `ReportConditionEditor` (#671) sets the conditional formats of the selected cells.
//   `ReportPageSettingsPanel` (#611) sets how the report is printed.
//   A formula (#593) is a draft of its own while it is edited (`useFormulaDraft`): it is finished before anything else
//   happens, and one that cannot be read yet holds everything else up.
// - Preserves read-only protection on unknown template syntax, unsaved leave guard, 409 conflict
//   reload, save/preview race isolation, and in-place `DATASOURCE_NOT_GRANTED` notices.
// - The visibility (#566, #643) is changed in a dialog of its own and is about the saved report: an unpublished one with
//   unsaved changes has to be saved first.
// - "上传表样" (#678): `ReportTemplateUpload` sends an Excel file and asks; replacing the canvas by it is one step to undo.
// - "查看 SQL" (#674, US-94) is about what "预览" would run: the template on the page with the preview parameters.
import { computed, nextTick, onBeforeUnmount, onMounted, reactive, ref, shallowRef, watch } from 'vue'
import { onBeforeRouteUpdate, useRouter } from 'vue-router'
import { ElAlert, ElButton, ElInput, ElMessage, ElMessageBox, ElTag } from 'element-plus'
import { getDataset, listDatasetFieldValues } from '../../api/endpoints/datasets'
import {
  createReport,
  getReport,
  getReportTemplate,
  previewReport,
  previewReportSql,
  updateReport,
} from '../../api/endpoints/reports'
import { isAbortError, isApiError, type ApiError } from '../../api/errors'
import type {
  Aggregation,
  Dataset,
  FieldValues,
  Report,
  ReportCell,
  ReportCondition,
  ReportDetailSort,
  ReportFilter,
  ReportImportNotice,
  ReportPageSettings,
  ReportParent,
  ReportProblem,
  ReportResult,
  ReportTemplate,
  ReportTemplateImport,
  ReportTextContent,
  SortDirection,
  TimeGrain,
} from '../../api/types'
import ErrorNotice from '../../components/common/ErrorNotice.vue'
import NotGrantedNotice from '../../components/common/NotGrantedNotice.vue'
import ResourceNotVisible from '../../components/common/ResourceNotVisible.vue'
import VisibilityDialog from '../../components/common/VisibilityDialog.vue'
import { useUnsavedGuard } from '../../components/sql/useUnsavedGuard'
import { useConflictReload } from '../../composables/useConflictReload'
import { useFieldErrors } from '../../composables/useFieldErrors'
import ReportWizard from '../../report/wizard/ReportWizard.vue'
import { placeBlock } from '../../report/wizard/placeBlock'
import { CELLS_MIME, copyCells, pasteCells, plainText, reusesDependency, type CellBlock } from '../../report/clipboardOps'
import { useTemplateHistory, type EditorSnapshot } from '../../report/useTemplateHistory'
import { inspectTemplateCompatibility } from '../../report/compatibility'
import { conditionPlace, conditionPlaceText, misfitCellIds, setConditions, unfinishedCondition } from '../../report/conditionOps'
import {
  canonicalizeTemplate,
  cellLabel,
  cloneTemplate,
  createEmptyTemplate,
  deleteColumn,
  deleteRow,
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
  type ParentAxis,
} from '../../report/gridModel'
import {
  anchorCoord,
  cellsClearedByMerge,
  clearRange,
  filledCells,
  mergeCells,
  rangeLabel,
  selectedRange,
  splitCells,
  type GridRange,
} from '../../report/mergeOps'
import {
  addParameter,
  parametersOf,
  removeParameter,
  setTextCellContent,
  toParameterSummary,
  updateParameter,
  type ParameterMutationResult,
  type ParameterPatch,
} from '../../report/parameterOps'
import type { ReportParameterValue } from '../../report/parameterValues'
import { linkReviewLines, linksToReview, type LinkToReview } from '../../report/linkReview'
import { lostLinks, lostLinksText, withoutLinks } from '../../report/lostLinks'
import { lostReferences, lostReferencesText } from '../../report/lostReferences'
import ReportImportNotices from '../../report/ReportImportNotices.vue'
import { MAX_HEADER_ROWS } from '../../report/pageLimits'
import { updatePage } from '../../report/pageOps'
import { analyzeTemplateParents } from '../../report/parents'
import { getProblemAdvice, type ReportReasonAdvice } from '../../report/problemAdvice'
import { classifyReportError, maskNotVisible, type ReportViewError } from '../../report/renderError'
import ReportCellPanel from '../../report/ReportCellPanel.vue'
import ReportConditionEditor, { type LocatedCondition } from '../../report/ReportConditionEditor.vue'
import ReportDesignGrid from '../../report/ReportDesignGrid.vue'
import { useAfterPress } from '../../report/afterPress'
import ReportFormulaInput from '../../report/ReportFormulaInput.vue'
import ReportRangeStyleEditor from '../../report/ReportRangeStyleEditor.vue'
import { updateRangeStyle, type RangeStylePatch } from '../../report/rangeStyle'
import ReportPageSettingsPanel from '../../report/ReportPageSettingsPanel.vue'
import ReportParameterBar from '../../report/ReportParameterBar.vue'
import ReportParameterPanel from '../../report/ReportParameterPanel.vue'
import ReportPreviewPanel from '../../report/ReportPreviewPanel.vue'
import ReportSourcePanel from '../../report/ReportSourcePanel.vue'
import ReportSqlDialog, { type ReportSqlRequest } from '../../report/ReportSqlDialog.vue'
import ReportTemplateUpload from '../../report/ReportTemplateUpload.vue'
import { setSourceLink } from '../../report/sourceLinks'
import { templateNumberError } from '../../report/storedNumbers'
import { setColumnWidth, updateCellStyle, type CellStylePatch } from '../../report/styleOps'
import {
  addSource,
  changeSourceDataset,
  defaultFieldFor,
  defaultSourceOf,
  formatCellSummary,
  isBoundContent,
  removeSource,
  setCellContentKind,
  updateAggregateOptions,
  updateBoundCellField,
  updateBoundCellSource,
  updateCellExpand,
  updateCellParent,
  updateDetailSorts,
  updateFormula,
  updateGroupOptions,
  updateSourceFilters,
  updateSourceName,
  updateTextCellValue,
  type CellEditorKind,
  type DatasetFieldsLookup,
  type ExpandOption,
  type SourceMutationResult,
} from '../../report/templateOps'
import { replaceCanvas } from '../../report/templateImport'
import { useFormulaDraft } from '../../report/useFormulaDraft'
import { useReportParameters } from '../../report/useReportParameters'
import { useAuthStore } from '../../stores/auth'
import { isNotGranted } from '../../utils/datasourceAccess'
import { handleApiError } from '../../utils/handleError'
import {
  applyVisibility,
  isResourceNotVisible,
  visibilityLabel,
  visibilityTagType,
  type VisibilityChange,
} from '../../utils/visibility'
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
/** As saved; the input may already say something else. */
const savedName = ref('')
const version = ref<number | null>(null)
const form = reactive({ name: '', description: '' })
const template = shallowRef<ReportTemplate>(createEmptyTemplate())
const selection = ref<CellCoord>({ row: 1, column: 1 })
/** The other corner of a selected range (#567). */
const rangeEnd = ref<CellCoord | null>(null)
function selectCell(coord: CellCoord): void {
  selection.value = anchorCoord(template.value, coord)
  rangeEnd.value = null
}
const savedSnapshot = ref<string>(snapshotReportDraft('', '', template.value))

const loading = ref(false)
const saving = ref(false)
/** The report may be seen, but not edited. */
const forbidden = ref(false)
const notVisible = shallowRef<ApiError | null>(null)
const notGranted = ref<'open' | 'save' | null>(null)
const loadError = ref<ReportViewError | null>(null)
const saveError = ref<ReportViewError | null>(null)
const parentResetNotice = ref<string | null>(null)
/** Links whose group got another field, until they are changed or the notice is closed (#592). */
const reviewLinks = shallowRef<LinkToReview[]>([])
/** What of the uploaded Excel file is not on the canvas, until the notice is closed (#678). */
const importNotices = shallowRef<readonly ReportImportNotice[]>([])
const unsupportedReasons = ref<string[]>([])
const gridRenderable = ref(true)

// ---- Dataset metadata cache for sources ----

const datasetsById = ref<Map<number, Dataset>>(new Map())
const datasetLoadingIds = ref<Set<number>>(new Set())
const datasetNotGrantedIds = ref<Set<number>>(new Set())
const datasetErrors = ref<Map<number, ReportViewError>>(new Map())
const datasetControllers = new Map<number, AbortController>()
let datasetSeq = 0
const editorSessionKey = ref(0)
const history = useTemplateHistory()
let clipboard: { token: string; block: CellBlock; outdated?: boolean } | null = null
let textInput = false

// ---- Preview state ----

const previewVisible = ref(false)
const previewing = ref(false)
const previewResult = shallowRef<ReportResult | null>(null)
const previewError = ref<ReportViewError | null>(null)
const previewStale = ref(false)
let previewController: AbortController | null = null
let previewSeq = 0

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
    notVisible.value === null &&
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
  if (loading.value || forbidden.value || notVisible.value !== null) return false
  if (notGranted.value === 'open' || loadError.value !== null) return false
  if (readonly.value) return false
  if (formula.changed.value) return true
  return snapshotReportDraft(form.name, form.description, template.value) !== savedSnapshot.value
})

// ---- Formula being edited (#593) ----

const gridRef = ref<InstanceType<typeof ReportDesignGrid> | null>(null)
const formulaInputRef = ref<InstanceType<typeof ReportFormulaInput> | null>(null)
const selectedCell = computed(() => findCellAt(template.value, selection.value.row, selection.value.column))
const formula = useFormulaDraft({
  template: () => template.value,
  selectedCell: () => selectedCell.value,
  disabled: () => editingDisabled.value,
  commit: (expression) => void applyMutation(updateFormula(template.value, selection.value, expression)),
})
/** Said in the panel; while it is being edited, below the input. */
const formulaProblem = computed(() => {
  const { error, missing } = formula.check.value
  return formula.editing.value ? undefined : (error ?? missing)?.message
})
/** For everything but the formula itself. */
const controlsDisabled = computed(() => editingDisabled.value || formula.blocked.value)

/** Before anything else happens. `false`: it cannot be read yet, the user has to correct or cancel it first. */
function finishFormula(): boolean {
  if (formula.finish()) return true
  const { row, column } = selection.value
  ElMessage.warning(`${cellLabel(row, column)} 的公式还没有写对，请先改好，或按 Esc 取消修改`)
  formulaInputRef.value?.goToProblem()
  return false
}

function canEditNow(): boolean {
  return !editingDisabled.value && finishFormula()
}

async function editFormula(): Promise<void> {
  formula.start()
  await nextTick() // the input may only come now
  formulaInputRef.value?.focusEnd()
}

/** With the keyboard: on to the grid again. */
function onFormulaFinish(): void {
  if (finishFormula()) gridRef.value?.focus()
}

function onFormulaCancel(): void {
  formula.cancel()
  gridRef.value?.focus()
}

/** Scrolling the grid to find a cell is still part of editing. */
function isFormulaFocus(target: EventTarget | null): boolean {
  return Boolean(gridRef.value?.hasInTable(target) || formulaInputRef.value?.isInput(target))
}

/** Not before the click is over: storing the formula removes messages above and below what is being clicked. */
const finishLeftFormula = useAfterPress(() => {
  // Still there when only the window lost the focus; there again when the click started another formula.
  if (!isFormulaFocus(document.activeElement)) formula.finish()
})

/** When the focus goes elsewhere on the page. */
function onGridFocusout({ relatedTarget }: FocusEvent): void {
  if (!isFormulaFocus(relatedTarget)) finishLeftFormula()
}

function onPickCell(coord: CellCoord): void {
  if (findCellAt(template.value, coord.row, coord.column)) {
    void formulaInputRef.value?.insertPlace(cellLabel(coord.row, coord.column))
  } else {
    ElMessage.warning(`${cellLabel(coord.row, coord.column)} 是空格子，不能引用`)
  }
}

function onSelectCell(coord: CellCoord): void {
  if (finishFormula()) selectCell(coord)
}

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

const canRunPreview = computed(
  () => canRenderGrid.value && !isUnsupportedTemplate.value && !saving.value,
)

const fieldsLookup: DatasetFieldsLookup = (datasetId) => datasetsById.value.get(datasetId)?.fields

const parentAnalysis = computed(() => analyzeTemplateParents(template.value))

function formatGridCellLabel(cell: ReportCell): string {
  return formatCellSummary(template.value, cell, fieldsLookup)
}

const linkReviewTexts = computed(() => linkReviewLines(template.value, reviewLinks.value, fieldsLookup))

const errorCellIds = computed<ReadonlySet<string>>(() => {
  const ids = new Set<string>()
  for (const p of saveError.value?.problems ?? []) {
    if (p.cellId) ids.add(p.cellId)
  }
  for (const p of previewError.value?.problems ?? []) {
    if (p.cellId) ids.add(p.cellId)
  }
  if (previewError.value?.dataInvalid?.cellId) {
    ids.add(previewError.value.dataInvalid.cellId)
  }
  return ids
})

const relatedErrorCellIds = computed<ReadonlySet<string>>(() => {
  const ids = new Set<string>()
  for (const p of saveError.value?.problems ?? []) {
    if (p.relatedCellId) ids.add(p.relatedCellId)
  }
  for (const p of previewError.value?.problems ?? []) {
    if (p.relatedCellId) ids.add(p.relatedCellId)
  }
  return ids
})

const misfitIds = computed(() => misfitCellIds(template.value, fieldsLookup))
const locatedCondition = shallowRef<LocatedCondition | null>(null)

const saveProblems = computed<readonly ReportProblem[]>(() => saveError.value?.problems ?? [])
const allProblems = computed(() => [...saveProblems.value, ...(previewError.value?.problems ?? [])])
function adviceFor(problem: ReportProblem): ReportReasonAdvice {
  return getProblemAdvice(problem, template.value, parentAnalysis.value)
}

const pageTitle = computed(() => {
  if (loadedReportId.value !== null) {
    const trimmed = form.name.trim()
    return trimmed ? `编辑报表「${trimmed}」` : `编辑报表 #${loadedReportId.value}`
  }
  return props.reportId === undefined ? '新建报表' : '编辑报表'
})

// ---- Dataset fetching ----

function abortAllDatasetLoads(): void {
  datasetSeq += 1
  for (const c of datasetControllers.values()) {
    c.abort()
  }
  datasetControllers.clear()
  datasetLoadingIds.value = new Set()
}

function resetDatasetState(): void {
  abortAllDatasetLoads()
  datasetsById.value = new Map()
  datasetNotGrantedIds.value = new Set()
  datasetErrors.value = new Map()
}

async function fetchDatasetFields(datasetId: number, force = false): Promise<void> {
  if (disposed) return
  if (
    !force &&
    (datasetsById.value.has(datasetId) ||
      datasetLoadingIds.value.has(datasetId) ||
      datasetNotGrantedIds.value.has(datasetId) ||
      datasetErrors.value.has(datasetId))
  ) {
    return
  }

  datasetControllers.get(datasetId)?.abort()
  const c = new AbortController()
  datasetControllers.set(datasetId, c)
  const seq = datasetSeq

  const nextLoading = new Set(datasetLoadingIds.value)
  nextLoading.add(datasetId)
  datasetLoadingIds.value = nextLoading

  if (datasetNotGrantedIds.value.has(datasetId)) {
    const nextNg = new Set(datasetNotGrantedIds.value)
    nextNg.delete(datasetId)
    datasetNotGrantedIds.value = nextNg
  }
  if (datasetErrors.value.has(datasetId)) {
    const nextErr = new Map(datasetErrors.value)
    nextErr.delete(datasetId)
    datasetErrors.value = nextErr
  }

  try {
    const ds = await getDataset(datasetId, c.signal)
    if (disposed || seq !== datasetSeq || datasetControllers.get(datasetId) !== c) return
    const nextMap = new Map(datasetsById.value)
    nextMap.set(datasetId, ds)
    datasetsById.value = nextMap
  } catch (e) {
    if (disposed || seq !== datasetSeq || datasetControllers.get(datasetId) !== c) return
    if (isAbortError(e)) return
    if (isApiError(e) && e.code === 'UNAUTHENTICATED') return
    if (isNotGranted(e)) {
      const nextNg = new Set(datasetNotGrantedIds.value)
      nextNg.add(datasetId)
      datasetNotGrantedIds.value = nextNg
      return
    }
    const classified = classifyReportError(e, `数据集 #${datasetId} 字段加载失败`)
    if (classified) {
      const nextErr = new Map(datasetErrors.value)
      nextErr.set(datasetId, classified)
      datasetErrors.value = nextErr
    }
  } finally {
    if (!disposed && seq === datasetSeq && datasetControllers.get(datasetId) === c) {
      datasetControllers.delete(datasetId)
      const nextLoadingDone = new Set(datasetLoadingIds.value)
      nextLoadingDone.delete(datasetId)
      datasetLoadingIds.value = nextLoadingDone
    }
  }
}

/** Datasets of the sources and of the parameters' options: their fields are needed for names and types. */
const usedDatasetIdsKey = computed(() => {
  const sources = Array.isArray(template.value?.sources) ? template.value.sources : []
  const ids = [
    ...sources.map((s) => s.datasetId),
    ...parametersOf(template.value).map((p) => p.optionSource?.datasetId),
  ]
  return [...new Set(ids.filter((id): id is number => typeof id === 'number'))].join(',')
})

watch(
  () => [usedDatasetIdsKey.value, canRenderGrid.value] as const,
  ([key, renderable]) => {
    if (!renderable || key === '') return
    for (const part of key.split(',')) {
      const id = Number(part)
      if (Number.isInteger(id)) void fetchDatasetFields(id)
    }
  },
  { immediate: true },
)

// ---- Preview parameters (#565) ----

const previewParameterList = computed(() =>
  parametersOf(template.value).map((p) => toParameterSummary(p, fieldsLookup)),
)
const previewParams = useReportParameters(() => previewParameterList.value, () => auth.serverTimeZone)
/** `requestKey` of the shown preview, and of the one under way: a cancelled one leaves the former as it was. */
const previewResultKey = ref<string | null>(null)
const previewPendingKey = ref<string | null>(null)
const previewParamsStale = computed(() => {
  if (previewing.value) return previewPendingKey.value !== previewParams.requestKey.value
  return previewResult.value !== null && previewResultKey.value !== previewParams.requestKey.value
})

// A value entered for a parameter that is gone, or that now has another type, means nothing any more.
watch(previewParameterList, (next, prev) => {
  const outdated = prev.filter((old) => {
    const now = next.find((p) => p.id === old.id)
    return !now || now.type !== old.type || now.valueType !== old.valueType
  })
  if (outdated.length > 0) previewParams.restoreDefaults(outdated.map((p) => p.id))
})

function onPreviewParameterChange(parameterId: string, value: ReportParameterValue): void {
  previewParams.setValue(parameterId, value)
}

function loadPreviewCandidates(parameterId: string, q: string, signal: AbortSignal): Promise<FieldValues> {
  const source = parametersOf(template.value).find((p) => p.id === parameterId)?.optionSource
  if (!source) return Promise.resolve({ values: [], truncated: false })
  return listDatasetFieldValues(source.datasetId, source.fieldId, q ? { q } : {}, signal)
}

function previewCandidateKey(parameterId: string): string {
  const source = parametersOf(template.value).find((p) => p.id === parameterId)?.optionSource
  return `${editorSessionKey.value}:${source ? `${source.datasetId}:${source.fieldId}` : ''}`
}

// ---- Preview execution ----

function resetPreviewState(): void {
  previewSeq += 1
  previewController?.abort()
  previewController = null
  previewing.value = false
  previewVisible.value = false
  previewResult.value = null
  previewError.value = null
  previewStale.value = false
  previewResultKey.value = null
  previewPendingKey.value = null
  previewParams.reset()
}

/** The control shows the same message; this one says why nothing happens. */
function refuseUnfinished(): boolean {
  const number = templateNumberError(template.value, fieldsLookup)
  if (number) {
    ElMessage.warning(number)
    return true
  }
  const condition = unfinishedCondition(template.value)
  if (!condition) return false
  ElMessage.warning(condition.message)
  locateCondition(condition.cellId, condition.index)
  return true
}

async function runPreview(): Promise<void> {
  if (!canRunPreview.value || !finishFormula() || refuseUnfinished()) return
  previewVisible.value = true
  // The panel asks for what is missing; nothing is sent until then.
  if (!previewParams.prepareQuery()) return
  previewController?.abort()
  const c = new AbortController()
  previewController = c
  const seq = ++previewSeq

  previewing.value = true
  previewError.value = null
  const requestKey = previewParams.requestKey.value
  previewPendingKey.value = requestKey
  try {
    const canonical = canonicalizeTemplate(template.value)
    const rendered = await previewReport({ template: canonical, ...previewParams.requestBody() }, c.signal)
    if (disposed || seq !== previewSeq || previewController !== c) return
    previewResult.value = rendered
    previewResultKey.value = requestKey
    previewStale.value = false
  } catch (e) {
    if (disposed || seq !== previewSeq || previewController !== c) return
    if (isAbortError(e)) return
    const classified = classifyReportError(e, '报表预览失败')
    if (!classified) return
    previewResult.value = null
    previewError.value = classified
    previewParams.setServerErrors(classified.parameterErrors ?? {})
  } finally {
    if (!disposed && seq === previewSeq && previewController === c) {
      previewing.value = false
      previewController = null
    }
  }
}

function cancelPreview(): void {
  previewSeq += 1
  previewController?.abort()
  previewController = null
  previewing.value = false
}

function closePreview(): void {
  cancelPreview()
  previewVisible.value = false
}

// ---- View SQL (#674) ----

const sqlRequest = shallowRef<ReportSqlRequest | null>(null)
/**
 * Why "查看 SQL" is disabled. Every source counts, used or not, as in the backend; the options of parameters do not.
 * A dataset that is not known (yet) is left to the backend.
 */
const sqlBlocked = computed<string | null>(() => {
  if (auth.can('report.viewSqlOfSqlDataset')) return null
  const usesSql = template.value.sources.some((s) => datasetsById.value.get(s.datasetId)?.kind === 'SQL')
  return usesSql ? 'SQL 数据集的查询语句只有管理员能查看' : null
})

function openSql(): void {
  if (!canRunPreview.value || sqlBlocked.value !== null || !finishFormula() || refuseUnfinished()) return
  if (!previewParams.checkValues()) {
    previewVisible.value = true // its parameter bar says what is wrong
    ElMessage.warning('请按预览里参数栏的提示填写或修改后再查看 SQL')
    return
  }
  const body = { template: canonicalizeTemplate(template.value), ...previewParams.requestBody() }
  sqlRequest.value = {
    name: form.name.trim(),
    basis: previewParameterList.value.length > 0 ? '页面上当前的模板和预览参数' : '页面上当前的模板',
    load: (signal) => previewReportSql(body, signal),
  }
}

// ---- Uploading an Excel file (#678) ----

const uploadOpen = ref(false)

/** `ReportTemplateUpload` asked before, when there was something to lose. */
function onImported(imported: ReportTemplateImport): void {
  if (!canEditNow()) return
  uploadOpen.value = false
  commitMutation(replaceCanvas(template.value, imported), false, null, imported.notices)
  ElMessage.success(`已用表样替换画布（${imported.rowCount} 行 × ${imported.columnCount} 列），可以撤销`)
}

// ---- Publishing (#566) ----

/** Of the saved report; not part of the template detail, so it is read on its own. `null`: not known (yet). */
type Publication = Pick<Report, 'visibility' | 'visibleUserCount' | 'ownerId'>
const publication = shallowRef<Publication | null>(null)
const publicationFailed = ref(false)
const visibilityOpen = ref(false)
let publicationController: AbortController | null = null

const canSetVisibility = computed(() => publication.value !== null && auth.can('report.visibility', publication.value))
const visibilityResource = computed(() =>
  publication.value && loadedReportId.value !== null
    ? { id: loadedReportId.value, name: savedName.value, ownerId: publication.value.ownerId }
    : null,
)
/** Publishing the saved version while another one is on the page would mislead. Published already: any change is fine. */
const publishNeedsSave = computed(() => publication.value?.visibility === 'UNPUBLISHED' && dirty.value)

/** `null` forgets it. Either way an answer still on its way is outdated. */
function setPublication(saved: Publication | null): void {
  publicationController?.abort()
  publicationController = null
  publicationFailed.value = false
  publication.value = saved && {
    visibility: saved.visibility,
    visibleUserCount: saved.visibleUserCount,
    ownerId: saved.ownerId,
  }
}

async function loadPublication(id: number): Promise<void> {
  setPublication(null)
  const c = new AbortController()
  publicationController = c
  try {
    const loaded = await getReport(id, c.signal)
    if (publicationController === c) setPublication(loaded)
  } catch {
    if (publicationController === c) publicationFailed.value = true
  }
}

function openVisibility(): void {
  if (loadedReportId.value === null || saving.value || publishNeedsSave.value) return
  visibilityOpen.value = true
}

// Only the visibility and the version change; what is being edited stays.
function onVisibilitySaved(change: VisibilityChange): void {
  visibilityOpen.value = false
  if (!publication.value || version.value === null) return
  const next = applyVisibility({ ...publication.value, version: version.value }, change)
  version.value = next.version
  setPublication(next)
}

function onVisibilityRefused(e: ApiError): void {
  visibilityOpen.value = false
  handleApiError(maskNotVisible(e))
}

// ---- Lifecycle & loading ----

function resetTransientState(): void {
  history.clear()
  clipboard = null
  forbidden.value = false
  notVisible.value = null
  notGranted.value = null
  loadError.value = null
  saveError.value = null
  parentResetNotice.value = null
  reviewLinks.value = []
  importNotices.value = []
  uploadOpen.value = false
  unsupportedReasons.value = []
  clearFieldErrors()
  formula.cancel()
  resetPreviewState()
  setPublication(null)
  visibilityOpen.value = false
  sqlRequest.value = null
}

function initNewReport(): void {
  editorSessionKey.value += 1
  saveSeq += 1
  saving.value = false
  resetTransientState()
  resetDatasetState()
  loadedReportId.value = null
  version.value = null
  form.name = ''
  form.description = ''
  const blank = createEmptyTemplate()
  template.value = blank
  gridRenderable.value = true
  selectCell({ row: 1, column: 1 })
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

  editorSessionKey.value += 1
  saveSeq += 1
  saving.value = false
  resetTransientState()
  resetDatasetState()
  loadedReportId.value = null
  version.value = null
  template.value = createEmptyTemplate()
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
    selectCell({ row: 1, column: 1 })
    savedName.value = detail.name
    void loadPublication(detail.id)
  } catch (e) {
    if (disposed || loadController !== c) return
    if (isAbortError(e)) return
    if (isApiError(e) && e.code === 'UNAUTHENTICATED') return
    const masked = maskNotVisible(e)
    if (isResourceNotVisible(masked)) {
      notVisible.value = masked
      return
    }
    if (isApiError(e) && e.code === 'FORBIDDEN') {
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
  previewController?.abort()
  previewController = null
  setPublication(null)
  abortAllDatasetLoads()
})

// ---- Template mutations ----

interface MutationOptions {
  keepRange?: boolean
  /** The user was asked already, with `alsoLost` in the question. */
  confirmed?: boolean
}

/**
 * Links to a `GROUP` cell go together with it (#592), and formulas lose what they refer to (#593), so ask first, once
 * for both. Whether it was done.
 */
async function applyMutation(
  result: GridMutationResult,
  { keepRange = false, confirmed = false }: MutationOptions = {},
): Promise<boolean> {
  if (result.blockedReason) {
    ElMessage.warning(result.blockedReason)
    return false
  }
  const links = lostLinks(template.value, result.template)
  if (!confirmed) {
    const lost = alsoLost(result.template)
    const title = links.length > 0 ? '删除来源关联' : '公式引用会失效'
    if (lost !== '' && !(await confirmForTemplate(`这样改会同时${lost}。确定继续吗？`, title, '确定'))) return false
  }
  commitMutation({ ...result, template: withoutLinks(result.template, links) }, keepRange)
  return true
}

const HEADER_ROWS_MESSAGES: Readonly<Record<NonNullable<GridMutationResult['headerRowsChange']>, string>> = {
  reset: '指定的重复表头行已全部删除，已改回自动',
  'too-many': `每页重复的表头行超过了 ${MAX_HEADER_ROWS} 行，不能保存。请在右侧「页面设置」里减少行数，或改成自动、不重复`,
}

function snapshot(): EditorSnapshot {
  return {
    template: template.value, selection: selection.value, rangeEnd: rangeEnd.value,
    reviewLinks: reviewLinks.value, parentResetNotice: parentResetNotice.value,
    importNotices: importNotices.value,
  }
}

// IDs can come back with another meaning both in a new edit and when walking existing history.
function switchTemplate(next: ReportTemplate): void {
  if (clipboard && reusesDependency(template.value, next, clipboard.block)) clipboard.outdated = true
  template.value = next
}

function commitMutation(
  result: GridMutationResult,
  keepRange: boolean,
  end: CellCoord | null = null,
  imported?: readonly ReportImportNotice[],
): void {
  const before = snapshot()
  const former = new Set(template.value.cells.map((c) => c.id))
  const misfitsBefore = misfitIds.value
  reviewLinks.value = linksToReview(reviewLinks.value, template.value, result.template)
  switchTemplate(result.template)
  if (!keepRange) {
    selectCell(result.selection)
    rangeEnd.value = end
  }
  if (imported) {
    importNotices.value = imported
    parentResetNotice.value = null // about cells that are gone
  }
  if (result.resetParents.length > 0) parentResetNotice.value = formatParentResetMessage(result.resetParents)
  if (result.headerRowsChange) ElMessage.warning(HEADER_ROWS_MESSAGES[result.headerRowsChange])
  const misfits = template.value.cells.filter(({ id }) => former.has(id) && misfitIds.value.has(id) && !misfitsBefore.has(id))
  if (misfits.length > 0) {
    ElMessage.warning(`${cellNames(misfits)} 的条件格式不再适用，没有自动删掉。请在右侧「条件格式」里修改或删掉`)
  }
  history.record(before, snapshot(), textInput)
  invalidateResults()
}

function invalidateResults(): void {
  saveError.value = null
  if (notGranted.value === 'save') notGranted.value = null
  if (previewing.value) cancelPreview()
  if (previewResult.value) previewStale.value = true
  if (previewError.value) previewError.value = null
}

// Text changes flow through several panels. Only group actual typing, never clicks on controls in the same field.
function onInputCapture(event: Event): void {
  const el = event.target
  textInput = el instanceof HTMLTextAreaElement || (el instanceof HTMLInputElement && el.type === 'text')
}

function restore(direction: 'undo' | 'redo'): void {
  if (!canRenderGrid.value || !canEditNow()) return
  const state = history.move(direction)
  if (!state) return
  switchTemplate(state.template)
  selection.value = state.selection
  rangeEnd.value = state.rangeEnd
  reviewLinks.value = state.reviewLinks
  parentResetNotice.value = state.parentResetNotice
  importNotices.value = state.importNotices
  invalidateResults()
}

function onShortcut(event: KeyboardEvent): void {
  if (event.defaultPrevented || event.isComposing || event.altKey || (!event.ctrlKey && !event.metaKey)) return
  const el = event.target
  if (el instanceof HTMLElement && el.isContentEditable) return
  if (el instanceof Element && el.closest('input, textarea, select, [contenteditable], [role="dialog"]')) return
  if (!canRenderGrid.value || editingDisabled.value || formula.editing.value || uploadOpen.value) return
  const key = event.key.toLowerCase()
  if (key !== 'z' && !(key === 'y' && event.ctrlKey && !event.shiftKey)) return
  event.preventDefault()
  restore(key === 'y' || event.shiftKey ? 'redo' : 'undo')
}

onMounted(() => window.addEventListener('keydown', onShortcut))
onBeforeUnmount(() => window.removeEventListener('keydown', onShortcut))

function onCopy(data: DataTransfer): void {
  const token = Array.from(crypto.getRandomValues(new Uint8Array(16)), (b) => b.toString(16).padStart(2, '0')).join('')
  const block = copyCells(template.value, styleRange.value)
  data.setData(CELLS_MIME, token)
  data.setData('text/plain', plainText(block, formatGridCellLabel))
  clipboard = { token, block }
}

const wizard = ref<'group' | 'cross' | null>(null)
watch(editorSessionKey, () => { wizard.value = null })

async function insertBlock(block: ReportTemplate): Promise<void> {
  if (!canEditNow()) return
  const placement = placeBlock(template.value, selection.value, block)
  if ('error' in placement) {
    ElMessage.warning(placement.error)
    return
  }
  const { warnings, result, end } = placement
  if (warnings.length && !(await confirmForTemplate(warnings.join('。') + '。确定插入吗？', '插入格子', '确定插入'))) return
  commitMutation(result, false, end)
  wizard.value = null
}

async function onPaste(data: DataTransfer): Promise<void> {
  if (!canEditNow()) return
  if (!clipboard || data.getData(CELLS_MIME) !== clipboard.token) {
    ElMessage.warning('只能粘贴在这份报表里复制的格子')
    return
  }
  if (clipboard.outdated) {
    ElMessage.warning('复制的格子引用的内容已被替换，请重新复制')
    return
  }
  const { top, left } = styleRange.value
  const paste = pasteCells(template.value, { row: top, column: left }, clipboard.block)
  if ('error' in paste) {
    ElMessage.warning(paste.error)
    return
  }
  const { warnings, result, end } = paste
  if (warnings.length && !(await confirmForTemplate(warnings.join('。') + '。确定粘贴吗？', '粘贴格子', '确定粘贴'))) return
  commitMutation(result, false, end)
}

/** The source panel asks before it removes cells. */
function applySourceMutation(result: SourceMutationResult): void {
  void applyMutation(result, { confirmed: true })
  if (!result.blockedReason && result.removedCellCoords.length > 0) {
    ElMessage.warning(`已同步清空引用该来源的 ${result.removedCellCoords.length} 个绑定格`)
  }
}

function onExtendSelection(coord: CellCoord): void {
  if (finishFormula()) rangeEnd.value = coord
}

function cellNames(cells: readonly ReportCell[]): string {
  const names = cells.slice(0, 8).map((c) => cellLabel(c.row, c.column)).join('、')
  return cells.length > 8 ? `${names} 等 ${cells.length} 个格子` : names
}

/** Whether to go on: confirmed, and the template asked about is still the one being edited. */
async function confirmForTemplate(message: string, title: string, confirmButtonText: string): Promise<boolean> {
  const current = template.value
  try {
    await ElMessageBox.confirm(message, title, { confirmButtonText, cancelButtonText: '取消', type: 'warning' })
  } catch {
    return false
  }
  return !disposed && !editingDisabled.value && template.value === current
}

/** What else goes with a change to `next`, for the question before it; empty when nothing does. */
function alsoLost(next: ReportTemplate): string {
  const links = lostLinks(template.value, next)
  const references = lostReferences(template.value, next)
  return [
    ...(links.length > 0 ? [`删掉${lostLinksText(links)}`] : []),
    ...(references.length > 0 ? [lostReferencesText(references)] : []),
  ].join('，并')
}

/** At the end of a question that comes anyway. */
function andAlsoLost(next: ReportTemplate): string {
  const lost = alsoLost(next)
  return lost && `，并${lost}`
}

async function onMergeCells(range: GridRange): Promise<void> {
  if (!canEditNow()) return
  const cleared = cellsClearedByMerge(template.value, range)
  const result = mergeCells(template.value, range)
  const asks = cleared.length > 0 && !result.blockedReason
  if (asks) {
    const message = `合并 ${rangeLabel(range)} 只保留左上角 ${cellLabel(range.top, range.left)} 的内容，将清空 ${cellNames(cleared)}${andAlsoLost(result.template)}。确定合并吗？`
    if (!(await confirmForTemplate(message, '合并单元格', '确定合并'))) return
  }
  void applyMutation(result, { confirmed: asks })
}

function onSplitCells(range: GridRange): void {
  if (!canEditNow()) return
  void applyMutation(splitCells(template.value, range))
}

function onSetColumnWidth(first: number, last: number, width: number | null): void {
  if (!canEditNow()) return
  void applyMutation(setColumnWidth(template.value, first, last, width, selection.value), { keepRange: true })
}

function onEditText(coord: CellCoord, text: string): void {
  if (!canEditNow()) return
  void applyMutation(setTextCell(template.value, coord, text))
}

async function onClearCells(range: GridRange): Promise<void> {
  if (!canEditNow()) return
  const filled = filledCells(template.value, range)
  const result = clearRange(template.value, range)
  const asks = filled.length > 1
  if (asks) {
    const message = `将清空 ${rangeLabel(range)} 里 ${cellNames(filled)} 的内容${andAlsoLost(result.template)}。确定清空吗？`
    if (!(await confirmForTemplate(message, '清空单元格', '确定清空'))) return
  }
  void applyMutation(result, { keepRange: true, confirmed: asks })
}

function onInsertRowAbove(row: number): void {
  if (!canEditNow()) return
  void applyMutation(insertRowAbove(template.value, row, selection.value))
}

function onInsertRowBelow(row: number): void {
  if (!canEditNow()) return
  void applyMutation(insertRowBelow(template.value, row, selection.value))
}

function onDeleteRow(row: number): void {
  if (!canEditNow()) return
  void applyMutation(deleteRow(template.value, row, selection.value))
}

function onInsertColumnLeft(column: number): void {
  if (!canEditNow()) return
  void applyMutation(insertColumnLeft(template.value, column, selection.value))
}

function onInsertColumnRight(column: number): void {
  if (!canEditNow()) return
  void applyMutation(insertColumnRight(template.value, column, selection.value))
}

function onDeleteColumn(column: number): void {
  if (!canEditNow()) return
  void applyMutation(deleteColumn(template.value, column, selection.value))
}

// ---- Source panel handlers ----

function onAddSource(payload: { name: string; datasetId: number }): void {
  if (!canEditNow()) return
  const res = addSource(template.value, payload, selection.value)
  applySourceMutation(res)
  if (!res.blockedReason && datasetErrors.value.has(payload.datasetId)) {
    void fetchDatasetFields(payload.datasetId, true)
  }
}

function onRenameSource(sourceId: string, name: string): void {
  if (!canEditNow()) return
  applySourceMutation(updateSourceName(template.value, sourceId, name, selection.value))
}

function onChangeSourceDataset(sourceId: string, datasetId: number): void {
  if (!canEditNow()) return
  const res = changeSourceDataset(template.value, sourceId, datasetId, selection.value)
  applySourceMutation(res)
  if (!res.blockedReason && datasetErrors.value.has(datasetId)) {
    void fetchDatasetFields(datasetId, true)
  }
}

function onRemoveSource(sourceId: string): void {
  if (!canEditNow()) return
  applySourceMutation(removeSource(template.value, sourceId, selection.value))
}

function onSetSourceLink(sourceId: string, cellId: string, fieldId: number | null): void {
  if (!canEditNow()) return
  void applyMutation(setSourceLink(template.value, sourceId, cellId, fieldId, selection.value), { keepRange: true })
}

function onUpdateSourceFilters(sourceId: string, filters: ReportFilter[]): void {
  if (!canEditNow()) return
  void applyMutation(updateSourceFilters(template.value, sourceId, filters, selection.value))
}

// ---- Parameter panel handlers ----

function applyParameterMutation(result: ParameterMutationResult): void {
  void applyMutation(result)
  if (!result.blockedReason && result.notice) ElMessage.warning(result.notice)
}

function onAddParameter(): void {
  if (!canEditNow()) return
  applyParameterMutation(addParameter(template.value, selection.value))
}

function onUpdateParameter(parameterId: string, patch: ParameterPatch): void {
  if (!canEditNow()) return
  applyParameterMutation(updateParameter(template.value, parameterId, patch, selection.value, fieldsLookup))
}

function onRemoveParameter(parameterId: string): void {
  if (!canEditNow()) return
  applyParameterMutation(removeParameter(template.value, parameterId, selection.value))
}

// ---- Page settings ----

function onUpdatePage(patch: ReportPageSettings | null): void {
  if (!canEditNow()) return
  void applyMutation(updatePage(template.value, patch, selection.value), { keepRange: true })
}

// ---- Cell panel handlers ----

async function onSetCellKind(kind: CellEditorKind): Promise<void> {
  if (!canEditNow()) return
  const existing = findCellAt(template.value, selection.value.row, selection.value.column)
  const existingBound = existing && isBoundContent(existing.content) ? existing.content : undefined
  const preferredSource =
    (existingBound
      ? template.value.sources.find((s) => s.id === existingBound.sourceId)
      : undefined) ?? defaultSourceOf(template.value, fieldsLookup)
  const sourceFields = preferredSource ? (datasetsById.value.get(preferredSource.datasetId)?.fields ?? []) : []
  const existingField = existingBound
    ? sourceFields.find((f) => f.id === existingBound.fieldId)
    : undefined
  const defaultField = existingField ?? defaultFieldFor(kind, sourceFields)

  const done = await applyMutation(
    setCellContentKind(
      template.value,
      selection.value,
      kind,
      preferredSource && defaultField ? { sourceId: preferredSource.id, field: defaultField } : undefined,
    ),
  )
  if (done && kind === 'FORMULA') await editFormula()
}

function onPanelEditText(text: string): void {
  if (!canEditNow()) return
  void applyMutation(updateTextCellValue(template.value, selection.value, text))
}

function onSetTextContent(content: ReportTextContent): void {
  if (!canEditNow()) return
  void applyMutation(setTextCellContent(template.value, selection.value, content))
}

function onSetCellSource(sourceId: string): void {
  if (!canEditNow()) return
  const source = template.value.sources.find((s) => s.id === sourceId)
  const fields = source ? (datasetsById.value.get(source.datasetId)?.fields ?? []) : []
  const cell = findCellAt(template.value, selection.value.row, selection.value.column)
  const fallbackField = cell && isBoundContent(cell.content) ? defaultFieldFor(cell.content.type, fields) : undefined
  void applyMutation(updateBoundCellSource(template.value, selection.value, sourceId, fallbackField))
}

function onSetCellField(fieldId: number): void {
  if (!canEditNow()) return
  const cell = findCellAt(template.value, selection.value.row, selection.value.column)
  const bound = cell && isBoundContent(cell.content) ? cell.content : undefined
  const source = bound
    ? template.value.sources.find((s) => s.id === bound.sourceId)
    : undefined
  const field = source
    ? datasetsById.value.get(source.datasetId)?.fields.find((f) => f.id === fieldId)
    : undefined
  void applyMutation(updateBoundCellField(template.value, selection.value, fieldId, field))
}

function onSetCellExpand(expand: ExpandOption): void {
  if (!canEditNow()) return
  void applyMutation(updateCellExpand(template.value, selection.value, expand))
}

function onSetGroupOptions(patch: { timeGrain?: TimeGrain | null; direction?: SortDirection }): void {
  if (!canEditNow()) return
  void applyMutation(updateGroupOptions(template.value, selection.value, patch))
}

function onSetAggregate(aggregation: Aggregation): void {
  if (!canEditNow()) return
  void applyMutation(updateAggregateOptions(template.value, selection.value, aggregation))
}

function onSetDetailSorts(sorts: ReportDetailSort[]): void {
  if (!canEditNow()) return
  void applyMutation(updateDetailSorts(template.value, selection.value, sorts))
}

function onSetParent(axis: ParentAxis, parent: ReportParent): void {
  if (!canEditNow()) return
  void applyMutation(updateCellParent(template.value, selection.value, axis, parent))
}

const styleRange = computed(() => selectedRange(template.value, selection.value, rangeEnd.value ?? selection.value))

function onRangeStyle(patch: RangeStylePatch): void {
  if (!canEditNow()) return
  void applyMutation(updateRangeStyle(template.value, selection.value, styleRange.value, patch), { keepRange: true })
}

function onSetStyle(patch: CellStylePatch): void {
  if (!canEditNow()) return
  void applyMutation(updateCellStyle(template.value, selection.value, patch))
}

async function onSetConditions(
  cellIds: string[],
  conditions: readonly ReportCondition[],
  question?: string,
): Promise<void> {
  if (!canEditNow()) return
  if (question && !(await confirmForTemplate(question, '条件格式', '确定'))) return
  void applyMutation(setConditions(template.value, selection.value, cellIds, conditions), { keepRange: true })
}

function locateCondition(cellId: string, index: number | null): void {
  const cell = findCellById(template.value, cellId)
  if (!cell) return
  selectCell({ row: cell.row, column: cell.column })
  locatedCondition.value = { cellId, index }
}

/** `problem`: to go to the condition it is about, if it is about one. */
function locateCellById(cellId: string | undefined, problem?: ReportProblem): void {
  if (!cellId || !finishFormula()) return
  const condition = problem && conditionPlace(problem)
  if (condition) {
    locateCondition(cellId, condition.index)
    return
  }
  const cell = findCellById(template.value, cellId)
  if (cell) selectCell({ row: cell.row, column: cell.column })
}

function coordOfCellId(cellId: string | undefined): string | null {
  if (!cellId) return null
  const cell = findCellById(template.value, cellId)
  return cell ? cellLabel(cell.row, cell.column) : null
}

// ---- Save & navigation ----

async function save(): Promise<void> {
  if (!canSubmitSave.value || !finishFormula() || refuseUnfinished()) return
  if (previewing.value) {
    previewSeq += 1
    previewController?.abort()
    previewController = null
    previewing.value = false
  }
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
      savedName.value = saved.name
      setPublication(saved)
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
      savedName.value = saved.name
      setPublication(saved)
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
    handleApiError(maskNotVisible(e), { onFieldErrors })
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
    @input.capture="onInputCapture"
    @compositionend.capture="onInputCapture"
    @compositionend="textInput = false"
    @input="textInput = false"
    @focusout.capture="history.endTyping"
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
      <el-tag
        v-if="publication"
        size="small"
        :type="visibilityTagType(publication.visibility)"
        data-test="editor-visibility"
      >
        {{ visibilityLabel(publication) }}
      </el-tag>
      <template v-if="canRenderGrid && !readonly">
        <el-button
          size="small"
          title="撤销（Ctrl/Cmd+Z）"
          :disabled="controlsDisabled || (!history.canUndo.value && !formula.changed.value)"
          data-test="undo"
          @click="restore('undo')"
        >
          撤销
        </el-button>
        <el-button
          size="small"
          title="重做（Ctrl/Cmd+Shift+Z、Ctrl+Y）"
          :disabled="controlsDisabled || !history.canRedo.value || formula.changed.value"
          data-test="redo"
          @click="restore('redo')"
        >
          重做
        </el-button>
        <el-button
          size="small"
          :disabled="controlsDisabled"
          data-test="wizard-group"
          @click="canEditNow() && (wizard = 'group')"
        >
          插入分组明细
        </el-button>
        <el-button
          size="small"
          :disabled="controlsDisabled"
          data-test="wizard-cross"
          @click="canEditNow() && (wizard = 'cross')"
        >
          插入交叉表
        </el-button>
        <el-button
          size="small"
          title="用 Excel 文件（.xlsx）里的表样替换整个画布"
          :disabled="controlsDisabled"
          data-test="upload-template"
          @click="canEditNow() && (uploadOpen = true)"
        >
          上传表样
        </el-button>
        <report-template-upload
          v-if="uploadOpen"
          :template="template"
          @replace="onImported"
          @close="uploadOpen = false"
        />
        <report-wizard
          v-if="wizard"
          :cross="wizard === 'cross'"
          :template="template"
          :start="selection"
          :datasets-by-id="datasetsById"
          :loading="datasetLoadingIds"
          :denied="datasetNotGrantedIds"
          @load="fetchDatasetFields"
          @insert="insertBlock"
          @close="wizard = null"
        />
      </template>
      <span class="report-editor__spacer" />
      <span
        v-if="publicationFailed && loadedReportId !== null"
        class="report-editor__hint"
        data-test="publication-error"
      >
        可见范围加载失败
        <el-button
          link
          type="primary"
          size="small"
          data-test="publication-retry"
          @click="loadPublication(loadedReportId)"
        >
          重试
        </el-button>
      </span>
      <span
        v-if="canSetVisibility && publishNeedsSave"
        class="report-editor__hint"
        data-test="publish-needs-save"
      >
        有未保存的修改，保存后才能发布
      </span>
      <el-button
        v-if="canSetVisibility"
        size="small"
        :disabled="saving || publishNeedsSave"
        data-test="set-visibility"
        @click="openVisibility"
      >
        可见范围
      </el-button>
      <el-button
        v-if="canRenderGrid && !isUnsupportedTemplate"
        size="small"
        :loading="previewing"
        :disabled="!canRunPreview"
        data-test="preview"
        @click="runPreview"
      >
        预览
      </el-button>
      <template v-if="canRenderGrid && !isUnsupportedTemplate">
        <span
          v-if="sqlBlocked"
          id="report-editor-view-sql-reason"
          class="report-editor__hint"
          data-test="view-sql-reason"
        >{{ sqlBlocked }}</span>
        <el-button
          size="small"
          :disabled="!canRunPreview || sqlBlocked !== null"
          :aria-describedby="sqlBlocked ? 'report-editor-view-sql-reason' : undefined"
          data-test="view-sql"
          @click="openSql"
        >
          查看 SQL
        </el-button>
      </template>
      <el-button
        v-if="(loadedReportId !== null || reportId !== undefined) && !notVisible"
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

    <resource-not-visible
      v-else-if="notVisible"
      resource-name="报表"
      :error="notVisible"
      @back="backToList"
    />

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

      <report-import-notices
        v-if="importNotices.length > 0"
        :notices="importNotices"
        @close="importNotices = []"
      />

      <el-alert
        v-if="linkReviewTexts.length > 0"
        type="warning"
        show-icon
        title="分组格换了字段，来源关联没有跟着改"
        data-test="link-review-notice"
        @close="reviewLinks = []"
      >
        <p
          v-for="text in linkReviewTexts"
          :key="text"
          class="report-editor__notice-text"
          data-test="link-review-item"
        >
          {{ text }}
        </p>
      </el-alert>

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
            class="report-editor__problem-item"
            data-test="save-problem-item"
          >
            <div class="report-editor__problem-main">
              <span
                class="report-editor__reason-tag"
                data-test="save-problem-reason"
              >
                {{ adviceFor(problem).label }}
              </span>
              <span>{{ problem.message }}</span>
              <el-button
                v-if="problem.cellId && coordOfCellId(problem.cellId)"
                link
                type="danger"
                size="small"
                data-test="problem-locate"
                @click="locateCellById(problem.cellId, problem)"
              >
                定位格子 {{ coordOfCellId(problem.cellId) }}{{ conditionPlaceText(problem) }}
              </el-button>
              <el-button
                v-if="problem.relatedCellId && coordOfCellId(problem.relatedCellId)"
                link
                type="warning"
                size="small"
                data-test="problem-locate-related"
                @click="locateCellById(problem.relatedCellId)"
              >
                关联格 {{ coordOfCellId(problem.relatedCellId) }}
              </el-button>
            </div>
            <p
              class="report-editor__problem-advice"
              data-test="save-problem-advice"
            >
              改法建议：{{ adviceFor(problem).advice }}
            </p>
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
            ref="gridRef"
            :template="template"
            :selection="selection"
            :range-end="rangeEnd"
            :readonly="controlsDisabled"
            :picking="formula.editing.value"
            :error-cell-ids="errorCellIds"
            :related-error-cell-ids="relatedErrorCellIds"
            :text-once-cell-ids="parentAnalysis.textOnceCellIds"
            :misfit-cell-ids="misfitIds"
            :parent-analysis="parentAnalysis"
            :cell-display-label="formatGridCellLabel"
            @focusout="onGridFocusout"
            @select="onSelectCell"
            @pick="onPickCell"
            @edit-formula="editFormula"
            @cancel-formula="onFormulaCancel"
            @copy-cells="onCopy"
            @paste-cells="onPaste"
            @extend-selection="onExtendSelection"
            @merge-cells="onMergeCells"
            @split-cells="onSplitCells"
            @set-column-width="onSetColumnWidth"
            @edit-text="onEditText"
            @clear-cells="onClearCells"
            @insert-row-above="onInsertRowAbove"
            @insert-row-below="onInsertRowBelow"
            @delete-row="onDeleteRow"
            @insert-column-left="onInsertColumnLeft"
            @insert-column-right="onInsertColumnRight"
            @delete-column="onDeleteColumn"
          >
            <template #formula>
              <report-formula-input
                :key="`${editorSessionKey}:${selectedCell?.id}`"
                ref="formulaInputRef"
                :text="formula.text.value"
                :editing="formula.editing.value"
                :check="formula.check.value"
                :blocked="formula.blocked.value"
                :readonly="editingDisabled"
                @start="formula.start"
                @update="formula.update"
                @finish="onFormulaFinish"
                @cancel="onFormulaCancel"
                @leave="formula.finish"
              />
            </template>
          </report-design-grid>

          <report-preview-panel
            v-if="previewVisible"
            :template="template"
            :loading="previewing"
            :result="previewResult"
            :error="previewError"
            :stale="previewStale"
            :parameters-incomplete="!previewParams.canQuery.value"
            @refresh="runPreview"
            @cancel="cancelPreview"
            @close="closePreview"
            @locate-cell="locateCellById"
          >
            <template #parameters>
              <report-parameter-bar
                :parameters="previewParameterList"
                :values="previewParams.values.value"
                :time-zone-note="previewParams.timeZoneNote.value"
                :errors="previewParams.errors.value"
                :load-candidates="loadPreviewCandidates"
                :candidate-key="previewCandidateKey"
                :changed="previewParams.hasOverrides.value"
                :stale="previewParamsStale"
                :loading="previewing && !previewParamsStale"
                @change="onPreviewParameterChange"
                @reset="previewParams.restoreDefaults()"
                @query="runPreview"
              />
            </template>
          </report-preview-panel>
        </div>

        <aside class="report-editor__side">
          <report-source-panel
            :template="template"
            :readonly="controlsDisabled"
            :parent-analysis="parentAnalysis"
            :datasets-by-id="datasetsById"
            :dataset-loading-ids="datasetLoadingIds"
            :dataset-not-granted-ids="datasetNotGrantedIds"
            :dataset-errors="datasetErrors"
            :review-links="reviewLinks"
            :session-key="editorSessionKey"
            @before-question="finishFormula"
            @add-source="onAddSource"
            @rename-source="onRenameSource"
            @change-dataset="onChangeSourceDataset"
            @remove-source="onRemoveSource"
            @update-filters="onUpdateSourceFilters"
            @set-link="onSetSourceLink"
            @retry-dataset="(id) => void fetchDatasetFields(id, true)"
          />

          <report-parameter-panel
            :template="template"
            :readonly="controlsDisabled"
            :datasets-by-id="datasetsById"
            :dataset-loading-ids="datasetLoadingIds"
            :dataset-not-granted-ids="datasetNotGrantedIds"
            :dataset-errors="datasetErrors"
            :session-key="editorSessionKey"
            @add="onAddParameter"
            @update="onUpdateParameter"
            @remove="onRemoveParameter"
            @load-dataset="(id, force) => void fetchDatasetFields(id, force)"
          />

          <report-cell-panel
            :template="template"
            :selection="selection"
            :readonly="controlsDisabled"
            :parent-analysis="parentAnalysis"
            :datasets-by-id="datasetsById"
            :dataset-not-granted-ids="datasetNotGrantedIds"
            :dataset-errors="datasetErrors"
            :review-links="reviewLinks"
            :formula-problem="formulaProblem"
            @set-kind="onSetCellKind"
            @edit-text="onPanelEditText"
            @set-text-content="onSetTextContent"
            @set-source="onSetCellSource"
            @set-field="onSetCellField"
            @set-expand="onSetCellExpand"
            @set-group-options="onSetGroupOptions"
            @set-aggregate="onSetAggregate"
            @set-detail-sorts="onSetDetailSorts"
            @set-parent="onSetParent"
            @set-style="onSetStyle"
            @set-link="onSetSourceLink"
          />

          <report-range-style-editor
            :key="editorSessionKey"
            :template="template"
            :range="styleRange"
            :readonly="controlsDisabled"
            @change="onRangeStyle"
          />

          <report-condition-editor
            :key="editorSessionKey"
            :template="template"
            :range="styleRange"
            :selection="selection"
            :readonly="controlsDisabled"
            :fields-lookup="fieldsLookup"
            :problems="allProblems"
            :located="locatedCondition"
            @change="onSetConditions"
          />

          <report-page-settings-panel
            :template="template"
            :readonly="controlsDisabled"
            :parent-analysis="parentAnalysis"
            @update="onUpdatePage"
          />
        </aside>
      </div>
    </template>

    <visibility-dialog
      v-if="visibilityOpen && visibilityResource"
      kind="REPORT"
      :resource="visibilityResource"
      @close="visibilityOpen = false"
      @saved="onVisibilitySaved"
      @refused="onVisibilityRefused"
    />

    <report-sql-dialog
      :request="sqlRequest"
      @close="sqlRequest = null"
    />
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
  flex-wrap: wrap;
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

.report-editor__hint {
  font-size: 12px;
  color: var(--el-text-color-secondary);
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

.report-editor__problem-item {
  margin-bottom: 6px;
}

.report-editor__problem-main {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 6px;
}

.report-editor__reason-tag {
  display: inline-block;
  padding: 0 6px;
  border-radius: 3px;
  background: var(--el-color-danger-light-8);
  color: var(--el-color-danger);
  font-size: 12px;
  font-weight: 500;
}

.report-editor__problem-advice {
  margin: 2px 0 0;
  font-size: 12px;
  color: var(--el-text-color-secondary);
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
  grid-template-columns: minmax(0, 1fr) 360px;
  gap: 16px;
  align-items: start;
}

@media (max-width: 1200px) {
  .report-editor__workspace {
    grid-template-columns: minmax(0, 1fr);
  }
}

.report-editor__main {
  display: flex;
  flex-direction: column;
  gap: 14px;
  min-width: 0;
}

.report-editor__side {
  display: flex;
  flex-direction: column;
  gap: 12px;
  min-width: 0;
}
</style>
