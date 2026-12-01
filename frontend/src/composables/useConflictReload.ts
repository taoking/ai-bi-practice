import { getCurrentScope, onScopeDispose } from 'vue'
import { useUiStore, type ConflictReload } from '../stores/ui'

/**
 * Tells the version-conflict dialog (PRD §2.7) how this page or dialog reloads its data,
 * for as long as the calling component lives. Call in `setup`: a dialog opened on top of a
 * page registers after the page, so its reload is the one used while it is open.
 * Without any registration the dialog reloads the whole browser page.
 */
export function useConflictReload(reload: ConflictReload): void {
  const unregister = useUiStore().registerConflictReload(reload)
  if (getCurrentScope()) onScopeDispose(unregister)
}
