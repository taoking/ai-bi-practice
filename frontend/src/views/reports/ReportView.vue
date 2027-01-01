<script setup lang="ts">
// Report view page (PRD US-97; all roles, 架构 §3.2, §3.7):
// `/reports/:id`. Loads report metadata (`GET /api/reports/{id}`) and renders the result
// (`POST /api/reports/{id}/render`) using the shared `ReportTable`.
// Shows name, who can see it, description, fetch timestamp, refresh
// button, and result `notices`. All loading, permission, template/data, limit, busy and query
// errors are explained in place without toasts or popups.
// Reports with parameters (#565) get a parameter bar. The first result uses the defaults; when a required
// parameter has none, nothing is fetched until the user fills it in. "查询", "刷新" and "重试" all use the
// values in the bar.
// "导出 Excel" (#566) queries again on the backend, also with the values in the bar; a note says so when the shown
// result was made with others. Errors of an export have their own place and leave the shown result alone.
// Withdrawn while the page is open, as any request may find out: the same page as for somebody who could never see it,
// so that nothing tells whether the report still exists for others.
// "打印" (#611) prints the shown result as it is, see `ReportPrintSheet`; so does Ctrl+P.
// Owner and ADMIN change who can see it here, publishing included.
// "查看 SQL" (#674, US-94) for them too: of the saved report with the values in the bar. What kind of datasets it uses
// is not known here, so an EDITOR's 403 on a SQL dataset is shown in the dialog.
import { computed, onBeforeUnmount, ref, shallowRef, useTemplateRef, watch } from 'vue'
import { useRouter } from 'vue-router'
import { ElAlert, ElButton, ElMessage, ElTag } from 'element-plus'
import {
  deleteReport,
  exportReport,
  getReport,
  getReportSql,
  listReportParameterValues,
  renderReport,
} from '../../api/endpoints/reports'
import { isAbortError, type ApiError } from '../../api/errors'
import type { FieldValues, Report, ReportResult } from '../../api/types'
import ErrorNotice from '../../components/common/ErrorNotice.vue'
import NotGrantedNotice from '../../components/common/NotGrantedNotice.vue'
import VisibilityDialog from '../../components/common/VisibilityDialog.vue'
import ReportPrintSheet from '../../report/print/ReportPrintSheet.vue'
import ReportExportError from '../../report/ReportExportError.vue'
import ReportParameterBar from '../../report/ReportParameterBar.vue'
import ReportSqlDialog, { type ReportSqlRequest } from '../../report/ReportSqlDialog.vue'
import ReportTable from '../../report/ReportTable.vue'
import { useReportParameters } from '../../report/useReportParameters'
import { classifyReportError, isReportNotVisible, maskNotVisible, type ReportViewError } from '../../report/renderError'
import { useAuthStore } from '../../stores/auth'
import { saveBlob, toSafeFilename } from '../../utils/download'
import { formatDateTime, formatDateTimeSeconds } from '../../utils/format'
import { handleApiError } from '../../utils/handleError'
import { applyVisibility, visibilityLabel, visibilityTagType, type VisibilityChange } from '../../utils/visibility'
import { confirmDeleteReport, explainReportDeleteError } from './reportLabels'

const props = defineProps<{ reportId: number }>()

const LIST_ROUTE = '/reports'

const router = useRouter()
const auth = useAuthStore()

const report = shallowRef<Report | null>(null)
const result = shallowRef<ReportResult | null>(null)
const loadingMeta = ref(false)
const loadingResult = ref(false)
const metaError = ref<ReportViewError | null>(null)
const renderError = ref<ReportViewError | null>(null)
const deleting = ref(false)
const visibilityOpen = ref(false)
const sqlRequest = shallowRef<ReportSqlRequest | null>(null)
const exporting = ref(false)
const exportError = ref<ReportViewError | null>(null)

const params = useReportParameters(() => report.value?.parameters ?? [], () => auth.serverTimeZone)
/** `params.requestKey` of the shown result, and of the request under way: only a success replaces the former. */
const resultKey = ref<string | null>(null)
const pendingKey = ref<string | null>(null)

let metaController: AbortController | null = null
let renderController: AbortController | null = null
let exportController: AbortController | null = null
let disposed = false

