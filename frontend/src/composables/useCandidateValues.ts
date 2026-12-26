// Candidate values of one control, fetched on demand and searched remotely (PRD US-35, US-97).
// Only the answer to the latest request counts: a new request, `reset()` or unmounting aborts the one before.
import { onBeforeUnmount, ref, shallowRef } from 'vue'
import { isAbortError } from '../api/errors'
import type { FieldValues, ScalarValue } from '../api/types'
import type { ChartError } from '../components/chart/ChartContainer.vue'
import { describeCandidateError } from '../utils/candidateError'

const SEARCH_DEBOUNCE_MS = 250
/** Max length of `ValuesQ` in openapi.yaml. */
const MAX_VALUES_Q = 64

export type CandidateLoader = (q: string, signal: AbortSignal) => Promise<FieldValues>

/** @param loader read at each request; `undefined` = this control has no candidates */
export function useCandidateValues(loader: () => CandidateLoader | undefined) {
  const values = shallowRef<ScalarValue[]>([])
  const loading = ref(false)
  const truncated = ref(false)
  const error = ref<ChartError | null>(null)
  let loaded = false
  let lastQuery = ''
  let timer: ReturnType<typeof setTimeout> | undefined
  let controller: AbortController | null = null

  function cancel(): void {
    clearTimeout(timer)
    controller?.abort()
    controller = null
    loading.value = false
  }

  function reset(): void {
    cancel()
    values.value = []
    truncated.value = false
    error.value = null
    loaded = false
    lastQuery = ''
  }

  async function fetchValues(q: string): Promise<void> {
    cancel()
    const load = loader()
    if (!load) return
    const c = new AbortController()
    controller = c
    loading.value = true
    error.value = null
    try {
      const res = await load(q, c.signal)
      if (controller !== c) return
      values.value = [...new Set(res.values)]
      truncated.value = res.truncated
      loaded = true
      lastQuery = q
    } catch (e) {
      if (controller !== c || isAbortError(e)) return
      error.value = describeCandidateError(e)
    } finally {
      if (controller === c) {
        controller = null
        loading.value = false
      }
    }
  }

  /** For `@visible-change`: opening shows the whole list again after a search. */
  function onVisibleChange(visible: boolean): void {
    if (visible && (!loaded || lastQuery !== '')) void fetchValues('')
  }

  /** For `:remote-method`. */
  function search(raw: string): void {
    clearTimeout(timer)
    const q = raw.trim().slice(0, MAX_VALUES_Q)
    timer = setTimeout(() => void fetchValues(q), SEARCH_DEBOUNCE_MS)
  }

  onBeforeUnmount(cancel)

  return { values, loading, truncated, error, reset, onVisibleChange, search }
}
