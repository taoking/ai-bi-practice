// Error type thrown by api/http.ts (架构 §3.1, §3.3; PRD §2.4).
// Error codes are typed as the generated `ErrorCode` union, so a misspelt code in a
// comparison like `err.code === 'CSRF_INVALD'` fails `npm run typecheck` (US-71).
import type { ErrorBody, ErrorCode, FieldError, NotFoundDetails } from './types'

/** Shown when the backend cannot be reached or answers with something that is not an ErrorBody (US-71). */
export const BACKEND_UNAVAILABLE_MESSAGE = '无法连接服务器'

export class ApiError extends Error {
  /** HTTP status; 0 when no response was received (network down). */
  readonly status: number
  readonly code: ErrorCode
  /** From the body, or the `X-Request-Id` header; absent when no response was received. */
  readonly requestId: string | undefined
  readonly details: ErrorBody['details']
  /** Only filled for `VALIDATION_FAILED`; empty otherwise. */
  readonly fieldErrors: FieldError[]

  constructor(status: number, body: Partial<ErrorBody> & Pick<ErrorBody, 'code' | 'message'>) {
    super(body.message)
    this.name = 'ApiError'
    this.status = status
    this.code = body.code
    this.requestId = body.requestId
    this.details = body.details
    this.fieldErrors = body.fieldErrors ?? []
  }
}

export function isApiError(e: unknown): e is ApiError {
  return e instanceof ApiError
}

/** `fetch` rejects with a DOMException named AbortError when its signal is aborted. */
export function isAbortError(e: unknown): boolean {
  return (
    typeof e === 'object' && e !== null && 'name' in e && (e as { name: unknown }).name === 'AbortError'
  )
}

/**
 * What a 404 `NOT_FOUND` says is missing (`details.resourceType`: `DATASOURCE`, `TABLE`, `DATASET`,
 * ...); `undefined` for other errors or when the backend left it out.
 */
export function notFoundResourceType(e: ApiError): NotFoundDetails['resourceType'] | undefined {
  if (e.code !== 'NOT_FOUND') return undefined
  const d = e.details
  return d && 'resourceType' in d ? d.resourceType : undefined
}

export function backendUnavailable(status = 0, requestId?: string): ApiError {
  return new ApiError(status, {
    code: 'BACKEND_UNAVAILABLE',
    message: BACKEND_UNAVAILABLE_MESSAGE,
    requestId,
  })
}

/**
 * Checks the shape of a parsed error response. Only the required fields are checked;
 * the code is not matched against the enum at runtime (a newer backend may add codes).
 */
export function isErrorBody(v: unknown): v is ErrorBody {
  if (typeof v !== 'object' || v === null) return false
  const o = v as Record<string, unknown>
  return (
    typeof o.code === 'string' &&
    o.code !== '' &&
    typeof o.message === 'string' &&
    (o.requestId === undefined || typeof o.requestId === 'string') &&
    (o.fieldErrors === undefined || Array.isArray(o.fieldErrors))
  )
}

/**
 * `fieldErrors` keyed by JSON path (`name`, `filters[0].values`), for `el-form-item :error`.
 * Several errors on one field are joined.
 */
export function fieldErrorMap(errors: readonly FieldError[]): Record<string, string> {
  const map: Record<string, string> = {}
  for (const fe of errors) {
    map[fe.field] = map[fe.field] ? `${map[fe.field]}；${fe.message}` : fe.message
  }
  return map
}