const canEdit = computed(() => report.value !== null && auth.can('report.edit', report.value))
const canViewSql = computed(() => report.value !== null && auth.can('report.viewSql', report.value))
const canDelete = computed(() => report.value !== null && auth.can('report.delete', report.value))
const canSetVisibility = computed(() => report.value !== null && auth.can('report.visibility', report.value))

const bodyState = computed<'loading' | 'error' | 'needs-parameters' | 'needs-query' | 'ready'>(() => {
  if (loadingMeta.value || loadingResult.value) return 'loading'
  if (metaError.value || renderError.value) return 'error'
  if (awaitingQuery.value) return params.canQuery.value ? 'needs-query' : 'needs-parameters'
  return result.value ? 'ready' : 'loading'
})

const printSheet = useTemplateRef('printSheet')
/** What can be printed: the shown result, unless another one is on its way. */
const printable = computed(() => (bodyState.value === 'ready' ? result.value : null))

/** Nothing has been fetched yet: a required parameter was empty when the page opened. It waits for "查询". */
const awaitingQuery = computed(
  () =>
    (report.value?.parameters ?? []).length > 0 && !loadingResult.value && !renderError.value && !result.value,
)
const missingNames = computed(() => params.missing.value.map((p) => `「${p.name}」`).join('、'))

/** Otherwise neither the parameter bar nor an export is of any use. */
const canGetResult = computed(
  () => !['not-granted', 'not-found'].includes(renderError.value?.kind ?? ''),
)
const parametersStale = computed(() => {
  if (loadingResult.value) return pendingKey.value !== params.requestKey.value
  return result.value !== null && resultKey.value !== params.requestKey.value
})
/** The shown result was made with other values than an export started now would use. */
const exportDiffers = computed(
  () => result.value !== null && resultKey.value !== params.requestKey.value && params.canQuery.value,
)
/** Backend messages about parameters that are not in the bar: the report was changed after this page was opened. */
function unknownParameterMessages(error: ReportViewError | null): string[] {
  const known = new Set((report.value?.parameters ?? []).map((p) => p.id))
  return Object.entries(error?.parameterErrors ?? {})
    .filter(([id]) => !known.has(id))
    .map(([, message]) => message)
}
const unknownParameterErrors = computed(() => unknownParameterMessages(renderError.value))
const unknownExportParameterErrors = computed(() => unknownParameterMessages(exportError.value))

const showProblemsList = computed(() => {
  const err = renderError.value
  if (!err?.problems || err.problems.length === 0) return false
  return err.problems.length > 1 || err.problems[0].message !== err.message
})

function abortRender(): void {
  renderController?.abort()
  renderController = null
  loadingResult.value = false
}

/** `true`: the user may not see this report any more, and the page has changed to saying only that. */
function showIfNotVisible(e: unknown): boolean {
  if (!isReportNotVisible(e)) return false
  abortRender()
  abortExport()
  visibilityOpen.value = false
  sqlRequest.value = null
  report.value = null
  result.value = null
  metaError.value = classifyReportError(e)
  return true
}

async function fetchResult(id: number): Promise<void> {
  if (!params.prepareQuery()) return
  exportError.value = null
  abortRender()
  const c = new AbortController()
  renderController = c
  loadingResult.value = true
  renderError.value = null
  const requestKey = params.requestKey.value
  pendingKey.value = requestKey
  try {
    const rendered = await renderReport(id, params.requestBody(), c.signal)
    if (disposed || renderController !== c) return
    result.value = rendered
    resultKey.value = requestKey
  } catch (e) {
    if (disposed || renderController !== c) return
    if (isAbortError(e)) return
    if (showIfNotVisible(e)) return
    const classified = classifyReportError(e, '报表取数失败')
    if (!classified) return
    result.value = null
    renderError.value = classified
    params.setServerErrors(classified.parameterErrors ?? {})
  } finally {
    if (renderController === c) loadingResult.value = false
  }
}

function abortExport(): void {
  exportController?.abort()
  exportController = null
  exporting.value = false
}

