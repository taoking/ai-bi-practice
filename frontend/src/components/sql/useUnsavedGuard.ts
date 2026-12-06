// Dirty-state and unsaved-changes leave guard for SQL dataset pages (PRD US-34, reused by #187).
import { getCurrentInstance, onBeforeUnmount, onMounted, toValue, type MaybeRefOrGetter } from 'vue'
import { onBeforeRouteLeave } from 'vue-router'
import { ElMessageBox } from 'element-plus'

export const UNSAVED_LEAVE_TITLE = '未保存的修改'
export const UNSAVED_LEAVE_MESSAGE = '有未保存的修改，确定要离开吗？'

/** Normalizes line endings so CRLF/LF differences do not cause false dirty flags. */
export function normalizeSqlLineEndings(sql: string): string {
  return sql.replace(/\r\n?/g, '\n')
}

/** Returns true when `currentSql` differs from `savedSql` after normalizing line endings. */
export function isSqlDirty(currentSql: string, savedSql: string): boolean {
  return normalizeSqlLineEndings(currentSql) !== normalizeSqlLineEndings(savedSql)
}

export interface UnsavedGuardOptions {
  /** Reactive ref or getter indicating whether the page currently has unsaved changes. */
  dirty: MaybeRefOrGetter<boolean>
  /** Prompt text shown in the in-app route-leave confirmation dialog. */
  message?: string
  /** Confirmation dialog title. */
  title?: string
  /** Custom confirmation handler (defaults to `ElMessageBox.confirm`). */
  confirmLeave?: (message: string, title: string) => Promise<boolean>
  /** Whether to attach a window `beforeunload` handler (default: true). */
  beforeUnload?: boolean
  /** Whether to register Vue Router `onBeforeRouteLeave` when a router is installed (default: true). */
  routeLeave?: boolean
}

export interface UnsavedGuardHandle {
  /**
   * Checks whether navigation should proceed right now; returns `true` when clean or bypassed,
   * otherwise prompts the user with the configured confirmation dialog.
   */
  confirmCanLeave: () => Promise<boolean>
  /**
   * Executes `fn` while temporarily bypassing both `beforeunload` and `onBeforeRouteLeave` guards
   * (e.g. redirecting immediately after a successful save).
   */
  runWithoutGuard: <T>(fn: () => T | Promise<T>) => Promise<T>
}

async function defaultConfirmLeave(message: string, title: string): Promise<boolean> {
  try {
    await ElMessageBox.confirm(message, title, {
      type: 'warning',
      confirmButtonText: '离开',
      cancelButtonText: '留下',
    })
    return true
  } catch {
    return false
  }
}

/**
 * Registers both `window.beforeunload` and Vue Router `onBeforeRouteLeave` guards while `dirty`
 * evaluates to `true`, prompting "有未保存的修改" before losing edits (PRD US-34).
 */
export function useUnsavedGuard(options: UnsavedGuardOptions): UnsavedGuardHandle {
  const message = options.message ?? UNSAVED_LEAVE_MESSAGE
  const title = options.title ?? UNSAVED_LEAVE_TITLE
  const confirmFn = options.confirmLeave ?? defaultConfirmLeave
  const enableBeforeUnload = options.beforeUnload ?? true
  const enableRouteLeave = options.routeLeave ?? true

  let bypassCount = 0

  function shouldBlock(): boolean {
    return bypassCount === 0 && Boolean(toValue(options.dirty))
  }

  function onBeforeUnload(event: BeforeUnloadEvent): void {
    if (!shouldBlock()) return
    event.preventDefault()
    event.returnValue = ''
  }

  async function confirmCanLeave(): Promise<boolean> {
    if (!shouldBlock()) return true
    return confirmFn(message, title)
  }

  async function runWithoutGuard<T>(fn: () => T | Promise<T>): Promise<T> {
    bypassCount += 1
    try {
      return await fn()
    } finally {
      bypassCount -= 1
    }
  }

  if (enableBeforeUnload && typeof window !== 'undefined') {
    onMounted(() => {
      window.addEventListener('beforeunload', onBeforeUnload)
    })
    onBeforeUnmount(() => {
      window.removeEventListener('beforeunload', onBeforeUnload)
    })
  }

  const instance = getCurrentInstance()
  const hasRouter = Boolean(instance?.appContext.config.globalProperties.$router)
  if (enableRouteLeave && hasRouter) {
    onBeforeRouteLeave(async () => {
      return confirmCanLeave()
    })
  }

  return { confirmCanLeave, runWithoutGuard }
}
