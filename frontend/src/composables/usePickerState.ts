// What a searchable datasource / dataset picker says when it has nothing to offer (#522). The page keeps its own
// request; it reports how each one ended:
// - nothing at all, without a search: an EDITOR is told that only granted datasources are listed;
// - a search without a match: "没有匹配的…";
// - a failed request: neither. The error itself is reported by the page as usual.
// Texts beside the picker, not in its dropdown: a remote ElSelect without options does not open until one types.
import { computed, ref, type ComputedRef } from 'vue'
import { useAuthStore } from '../stores/auth'

export const PICKER_LOAD_FAILED = '加载失败，请稍后重试'

export interface PickerState {
  /** Show `GRANTED_ONLY_NOTICE` beside the picker. ADMIN sees everything, so never for ADMIN. */
  showGrantedOnly: ComputedRef<boolean>
  /** For `no-data-text`. */
  noDataText: ComputedRef<string>
  /** `query` as sent ('' = none), `total` as answered. */
  succeeded(query: string, total: number): void
  failed(): void
  /** Back to "nothing known", for a picker that is opened again. */
  reset(): void
}

/** @param resourceName e.g. "数据集" */
export function usePickerState(resourceName: string): PickerState {
  const auth = useAuthStore()
  const nothingListed = ref(false)
  const lastFailed = ref(false)

  return {
    showGrantedOnly: computed(() => auth.role === 'EDITOR' && nothingListed.value),
    noDataText: computed(() => (lastFailed.value ? PICKER_LOAD_FAILED : `没有匹配的${resourceName}`)),
    succeeded(query, total) {
      lastFailed.value = false
      // A search without a match says nothing about the whole list.
      if (query === '' || total > 0) nothingListed.value = total === 0
    },
    failed() {
      lastFailed.value = true
    },
    reset() {
      nothingListed.value = false
      lastFailed.value = false
    },
  }
}