async function exportExcel(): Promise<void> {
  const current = report.value
  if (!current || exporting.value) return
  exportError.value = null
  if (!params.prepareQuery()) {
    exportError.value = { kind: 'parameters', message: '请按参数栏里的提示填写或修改后再导出。', retryable: false }
    return
  }
  const c = new AbortController()
  exportController = c
  exporting.value = true
  const requestKey = params.requestKey.value
  try {
    const file = await exportReport(current.id, params.requestBody(), c.signal)
    // An aborted request may still answer; its file must not pop up on another page.
    if (disposed || exportController !== c) return
    saveBlob(file.blob, toSafeFilename(file.filename ?? current.name, '.xlsx', '报表'))
  } catch (e) {
    if (disposed || exportController !== c || isAbortError(e)) return
    if (showIfNotVisible(e)) return
    const classified = classifyReportError(e, '报表导出失败')
    if (!classified) return
    const invalid = classified.parameterErrors
    if (invalid && requestKey === params.requestKey.value) {
      params.setServerErrors(invalid)
    } else if (invalid && unknownParameterMessages(classified).length === 0) {
      // The bar has other values by now, so the control is not marked; say what this was about.
      const wrong = current.parameters.filter((p) => Object.hasOwn(invalid, p.id)).map((p) => `「${p.name}」（${invalid[p.id]}）`)
      classified.message = `导出时用的${wrong.join('、')}不符合要求，之后参数已修改，请重新导出。`
      delete classified.parameterErrors
    }
    exportError.value = classified
  } finally {
    if (exportController === c) {
      exportController = null
      exporting.value = false
    }
  }
}

async function load(): Promise<void> {
  metaController?.abort()
  abortRender()
  abortExport()
  metaController = null
  report.value = null
  result.value = null
  metaError.value = null
  renderError.value = null
  exportError.value = null
  visibilityOpen.value = false
  sqlRequest.value = null
  resultKey.value = null
  pendingKey.value = null
  params.reset()

  const id = props.reportId
  const c = new AbortController()
  metaController = c
  loadingMeta.value = true
  try {
    const loaded = await getReport(id, c.signal)
    if (disposed || metaController !== c) return
    report.value = loaded
  } catch (e) {
    if (disposed || metaController !== c) return
    if (isAbortError(e)) return
    const classified = classifyReportError(e, '报表加载失败')
    if (classified) metaError.value = classified
    return
  } finally {
    if (metaController === c) loadingMeta.value = false
  }

  // Not an attempt of the user: a missing value is asked for, not marked as an error.
  if (params.canQuery.value) await fetchResult(id)
}

async function loadCandidates(parameterId: string, q: string, signal: AbortSignal): Promise<FieldValues> {
  try {
    return await listReportParameterValues(props.reportId, parameterId, q ? { q } : {}, signal)
  } catch (e) {
    if (!signal.aborted) showIfNotVisible(e)
    throw maskNotVisible(e)
  }
}

watch(() => props.reportId, () => void load(), { immediate: true })
// What was wrong with the old values says nothing about the new ones.
watch(params.requestKey, () => {
  if (exportError.value?.kind === 'parameters') exportError.value = null
})

onBeforeUnmount(() => {
  disposed = true
  metaController?.abort()
  renderController?.abort()
  metaController = null
  renderController = null
  abortExport()
})

function refresh(): void {
  if (report.value) void fetchResult(report.value.id)
}

function retryLoad(): void {
  void load()
}

function back(): void {
  void router.push(LIST_ROUTE)
}

function openEdit(): void {
  if (report.value) void router.push(`/reports/${report.value.id}/edit`)
}

function openSql(): void {
  const current = report.value
  if (!current || !canViewSql.value) return
  if (!params.checkValues()) {
    ElMessage.warning('请按参数栏里的提示填写或修改后再查看 SQL')
    return
  }
  const body = params.requestBody()
  sqlRequest.value = {
    name: current.name,
    basis: current.parameters.length > 0 ? '已保存的报表和参数栏当前的值' : '已保存的报表',
    load: async (signal) => {
      try {
        return await getReportSql(current.id, body, signal)
      } catch (e) {
        if (!signal.aborted) showIfNotVisible(e)
        throw e
      }
    },
  }
}

function onVisibilitySaved(change: VisibilityChange): void {
  visibilityOpen.value = false
  if (report.value) report.value = applyVisibility(report.value, change)
}

