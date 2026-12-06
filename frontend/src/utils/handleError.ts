// Shows an API error the US-71 way (架构 §3.3 step 8). Called from catch blocks, and
// installed as app.config.errorHandler in main.ts for errors nobody caught.
import { h } from 'vue'
import { ElMessage } from 'element-plus'
import ErrorNotice from '../components/common/ErrorNotice.vue'
import { fieldErrorMap, isAbortError, isApiError, type ApiError } from '../api/errors'

export interface HandleErrorOptions {
  /**
   * `VALIDATION_FAILED` with `fieldErrors`: receives them keyed by field path instead of a
   * toast, so the form can show each under its field (PRD §2.12). See useFieldErrors.
   */
  onFieldErrors?: (errors: Record<string, string>, err: ApiError) => void
}

export type VersionConflictHandler = (err: ApiError) => void
export type ReferencesHandler = (err: ApiError) => void

let versionConflictHandler: VersionConflictHandler | null = null
let referencesHandler: ReferencesHandler | null = null

/**
 * Hook for the version-conflict dialog (#32, PRD §2.7). Until something registers,
 * `VERSION_CONFLICT` falls back to the normal toast. Returns an unregister function.
 */
export function setVersionConflictHandler(handler: VersionConflictHandler): () => void {
  versionConflictHandler = handler
  return () => {
    if (versionConflictHandler === handler) versionConflictHandler = null
  }
}

/**
 * Hook for the references dialog (#185, PRD US-72, 架构 §3.3). Until something registers,
 * `RESOURCE_IN_USE` / `DATASET_FIELD_IN_USE` falls back to the normal toast.
 */
export function setReferencesHandler(handler: ReferencesHandler): () => void {
  referencesHandler = handler
  return () => {
    if (referencesHandler === handler) referencesHandler = null
  }
}

/** How long the toast stays; hovering pauses it so the request ID can be copied. */
export const ERROR_TOAST_DURATION_MS = 8000

export function showErrorToast(err: Pick<ApiError, 'message' | 'requestId'>): void {
  ElMessage.error({
    message: h(ErrorNotice, { message: err.message, requestId: err.requestId }),
    duration: ERROR_TOAST_DURATION_MS,
    showClose: true,
  })
}

export function handleApiError(e: unknown, options: HandleErrorOptions = {}): void {
  // Cancelled requests (useChartData debounce, leaving a page) are not errors.
  if (isAbortError(e)) return
  if (!isApiError(e)) {
    console.error(e)
    return
  }
  switch (e.code) {
    case 'UNAUTHENTICATED':
      // http.ts already sent the user to the login page.
      return
    case 'VERSION_CONFLICT':
      if (versionConflictHandler) {
        versionConflictHandler(e)
        return
      }
      break
    case 'RESOURCE_IN_USE':
    case 'DATASET_FIELD_IN_USE':
      if (referencesHandler) {
        referencesHandler(e)
        return
      }
      break
    case 'VALIDATION_FAILED':
      if (options.onFieldErrors && e.fieldErrors.length > 0) {
        options.onFieldErrors(fieldErrorMap(e.fieldErrors), e)
        return
      }
      break
  }
  showErrorToast(e)
}
