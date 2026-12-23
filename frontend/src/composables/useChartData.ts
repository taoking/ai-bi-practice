// Live chart data fetching with debounce and AbortController cancellation (PRD US-49, 架构 §3.4).
// Watches a spec draft: when `enabled` is true and the query-relevant part of the spec changes,
// waits `debounceMs` (default 500 ms), cancels any in-flight request, and fetches via
// `POST /api/charts/preview` (or a custom `fetcher`). Pure style changes (display-only
// `options`) keep the fetched result and update `fetchedSpec` immediately without re-querying.
import { computed, onScopeDispose, ref, shallowRef, watch, type ComputedRef } from 'vue'
import { previewChart } from '../api/endpoints/charts'
import { isAbortError, isApiError } from '../api/errors'
import type { ChartSpec, QueryResult } from '../api/types'
import type { ChartError } from '../components/chart/ChartContainer.vue'
import { queryOptionsOf } from '../spec/rules'

/** Default debounce delay before issuing a preview query (PRD US-49). */
export const PREVIEW_DEBOUNCE_MS = 500

export interface UseChartDataOptions {
  /** Custom query function (defaults to `POST /api/charts/preview`). */
  fetcher?: (spec: ChartSpec, signal: AbortSignal) => Promise<QueryResult>
  /** Debounce delay in ms before issuing a request. Defaults to 500 ms (US-49). */
  debounceMs?: number
}

export interface ChartDataState {
  /**
   * The spec `result` was fetched with. Always paired with `result` so ChartContainer never
   * renders a newly edited spec against an older result's columns.
   */
  fetchedSpec: ComputedRef<ChartSpec | null>
  result: ComputedRef<QueryResult | null>
  loading: ComputedRef<boolean>
  error: ComputedRef<ChartError | null>
  /** Cancels any pending timer or in-flight request. */
  cancel: () => void
  /** Forces an immediate fetch for the current spec (ignoring debounce). */
  refresh: () => void
}

/**
 * Key for the query-relevant part of a spec: everything except display-only `options`, which never
 * change the backend query result. Options that do (a pivot table's totals, US-53) stay in.
 */
export function queryKeyOf(spec: ChartSpec): string {
  const query = { ...(spec as Record<string, unknown>) }
  delete query.options
  const names = queryOptionsOf(spec.chartType)
  if (names.length > 0) {
    const options = (spec.options ?? {}) as Record<string, unknown>
    query.options = Object.fromEntries(names.map((name) => [name, options[name]]))
  }
  return JSON.stringify(query)
}

const defaultFetcher = (spec: ChartSpec, signal: AbortSignal): Promise<QueryResult> =>
  previewChart({ spec }, signal)

export function useChartData(
  spec: () => ChartSpec | null,
  enabled: () => boolean,
  options: UseChartDataOptions = {},
): ChartDataState {
  const fetcher = options.fetcher ?? defaultFetcher
  const debounceMs = options.debounceMs ?? PREVIEW_DEBOUNCE_MS

  const fetchedSpec = shallowRef<ChartSpec | null>(null)
  const result = shallowRef<QueryResult | null>(null)
  const loading = ref(false)
  const error = ref<ChartError | null>(null)

  let timer: ReturnType<typeof setTimeout> | null = null
  let controller: AbortController | null = null
  let lastFetchedKey: string | null = null
  let pendingKey: string | null = null
  let disposed = false

  function clearTimer(): void {
    if (timer !== null) {
      clearTimeout(timer)
      timer = null
    }
  }

  function abortCurrent(): void {
    if (controller) {
      const c = controller
      controller = null
      c.abort()
    }
  }

  function cancel(): void {
    clearTimer()
    abortCurrent()
    pendingKey = null
    loading.value = false
  }

  function reset(): void {
    cancel()
    lastFetchedKey = null
    fetchedSpec.value = null
    result.value = null
    error.value = null
  }

  async function runFetch(targetSpec: ChartSpec, key: string): Promise<void> {
    clearTimer()
    abortCurrent()
    const c = new AbortController()
    controller = c
    pendingKey = key
    loading.value = true
    error.value = null
    try {
      const data = await fetcher(targetSpec, c.signal)
      if (disposed || controller !== c) return
      controller = null
      pendingKey = null
      lastFetchedKey = key
      const current = spec()
      // Keep any style-only edits made while the request was in flight.
      fetchedSpec.value = current && queryKeyOf(current) === key ? current : targetSpec
      result.value = data
      loading.value = false
    } catch (e) {
      if (disposed || controller !== c) return
      controller = null
      pendingKey = null
      loading.value = false
      if (isAbortError(e)) return
      lastFetchedKey = null
      if (isApiError(e)) {
        if (e.code === 'UNAUTHENTICATED') return
        error.value = { message: e.message, requestId: e.requestId }
      } else {
        console.error('chart preview failed', e)
        error.value = { message: '图表加载失败' }
      }
    }
  }

  function schedule(targetSpec: ChartSpec, key: string): void {
    clearTimer()
    abortCurrent()
    loading.value = false
    pendingKey = key
    if (debounceMs <= 0) {
      void runFetch(targetSpec, key)
      return
    }
    timer = setTimeout(() => {
      timer = null
      if (disposed) return
      const latest = spec()
      if (!latest || !enabled()) return
      void runFetch(latest, queryKeyOf(latest))
    }, debounceMs)
  }

  function refresh(): void {
    if (disposed) return
    const current = spec()
    if (!current || !enabled()) return
    void runFetch(current, queryKeyOf(current))
  }

  watch(
    () => [spec(), enabled()] as const,
    ([currentSpec, canFetch]) => {
      if (!currentSpec || !canFetch) {
        reset()
        return
      }
      const key = queryKeyOf(currentSpec)
      if (pendingKey === key) return
      if (result.value !== null && error.value === null && lastFetchedKey === key && pendingKey === null) {
        fetchedSpec.value = currentSpec
        return
      }
      schedule(currentSpec, key)
    },
    { immediate: true },
  )

  onScopeDispose(() => {
    disposed = true
    cancel()
  })

  return {
    fetchedSpec: computed(() => fetchedSpec.value),
    result: computed(() => result.value),
    loading: computed(() => loading.value),
    error: computed(() => error.value),
    cancel,
    refresh,
  }
}
