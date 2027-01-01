// State of a parameter bar, shared by the report view page and the designer preview (PRD US-97, 架构 §3.7).
import { computed, ref, shallowRef, type ComputedRef } from 'vue'
import type { ReportParameterSummary, ReportParameterValues } from '../api/types'
import { calendarDay, isKnownTimeZone } from '../utils/serverTimeZone'
import {
  checkParameterValue,
  effectiveValue,
  isEmptyParameterValue,
  toRequestValue,
  type ReportParameterValue,
} from './parameterValues'

const REQUIRED_MESSAGE = '请填写必填参数'

/** `timeZone` is the server's, for relative defaults (架构 §2.8.6). */
export function useReportParameters(
  parameters: () => readonly ReportParameterSummary[],
  timeZone: () => string,
) {
  /** Only what the user changed; see parameterValues.ts. */
  const overrides = shallowRef<ReportParameterValues>({})
  const serverErrors = shallowRef<Readonly<Record<string, string>>>({})
  /** Missing required values are pointed out only after the user has tried to query. */
  const attempted = ref(false)
  /** Relative defaults are shown as of this moment; taken again at each query, like the backend does. */
  const now = shallowRef(new Date())
  const today = computed(() => calendarDay(timeZone(), now.value))

  /** Set when relative defaults may be shown a day off because the browser does not know the server's zone. */
  const timeZoneNote = computed<string | null>(() => {
    if (!parameters().some((p) => p.defaultValue?.mode === 'RELATIVE') || isKnownTimeZone(timeZone())) return null
    return `浏览器不认识服务器时区 ${timeZone()}，相对日期按 UTC 预填，查询和导出仍按服务器时区`
  })

  const values: ComputedRef<ReportParameterValues> = computed(() =>
    Object.fromEntries(parameters().map((p) => [p.id, effectiveValue(p, overrides.value, today.value)])),
  )

  /** Parameters that must be filled in before a query. */
  const missing = computed(() =>
    parameters().filter((p) => p.required && isEmptyParameterValue(values.value[p.id])),
  )

  /** Wrong formats. Defaults are left to the backend, which checked them when the report was saved. */
  const formatErrors = computed<Record<string, string>>(() => {
    const out: Record<string, string> = {}
    for (const p of parameters()) {
      if (!Object.hasOwn(overrides.value, p.id)) continue
      const err = checkParameterValue(p, overrides.value[p.id])
      if (err) out[p.id] = err
    }
    return out
  })

  const errors = computed<Record<string, string>>(() => {
    const out: Record<string, string> = { ...serverErrors.value }
    if (attempted.value) for (const p of missing.value) out[p.id] = REQUIRED_MESSAGE
    return { ...out, ...formatErrors.value }
  })

  const canQuery = computed(() => missing.value.length === 0 && Object.keys(formatErrors.value).length === 0)

  /** Changes whenever a query would send something else, to tell when a result no longer fits the bar. */
  const requestKey = computed(() =>
    JSON.stringify(parameters().map((p) => (Object.hasOwn(overrides.value, p.id) ? [p.id, overrides.value[p.id]] : [p.id]))),
  )

  function setValue(id: string, value: ReportParameterValue): void {
    overrides.value = { ...overrides.value, [id]: value }
    if (Object.hasOwn(serverErrors.value, id)) {
      const rest = { ...serverErrors.value }
      delete rest[id]
      serverErrors.value = rest
    }
  }

  /** Drops what the user entered for these parameters, or for all of them. */
  function restoreDefaults(ids?: readonly string[]): void {
    const kept = ids ? Object.entries(overrides.value).filter(([id]) => !ids.includes(id)) : []
    if (kept.length !== Object.keys(overrides.value).length) overrides.value = Object.fromEntries(kept)
    serverErrors.value = {}
    now.value = new Date()
  }

  function reset(): void {
    overrides.value = {}
    serverErrors.value = {}
    attempted.value = false
    now.value = new Date()
  }

  /** `parameters` for the request body: left out when nothing was changed. */
  function requestBody(): { parameters?: ReportParameterValues } {
    const known = parameters().filter((p) => Object.hasOwn(overrides.value, p.id))
    if (known.length === 0) return {}
    return { parameters: Object.fromEntries(known.map((p) => [p.id, toRequestValue(p, overrides.value[p.id])])) }
  }

  /** Shows what is missing. Returns whether the values can be sent. */
  function checkValues(): boolean {
    attempted.value = true
    now.value = new Date()
    return canQuery.value
  }

  /** Call before sending a query: as `checkValues`, and forgets old backend errors. */
  function prepareQuery(): boolean {
    if (!checkValues()) return false
    serverErrors.value = {}
    return true
  }

  function setServerErrors(next: Readonly<Record<string, string>>): void {
    serverErrors.value = next
  }

  const hasOverrides = computed(() => Object.keys(overrides.value).length > 0)

  return {
    values,
    timeZoneNote,
    errors,
    missing,
    canQuery,
    hasOverrides,
    requestKey,
    setValue,
    restoreDefaults,
    reset,
    requestBody,
    checkValues,
    prepareQuery,
    setServerErrors,
  }
}
