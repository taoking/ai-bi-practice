// State of one list page (US-70, PRD §2.6): page, size, sort, debounced search, and the
// current page of items. Pair it with components/common/ResourceList.vue.
import { onScopeDispose, ref, shallowRef, watch, type Ref, type ShallowRef } from 'vue'
import type { ListParams, Page } from '../api/types'
import { handleApiError } from '../utils/handleError'

/** US-70: the search box waits this long after the last keystroke. */
export const SEARCH_DEBOUNCE_MS = 300
export const DEFAULT_PAGE_SIZE = 20
export const PAGE_SIZES = [10, 20, 50, 100] as const
/** Same limit as the `q` parameter (openapi.yaml `Q`). */
export const SEARCH_MAX_LENGTH = 64

export type SortOrder = 'asc' | 'desc'

export interface ListSort {
  field: string
  order: SortOrder
}

export interface UseListOptions<T> {
  /** One list call, e.g. `(params, signal) => listUsers(params, signal)`. */
  fetch: (params: ListParams, signal: AbortSignal) => Promise<Page<T>>
  pageSize?: number
  /** Leave out for the backend default (`updatedAt,desc`). */
  sort?: ListSort
  /** Load as soon as the composable is created (default true). */
  immediate?: boolean
}

export interface UseList<T> {
  items: ShallowRef<T[]>
  total: Ref<number>
  page: Ref<number>
  size: Ref<number>
  sort: Ref<ListSort | undefined>
  /** Bound to the search box; applied after SEARCH_DEBOUNCE_MS. */
  search: Ref<string>
  /**
   * The search term the shown items were filtered by ('' = none). Like page, size and sort,
   * it goes back to the last successful request's value when a request fails.
   */
  appliedSearch: Ref<string>
  loading: Ref<boolean>
  /** True once the first request has answered. */
  loaded: Ref<boolean>
  load(): Promise<void>
  /** Same page, sort and search again (after a create, edit or delete). */
  reload(): Promise<void>
  setPage(page: number): void
  /** Back to page 1 with the new size. */
  setSize(size: number): void
  /** Back to page 1; `undefined` = backend default. */
  setSort(sort: ListSort | undefined): void
  /** Empties the box and lists everything at once (no debounce). */
  clearSearch(): void
}

export function toSortParam(sort: ListSort | undefined): string | undefined {
  return sort ? `${sort.field},${sort.order}` : undefined
}

/**
 * Trimmed and cut to SEARCH_MAX_LENGTH code points, so an emoji is never split into half a
 * surrogate pair (encodeURIComponent would throw on it); the backend counts code points too.
 */
export function normalizeSearch(value: string): string {
  const trimmed = value.trim()
  const chars = Array.from(trimmed)
  return chars.length > SEARCH_MAX_LENGTH ? chars.slice(0, SEARCH_MAX_LENGTH).join('') : trimmed
}

export function useList<T>(options: UseListOptions<T>): UseList<T> {
  const items = shallowRef<T[]>([])
  const total = ref(0)
  const page = ref(1)
  const size = ref(options.pageSize ?? DEFAULT_PAGE_SIZE)
  const sort = ref<ListSort | undefined>(options.sort)
  const search = ref('')
  const appliedSearch = ref('')
  const loading = ref(false)
  const loaded = ref(false)

  let controller: AbortController | null = null
  /** What the shown items were loaded with; restored when a request fails (PR #61 review). */
  let shown = { page: page.value, size: size.value, sort: sort.value, search: appliedSearch.value }
  let timer: ReturnType<typeof setTimeout> | undefined

  function cancelPendingSearch(): void {
    if (timer !== undefined) clearTimeout(timer)
    timer = undefined
  }

  /** Takes over what is in the box; true when it differs from the applied term. */
  function applySearch(): boolean {
    const q = normalizeSearch(search.value)
    if (q === appliedSearch.value) return false
    appliedSearch.value = q
    return true
  }

  async function load(): Promise<void> {
    controller?.abort()
    const current = new AbortController()
    controller = current
    loading.value = true
    try {
      const params: ListParams = { page: page.value, size: size.value }
      const sortParam = toSortParam(sort.value)
      if (sortParam) params.sort = sortParam
      if (appliedSearch.value) params.q = appliedSearch.value
      const result = await options.fetch(params, current.signal)
      if (current.signal.aborted) return
      // Past the last page (e.g. its last item was just deleted): go to the new last page.
      if (result.items.length === 0 && result.total > 0 && page.value > 1) {
        page.value = Math.max(1, Math.ceil(result.total / size.value))
        return await load()
      }
      items.value = result.items
      total.value = result.total
      loaded.value = true
      shown = { page: page.value, size: size.value, sort: sort.value, search: appliedSearch.value }
    } catch (e) {
      if (current.signal.aborted) return
      // The old items stay, so the pager, sort arrow and empty-state text must match them.
      page.value = shown.page
      size.value = shown.size
      sort.value = shown.sort
      appliedSearch.value = shown.search
      handleApiError(e)
    } finally {
      if (controller === current) {
        controller = null
        loading.value = false
      }
    }
  }

  // Typing restarts the timer; when it fires, a changed term starts again from page 1.
  watch(search, () => {
    cancelPendingSearch()
    timer = setTimeout(() => {
      timer = undefined
      if (!applySearch()) return
      page.value = 1
      void load()
    }, SEARCH_DEBOUNCE_MS)
  })

  // Paging and sorting keep the search term (US-70). A term still waiting for its debounce
  // is taken over now, so the request matches what the box shows.
  function setPage(next: number): void {
    cancelPendingSearch()
    if (applySearch()) next = 1
    page.value = next
    void load()
  }

  function setSize(next: number): void {
    cancelPendingSearch()
    applySearch()
    size.value = next
    page.value = 1
    void load()
  }

  function setSort(next: ListSort | undefined): void {
    cancelPendingSearch()
    applySearch()
    sort.value = next
    page.value = 1
    void load()
  }

  function clearSearch(): void {
    search.value = ''
    cancelPendingSearch()
    if (!applySearch()) return
    page.value = 1
    void load()
  }

  onScopeDispose(() => {
    cancelPendingSearch()
    controller?.abort()
  })

  if (options.immediate ?? true) void load()

  return {
    items,
    total,
    page,
    size,
    sort,
    search,
    appliedSearch,
    loading,
    loaded,
    load,
    reload: load,
    setPage,
    setSize,
    setSort,
    clearSearch,
  }
}
