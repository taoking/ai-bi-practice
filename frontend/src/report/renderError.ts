// Maps API errors from report detail / render / preview calls to structured in-place view state
// (架构 §3.7, openapi.yaml `getReport`, `renderReport`, `ReportInvalidDetails`,
// `ReportDataInvalidDetails`, `ReportTooLargeDetails`).
// Report view errors are shown in place rather than via toasts / modal popups.
import { ApiError, fieldErrorMap, isApiError } from '../api/errors'
import type {
  ReportDataInvalidDetails,
  ReportInvalidDetails,
  ReportProblem,
  ReportTooLargeDetails,
} from '../api/types'

export type ReportErrorKind =
  | 'not-visible'
  | 'not-granted'
  | 'not-found'
  | 'invalid'
  | 'data-invalid'
  | 'too-large'
  | 'busy'
  | 'parameters'
  | 'general'

export interface ReportDataInvalidDetail {
  reason: ReportDataInvalidDetails['reason'] | string
  cellId?: string
  sourceId?: string
}

export interface ReportViewError {
  kind: ReportErrorKind
  message: string
  requestId?: string
  /** Detailed template validation issues (only present for ADMIN / granted owner). */
  problems?: readonly ReportProblem[]
  /** Structured details for `REPORT_DATA_INVALID` (when present, e.g. designer preview). */
  dataInvalid?: ReportDataInvalidDetail
  /** Human-readable limit explanation (only present for ADMIN / granted owner on REPORT_TOO_LARGE). */
  limitDetail?: string
  /** 400 on parameter values: message by parameter ID, shown at that parameter's control (#565). */
  parameterErrors?: Readonly<Record<string, string>>
  /** Whether the user can retry in place (e.g. busy / transient failures). */
  retryable: boolean
}

const TOO_LARGE_LABELS: Readonly<Record<ReportTooLargeDetails['limit'], (max: number) => string>> = {
  TEMPLATE_BYTES: (max) => `模板体积超过上限（最多 ${Math.round(max / 1024)} KB）`,
  TEMPLATE_ROWS: (max) => `模板行数超过上限（最多 ${max} 行）`,
  TEMPLATE_COLUMNS: (max) => `模板列数超过上限（最多 ${max} 列）`,
  TEMPLATE_CELLS: (max) => `模板格子数超过上限（最多 ${max} 个）`,
  QUERIES: (max) => `报表查询条数超过上限（最多 ${max} 条）`,
  QUERY_ROWS: (max) => `单条查询结果超过上限（最多 ${max} 行）`,
  RESULT_CELLS: (max) => `报表结果格子数超过上限（最多 ${max} 格）`,
  RESULT_COLUMNS: (max) => `报表结果列数超过上限（最多 ${max} 列）`,
  RESULT_TEXT_LENGTH: (max) => `插入参数的文字和结果是文字的公式合计过长（最多 ${max} 个字符）`,
  CELL_TEXT_LENGTH: (max) => `单格文字长度超过 Excel 上限（最多 ${max} 个字符）`,
  SQL_TEXT_LENGTH: (max) => `SQL 和参数的总长度超过上限（最多 ${max} 个字符）`,
}

function extractProblems(details: unknown): ReportProblem[] | undefined {
  if (!details || typeof details !== 'object') return undefined
  const d = details as Partial<ReportInvalidDetails>
  if (!Array.isArray(d.problems)) return undefined
  const out: ReportProblem[] = []
  for (const item of d.problems) {
    if (!item || typeof item !== 'object') continue
    const p = item as Partial<ReportProblem>
    if (typeof p.message === 'string' && typeof p.path === 'string' && typeof p.reason === 'string') {
      out.push({
        path: p.path,
        reason: p.reason,
        message: p.message,
        ...(typeof p.cellId === 'string' ? { cellId: p.cellId } : {}),
        ...(typeof p.relatedCellId === 'string' ? { relatedCellId: p.relatedCellId } : {}),
        ...(typeof p.sourceId === 'string' ? { sourceId: p.sourceId } : {}),
      })
    }
  }
  return out.length > 0 ? out : undefined
}

function extractDataInvalidDetail(details: unknown): ReportDataInvalidDetail | undefined {
  if (!details || typeof details !== 'object') return undefined
  const d = details as Partial<ReportDataInvalidDetails>
  if (typeof d.reason !== 'string' || d.reason.length === 0) return undefined
  return {
    reason: d.reason,
    ...(typeof d.cellId === 'string' && d.cellId.length > 0 ? { cellId: d.cellId } : {}),
    ...(typeof d.sourceId === 'string' && d.sourceId.length > 0 ? { sourceId: d.sourceId } : {}),
  }
}