function onVisibilityRefused(e: ApiError): void {
  visibilityOpen.value = false
  if (showIfNotVisible(e)) return
  handleApiError(e)
  void load()
}

async function remove(): Promise<void> {
  const current = report.value
  if (!current || deleting.value) return
  if (!(await confirmDeleteReport(current.name))) return
  if (disposed) return
  deleting.value = true
  try {
    await deleteReport(current.id)
    if (disposed) return
    ElMessage.success(`已删除「${current.name}」`)
    void router.push(LIST_ROUTE)
  } catch (e) {
    const here = !disposed && report.value?.id === current.id
    if (here && showIfNotVisible(e)) return
    if (explainReportDeleteError(e) === 'gone' && here) void router.push(LIST_ROUTE)
  } finally {
    if (!disposed) deleting.value = false
  }
}
</script>

<template>
  <section
    class="report-view"
    data-test="report-view"
    :data-render-state="bodyState"
  >
    <header class="report-view__head">
      <el-button
        link
        data-test="back"
        @click="back"
      >
        ← 报表
      </el-button>
      <template v-if="report">
        <h2
          class="report-view__title"
          data-test="title"
        >
          {{ report.name }}
        </h2>
        <el-tag
          size="small"
          :type="visibilityTagType(report.visibility)"
          data-test="visibility"
        >
          {{ visibilityLabel(report) }}
        </el-tag>
        <span class="report-view__spacer" />
        <el-button
          size="small"
          :loading="loadingResult"
          :disabled="loadingResult"
          data-test="refresh"
          @click="refresh"
        >
          刷新
        </el-button>
        <el-button
          v-if="canGetResult"
          size="small"
          :loading="exporting"
          :disabled="exporting"
          data-test="export"
          @click="exportExcel"
        >
          {{ exporting ? '正在导出…' : '导出 Excel' }}
        </el-button>
        <el-button
          v-if="canGetResult"
          size="small"
          :disabled="!printable"
          data-test="print"
          @click="printSheet?.print()"
        >
          打印
        </el-button>
        <el-button
          v-if="canViewSql && canGetResult"
          size="small"
          data-test="view-sql"
          @click="openSql"
        >
          查看 SQL
        </el-button>
        <el-button
          v-if="canEdit"
          type="primary"
          size="small"
          data-test="edit"
          @click="openEdit"
        >
          编辑
        </el-button>
        <el-button
          v-if="canSetVisibility"
          size="small"
          :disabled="deleting"
          data-test="set-visibility"
          @click="visibilityOpen = true"
        >
          可见范围
        </el-button>
        <el-button
          v-if="canDelete"
          type="danger"
          plain
          size="small"
          :loading="deleting"
          :disabled="deleting"
          data-test="delete"
          @click="remove"
        >
          删除
        </el-button>
      </template>
    </header>

    <p
      v-if="loadingMeta && !report"
      class="report-view__loading"
      data-test="loading-meta"
    >
      加载中…
    </p>

    <div
      v-else-if="metaError"
      class="report-view__panel"
      :data-error-kind="metaError.kind"
      data-test="meta-error"
    >
      <el-alert
        :type="metaError.kind === 'not-visible' ? 'warning' : metaError.kind === 'not-found' ? 'info' : 'error'"
        :closable="false"
        show-icon
        :title="metaError.kind === 'not-visible' ? '无权查看此报表' : metaError.kind === 'not-found' ? '报表不存在' : '报表加载失败'"
      >
        <error-notice
          :message="metaError.message"
          :request-id="metaError.requestId"
        />
        <div class="report-view__error-actions">
          <el-button
            v-if="metaError.retryable"
            size="small"
            type="primary"
            data-test="retry-meta"
            @click="retryLoad"
          >
            重试
          </el-button>
          <el-button
            size="small"
            data-test="error-back"
            @click="back"
          >
            返回报表列表
          </el-button>
        </div>
      </el-alert>
    </div>

    <template v-else-if="report">
      <p
        v-if="report.description"
        class="report-view__description"
        data-test="description"
      >
        {{ report.description }}
      </p>
      <dl
        class="report-view__meta"
        data-test="meta"
      >
        <dt>所有者</dt>
        <dd data-test="meta-owner">
          {{ report.ownerName }}
        </dd>
        <dt>更新时间</dt>
        <dd data-test="meta-updated">
          {{ formatDateTime(report.updatedAt) }}
        </dd>
        <template v-if="result">
          <dt>取数时间</dt>
          <dd data-test="generated-at">
            {{ formatDateTimeSeconds(result.generatedAt) }}
          </dd>
        </template>
      </dl>

      <report-parameter-bar
        v-if="canGetResult"
        :parameters="report.parameters ?? []"
        :values="params.values.value"
        :time-zone-note="params.timeZoneNote.value"
        :errors="params.errors.value"
        :load-candidates="loadCandidates"
        :candidate-key="() => String(reportId)"
        :changed="params.hasOverrides.value"
        :stale="parametersStale"
        :loading="loadingResult && !parametersStale"
        @change="params.setValue"
        @reset="params.restoreDefaults()"
        @query="refresh"
      />

      <p
        v-if="canGetResult && exportDiffers"
        class="report-view__export-note"
        data-test="export-differs"
      >
        下面的结果是按之前的参数查询的，「导出 Excel」将按当前参数导出，「打印」打印的是下面的结果。
      </p>

      <report-export-error
        v-if="exportError"
        :error="exportError"
        :unknown-parameter-messages="unknownExportParameterErrors"
        @retry="exportExcel"
        @reload="retryLoad"
        @close="exportError = null"
      />

      <div
        v-if="result && result.notices.length > 0"
        class="report-view__notices"
        data-test="report-notices"
      >
        <el-alert
          v-for="(notice, index) in result.notices"
          :key="index"
          type="warning"
          :closable="false"
          show-icon
          :title="notice.message"
          data-test="report-notice"
        />
      </div>

      <div
        class="report-view__content"
        data-test="report-body"
      >
        <div
          v-if="loadingResult && !result"
          class="report-view__loading"
          data-test="loading-result"
        >
          正在取数…
        </div>

        <p
          v-else-if="awaitingQuery"
          class="report-view__loading"
          data-test="needs-parameters"
        >
          <template v-if="missingNames">
            请先填写必填参数{{ missingNames }}，再点击「查询」。
          </template>
          <template v-else-if="params.canQuery.value">
            点击「查询」查看结果。
          </template>
          <template v-else>
            请改正参数后点击「查询」。
          </template>
        </p>

        <div
          v-else-if="renderError"
          class="report-view__panel"
          :data-error-kind="renderError.kind"
          data-test="render-error"
        >
          <not-granted-notice v-if="renderError.kind === 'not-granted'">
            <p class="report-view__note">
              你仍可查看报表信息或删除自己的报表。
            </p>
          </not-granted-notice>

          <el-alert
            v-else-if="renderError.kind === 'not-found'"
            type="info"
            :closable="false"
            show-icon
            title="报表不存在"
          >
            <error-notice
              :message="renderError.message"
              :request-id="renderError.requestId"
            />
            <div class="report-view__error-actions">
              <el-button
                size="small"
                data-test="error-back"
                @click="back"
              >
                返回报表列表
              </el-button>
            </div>
          </el-alert>

          <el-alert
            v-else-if="renderError.kind === 'too-large'"
            type="warning"
            :closable="false"
            show-icon
            title="报表结果超过上限，未能生成"
          >
            <error-notice
              :message="renderError.message"
              :request-id="renderError.requestId"
            />
            <p
              v-if="renderError.limitDetail"
              class="report-view__limit"
              data-test="limit-detail"
            >
              {{ renderError.limitDetail }}
            </p>
          </el-alert>

          <el-alert
            v-else-if="renderError.kind === 'busy'"
            type="warning"
            :closable="false"
            show-icon
            title="系统繁忙，请稍后重试"
          >
            <error-notice
              :message="renderError.message"
              :request-id="renderError.requestId"
            />
            <div class="report-view__error-actions">
              <el-button
                size="small"
                type="primary"
                data-test="retry-render"
                @click="refresh"
              >
                重试
              </el-button>
            </div>
          </el-alert>

          <el-alert
            v-else-if="renderError.kind === 'parameters'"
            type="warning"
            :closable="false"
            show-icon
            title="参数有误，未能取数"
          >
            <error-notice
              :message="unknownParameterErrors.length > 0 ? unknownParameterErrors.join('；') : '请按参数栏里的提示修改后重新查询。'"
              :request-id="renderError.requestId"
            />
            <div
              v-if="unknownParameterErrors.length > 0"
              class="report-view__error-actions"
            >
              <el-button
                size="small"
                type="primary"
                data-test="reload-report"
                @click="retryLoad"
              >
                参数已变更，重新加载报表
              </el-button>
            </div>
          </el-alert>

          <el-alert
            v-else-if="renderError.kind === 'invalid' || renderError.kind === 'data-invalid'"
            type="error"
            :closable="false"
            show-icon
            :title="renderError.kind === 'invalid' ? '报表模板有错误，无法生成结果' : '报表数据异常，无法生成结果'"
          >
            <error-notice
              :message="renderError.message"
              :request-id="renderError.requestId"
            />
            <ul
              v-if="showProblemsList"
              class="report-view__problems"
              data-test="report-problems"
            >
              <li
                v-for="(problem, idx) in renderError.problems"
                :key="`${problem.path}-${idx}`"
              >
                {{ problem.message }}
              </li>
            </ul>
          </el-alert>

          <el-alert
            v-else
            type="error"
            :closable="false"
            show-icon
            title="报表取数失败"
          >
            <error-notice
              :message="renderError.message"
              :request-id="renderError.requestId"
            />
            <div class="report-view__error-actions">
              <el-button
                v-if="renderError.retryable"
                size="small"
                type="primary"
                data-test="retry-render"
                @click="refresh"
              >
                重试
              </el-button>
            </div>
          </el-alert>
        </div>

        <div
          v-else-if="result"
          class="report-view__result"
        >
          <report-table :result="result" />
          <div
            v-if="loadingResult"
            class="report-view__refreshing"
            data-test="refreshing"
          >
            正在刷新…
          </div>
        </div>
      </div>
    </template>

    <visibility-dialog
      v-if="visibilityOpen && report"
      kind="REPORT"
      :resource="report"
      @close="visibilityOpen = false"
      @saved="onVisibilitySaved"
      @refused="onVisibilityRefused"
    />

    <report-sql-dialog
      :request="sqlRequest"
      @close="sqlRequest = null"
    />

    <report-print-sheet
      ref="printSheet"
      :title="report?.name ?? ''"
      :result="printable"
    />
  </section>
