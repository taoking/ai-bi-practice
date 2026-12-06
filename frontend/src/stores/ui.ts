// Global dialogs (架构 §3.1, §3.3, §3.4):
// - Version-conflict dialog (PRD §2.7, US-73)
// - Reference-details dialog (PRD US-72, `RESOURCE_IN_USE` / `DATASET_FIELD_IN_USE`)
import { defineStore } from 'pinia'
import { shallowRef } from 'vue'
import { isApiError, type ApiError } from '../api/errors'
import { referencesStateFromError, type ReferencesAction, type ReferencesState } from '../utils/references'

export type { ReferencesAction, ReferencesState }

/** What "重新加载（放弃我的修改）" does: fetch the latest data and drop the user's edits. */
export type ConflictReload = () => void | Promise<void>

export interface ConflictState {
  error: ApiError
  reload: ConflictReload
}

/** Used when no page registered a reload: reload the whole page from the server. */
export function reloadWholePage(): void {
  window.location.reload()
}

export const useUiStore = defineStore('ui', () => {
  const conflict = shallowRef<ConflictState | null>(null)
  const references = shallowRef<ReferencesState | null>(null)
  /** Registered reloads; the last one (the innermost open page or dialog) wins. */
  const reloads: ConflictReload[] = []

  /** See composables/useConflictReload. Returns the unregister function. */
  function registerConflictReload(reload: ConflictReload): () => void {
    reloads.push(reload)
    return () => {
      const i = reloads.lastIndexOf(reload)
      if (i >= 0) reloads.splice(i, 1)
    }
  }

  function openConflict(error: ApiError): void {
    conflict.value = { error, reload: reloads.at(-1) ?? reloadWholePage }
  }

  function closeConflict(): void {
    conflict.value = null
  }

  function openReferences(input: ReferencesState | ApiError): void {
    references.value = isApiError(input) ? referencesStateFromError(input) : input
  }

  function closeReferences(): void {
    references.value = null
  }

  return {
    conflict,
    references,
    registerConflictReload,
    openConflict,
    closeConflict,
    openReferences,
    closeReferences,
  }
})
