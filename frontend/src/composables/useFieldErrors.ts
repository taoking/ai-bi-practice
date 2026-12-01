import { ref } from 'vue'
import type { ApiError } from '../api/errors'
import { showErrorToast } from '../utils/handleError'

/**
 * Backend field errors for a form (PRD §2.12, US-71). Bind `:error="fieldErrors.name"` on
 * el-form-item and pass `onFieldErrors` to handleApiError:
 *
 *   const { fieldErrors, onFieldErrors } = useFieldErrors(['name', 'host'])
 *   catch (e) { handleApiError(e, { onFieldErrors }) }
 *
 * `fields` lists the paths the form shows under an el-form-item. Errors on any other path
 * (`version`, `id`, ...) would have nowhere to appear, so they become one toast instead of
 * being dropped silently (PR #61 review).
 */
export function useFieldErrors(fields: readonly string[]) {
  const fieldErrors = ref<Record<string, string>>({})

  function onFieldErrors(errors: Record<string, string>, err?: Pick<ApiError, 'requestId'>): void {
    const shown: Record<string, string> = {}
    const rest: string[] = []
    for (const [field, message] of Object.entries(errors)) {
      if (fields.includes(field)) shown[field] = message
      else rest.push(message)
    }
    fieldErrors.value = shown
    if (rest.length > 0) showErrorToast({ message: rest.join('；'), requestId: err?.requestId })
  }

  function clearFieldErrors(): void {
    fieldErrors.value = {}
  }

  return { fieldErrors, onFieldErrors, clearFieldErrors }
}
