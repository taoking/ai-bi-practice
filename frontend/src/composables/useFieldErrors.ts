import { ref, type Ref } from 'vue'
import type { ApiError } from '../api/errors'
import { showErrorToast } from '../utils/handleError'

/** Backend field errors keyed by field path; only the paths the form shows. */
export type FieldErrors<F extends string> = Partial<Record<F, string>>

export interface UseFieldErrors<F extends string> {
  fieldErrors: Ref<FieldErrors<F>>
  onFieldErrors(errors: Record<string, string>, err?: Pick<ApiError, 'requestId'>): void
  clearFieldErrors(): void
}

/**
 * Backend field errors for a form (PRD §2.12, US-71). Bind `:error="fieldErrors.name"` on
 * el-form-item and pass `onFieldErrors` to handleApiError:
 *
 *   const { fieldErrors, onFieldErrors } = useFieldErrors(['name', 'host'])
 *   catch (e) { handleApiError(e, { onFieldErrors }) }
 *
 * The argument says which paths the form shows under an el-form-item. Errors on any other path
 * (`version`, `id`, ...) would have nowhere to appear, so they become one toast instead of
 * being dropped silently (PR #61 review).
 *
 * - A field list types the keys of `fieldErrors`, so vue-tsc rejects a misspelt
 *   `fieldErrors.hots` in the template (PR #67 review).
 * - Forms with indexed paths (`measures[0].field`) pass a predicate instead. A type guard keeps
 *   the keys typed, e.g. `(p): p is \`measures[${number}].field\` => /^measures\[\d+\]\.field$/.test(p)`;
 *   a plain boolean predicate gives `string` keys.
 */
export function useFieldErrors<const F extends string>(fields: readonly F[]): UseFieldErrors<F>
export function useFieldErrors<F extends string>(accepts: (path: string) => path is F): UseFieldErrors<F>
export function useFieldErrors(accepts: (path: string) => boolean): UseFieldErrors<string>
export function useFieldErrors(
  fieldsOrAccepts: readonly string[] | ((path: string) => boolean),
): UseFieldErrors<string> {
  const accepts =
    typeof fieldsOrAccepts === 'function'
      ? fieldsOrAccepts
      : (path: string) => fieldsOrAccepts.includes(path)
  const fieldErrors = ref<FieldErrors<string>>({})

  function onFieldErrors(errors: Record<string, string>, err?: Pick<ApiError, 'requestId'>): void {
    const shown: Record<string, string> = {}
    const rest: string[] = []
    for (const [field, message] of Object.entries(errors)) {
      if (accepts(field)) shown[field] = message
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