function formatTooLargeDetail(details: unknown): string | undefined {
  if (!details || typeof details !== 'object') return undefined
  const d = details as Partial<ReportTooLargeDetails>
  if (typeof d.limit !== 'string' || typeof d.max !== 'number' || !Number.isFinite(d.max)) return undefined
  if (Object.hasOwn(TOO_LARGE_LABELS, d.limit)) {
    return TOO_LARGE_LABELS[d.limit as ReportTooLargeDetails['limit']](d.max)
  }
  return `超出上限（${d.limit}：最多 ${d.max}）`
}

const PARAMETER_FIELD_PREFIX = 'parameters.'

/** `fieldErrors` on `parameters.<id>`, by parameter ID; `undefined` when there are none. */
function extractParameterErrors(e: ApiError): Record<string, string> | undefined {
  const out: Record<string, string> = {}
  for (const [field, message] of Object.entries(fieldErrorMap(e.fieldErrors))) {
    if (field.startsWith(PARAMETER_FIELD_PREFIX)) out[field.slice(PARAMETER_FIELD_PREFIX.length)] = message
  }
  return Object.keys(out).length > 0 ? out : undefined
}

/**
 * Always this text, not the one of the backend: a draft, a report shared with others and a withdrawn one must look
 * the same, and an older backend says "not published" (按人可见范围设计 §11 Q4).
 */
const NOT_VISIBLE_MESSAGE = '你没有权限查看这份报表。'

/** The user may not see this report. `REPORT_NOT_PUBLISHED` only comes from an older backend. */
export function isReportNotVisible(e: unknown): boolean {
  return isApiError(e) && (e.code === 'RESOURCE_NOT_VISIBLE' || e.code === 'REPORT_NOT_PUBLISHED')
}

/** For errors shown with the backend's own message: every kind of "not visible" becomes the same one. */
export function maskNotVisible(e: unknown): unknown {
  if (!isApiError(e) || !isReportNotVisible(e)) return e
  return new ApiError(e.status, { code: 'RESOURCE_NOT_VISIBLE', message: NOT_VISIBLE_MESSAGE, requestId: e.requestId })
}

/**
 * Classifies an error caught during `getReport` / `renderReport` / `previewReport` for in-place
 * display. Returns `null` for `UNAUTHENTICATED` (already handled globally by `http.ts`).
 */
export function classifyReportError(e: unknown, fallbackMessage = '报表加载失败'): ReportViewError | null {
  if (!isApiError(e)) {
    return {
      kind: 'general',
      message: fallbackMessage,
      retryable: true,
    }
  }
  if (e.code === 'UNAUTHENTICATED') return null
  if (isReportNotVisible(e)) {
    return { kind: 'not-visible', message: NOT_VISIBLE_MESSAGE, requestId: e.requestId, retryable: false }
  }

  switch (e.code) {
    case 'VALIDATION_FAILED': {
      const parameterErrors = extractParameterErrors(e)
      return {
        kind: parameterErrors ? 'parameters' : 'general',
        message: e.message || fallbackMessage,
        requestId: e.requestId,
        ...(parameterErrors ? { parameterErrors } : {}),
        retryable: !parameterErrors,
      }
    }
    case 'DATASOURCE_NOT_GRANTED':
      return {
        kind: 'not-granted',
        message: e.message || '你没有这个数据源的使用授权，请联系管理员。',
        requestId: e.requestId,
        retryable: false,
      }
    case 'NOT_FOUND':
      return {
        kind: 'not-found',
        message: e.message || '报表不存在或已被删除。',
        requestId: e.requestId,
        retryable: false,
      }
    case 'REPORT_INVALID': {
      const problems = extractProblems(e.details)
      return {
        kind: 'invalid',
        message: e.message || '报表模板有错误，无法生成结果。',
        requestId: e.requestId,
        problems,
        retryable: false,
      }
    }
    case 'REPORT_DATA_INVALID': {
      const dataInvalid = extractDataInvalidDetail(e.details)
      return {
        kind: 'data-invalid',
        message: e.message || '报表数据异常，无法生成结果。',
        requestId: e.requestId,
        ...(dataInvalid ? { dataInvalid } : {}),
        retryable: false,
      }
    }
    case 'REPORT_TOO_LARGE': {
      const limitDetail = formatTooLargeDetail(e.details)
      return {
        kind: 'too-large',
        message: e.message || '报表数据超过上限，请缩小数据范围。',
        requestId: e.requestId,
        limitDetail,
        retryable: false,
      }
    }
    case 'QUERY_BUSY':
      return {
        kind: 'busy',
        message: e.message || '当前同时生成的报表过多或数据源繁忙，请稍后重试。',
        requestId: e.requestId,
        retryable: true,
      }
    default:
      return {
        kind: 'general',
        message: e.message || fallbackMessage,
        requestId: e.requestId,
        retryable: true,
      }
  }
}
