export { default as SqlEditor } from './SqlEditor.vue'
export { default as SqlWorkbench } from './SqlWorkbench.vue'
export {
  extractSqlError,
  formatErrorLocation,
  positionToLineColumn,
  SQL_MAX_LENGTH,
  SQL_NOT_ALLOWED_REASON_LABELS,
  type SqlErrorInfo,
  type SqlErrorLocation,
} from './sqlError'
export {
  computeInsertionText,
  formatColumnRef,
  formatIdentifier,
  formatTableRef,
  isPlainIdentifier,
} from './sqlInsert'
export {
  isSqlDirty,
  normalizeSqlLineEndings,
  UNSAVED_LEAVE_MESSAGE,
  UNSAVED_LEAVE_TITLE,
  useUnsavedGuard,
  type UnsavedGuardHandle,
  type UnsavedGuardOptions,
} from './useUnsavedGuard'
