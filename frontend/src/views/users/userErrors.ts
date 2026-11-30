// How the user-management page shows errors (PRD US-05) on top of the US-71 defaults.
import { isApiError, type ApiError } from '../../api/errors'
import { handleApiError, showErrorToast, type HandleErrorOptions } from '../../utils/handleError'

export const LAST_ADMIN_MESSAGE = '系统里至少要保留一个启用的管理员，此操作已取消'

/**
 * - `LAST_ADMIN`: a fixed explanation (with the request ID).
 * - `VALIDATION_FAILED` outside a form (e.g. `SELF_OPERATION` on disable / delete): the
 *   field messages ("不能对自己执行此操作") as a toast, unless the caller shows them in a form.
 * - everything else (incl. `VERSION_CONFLICT` → conflict dialog): handleApiError.
 */
export function handleUserError(e: unknown, options: HandleErrorOptions = {}): void {
  if (isApiError(e) && e.code === 'LAST_ADMIN') {
    showErrorToast({ message: LAST_ADMIN_MESSAGE, requestId: e.requestId })
    return
  }
  handleApiError(e, {
    onFieldErrors:
      options.onFieldErrors ??
      ((errors: Record<string, string>, err: ApiError) => {
        showErrorToast({ message: Object.values(errors).join('；'), requestId: err.requestId })
      }),
  })
}