</template>

<style scoped>
.report-view {
  display: flex;
  flex-direction: column;
  gap: 12px;
}

.report-view__head {
  display: flex;
  align-items: center;
  gap: 12px;
}

.report-view__title {
  margin: 0;
  font-size: 20px;
}

.report-view__spacer {
  flex: 1;
}

.report-view__description {
  margin: 0;
  color: var(--el-text-color-regular);
}

.report-view__meta {
  display: flex;
  flex-wrap: wrap;
  gap: 6px 16px;
  margin: 0;
  font-size: 13px;
  color: var(--el-text-color-regular);
}

.report-view__meta dt {
  color: var(--el-text-color-secondary);
}

.report-view__meta dd {
  margin: 0 12px 0 0;
}

.report-view__export-note {
  margin: 0;
  font-size: 13px;
  color: var(--el-color-warning-dark-2);
}

.report-view__notices {
  display: flex;
  flex-direction: column;
  gap: 8px;
}

.report-view__content {
  min-height: 200px;
}

.report-view__loading {
  padding: 24px 0;
  color: var(--el-text-color-secondary);
}

.report-view__panel {
  max-width: 760px;
}

.report-view__note,
.report-view__limit {
  margin: 6px 0 0;
  font-size: 13px;
}

.report-view__problems {
  margin: 8px 0 0;
  padding-left: 18px;
  font-size: 13px;
  line-height: 1.6;
}

.report-view__error-actions {
  margin-top: 10px;
  display: flex;
  gap: 8px;
}

.report-view__result {
  position: relative;
}

.report-view__refreshing {
  position: absolute;
  inset: 0;
  display: flex;
  align-items: center;
  justify-content: center;
  background: rgb(255 255 255 / 65%);
  color: var(--el-text-color-secondary);
  font-size: 13px;
}
</style>
