// Helpers for routing SQL dataset save / dry-run errors to SqlWorkbench vs form fields / dialogs
// (PRD US-19, US-33, US-34; openapi.yaml createSqlDataset / dryRunSql / updateDatasetSql).
import { fieldErrorMap, isApiError, type ApiError } from '../../api/errors'
import type { ErrorCode } from '../../api/types'

/** Error codes rendered inline in SqlWorkbench (line highlight + structured explanation). */
const SQL_WORKBENCH_ERROR_CODES: ReadonlySet<ErrorCode> = new Set<ErrorCode>([
  'SQL_PARSE_ERROR',
  'SQL_NOT_ALLOWED',
  'QUERY_FAILED',
  'QUERY_TIMEOUT',
  'QUERY_BUSY',
  'DATASOURCE_UNAVAILABLE',
  'CREDENTIAL_DECRYPT_FAILED',
])

/** True when `e` is an API error that belongs in SqlWorkbench's error panel rather than a toast. */
export function isSqlWorkbenchError(e: unknown): e is ApiError {
  return isApiError(e) && SQL_WORKBENCH_ERROR_CODES.has(e.code)
}

/**
 * Splits a `VALIDATION_FAILED` error into a flag indicating whether `sql` has errors and a map of
 * all non-`sql` field errors (e.g. `name`, `description`) so the form and SqlWorkbench each display
 * their own part without duplicate toasts.
 */
export function splitSqlValidationErrors(e: ApiError): {
  hasSqlError: boolean
  otherFieldErrors: Record<string, string>
} {
  const all = fieldErrorMap(e.fieldErrors)
  const hasSqlError = 'sql' in all
  const otherFieldErrors: Record<string, string> = {}
  for (const [field, message] of Object.entries(all)) {
    if (field !== 'sql') otherFieldErrors[field] = message
  }
  return { hasSqlError, otherFieldErrors }
}
