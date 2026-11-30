import { ref } from 'vue'

/**
 * Backend field errors for a form (PRD §2.12, US-71). Bind `:error="fieldErrors.name"` on
 * el-form-item and pass `onFieldErrors` to handleApiError:
 *
 *   catch (e) { handleApiError(e, { onFieldErrors }) }
 */
export function useFieldErrors() {
  const fieldErrors = ref<Record<string, string>>({})

  function onFieldErrors(errors: Record<string, string>): void {
    fieldErrors.value = errors
  }

  function clearFieldErrors(): void {
    fieldErrors.value = {}
  }

  return { fieldErrors, onFieldErrors, clearFieldErrors }
}
