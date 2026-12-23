// useChartData (#147, US-49): 500 ms debounce, AbortController cancellation, latest-result-only,
// disabled gate (missing channels), style-only updates without re-fetching, and error handling.
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { effectScope, ref, shallowRef } from 'vue'
import { ApiError } from '../../api/errors'
import type { BarChartSpec, ChartSpec, PivotChartSpec, QueryResult } from '../../api/types'
import { barRegionAmount, tableAggregate } from '../../test/fixtures/queryResults'
import { PREVIEW_DEBOUNCE_MS, queryKeyOf, useChartData } from '../useChartData'

const barA: BarChartSpec = {
  specVersion: 1,
  datasetId: 1,
  chartType: 'BAR',
  dimensions: [{ fieldId: 101 }],
  measures: [{ fieldId: 104, aggregation: 'SUM' }],
  options: { orientation: 'VERTICAL', showLegend: true },
}

const barB: BarChartSpec = {
  ...barA,
  measures: [{ fieldId: 105, aggregation: 'AVG' }],
}

interface Deferred<T> {
  promise: Promise<T>
  resolve: (value: T) => void
  reject: (err: unknown) => void
}

function deferred<T>(): Deferred<T> {
  let resolve!: (value: T) => void
  let reject!: (err: unknown) => void
  const promise = new Promise<T>((res, rej) => {
    resolve = res
    reject = rej
  })
  return { promise, resolve, reject }
}

async function flushMicrotasks(): Promise<void> {
  await Promise.resolve()
  await Promise.resolve()
}

beforeEach(() => {
  vi.useFakeTimers()
})

afterEach(() => {
  vi.useRealTimers()
  vi.restoreAllMocks()
})

describe('useChartData (US-49)', () => {
  it('debounces spec changes by 500 ms and fetches once for rapid edits', async () => {
    const fetcher = vi.fn().mockResolvedValue(barRegionAmount)
    const spec = shallowRef<ChartSpec | null>(barA)
    const scope = effectScope()
    const state = scope.run(() => useChartData(() => spec.value, () => true, { fetcher }))!

    expect(fetcher).not.toHaveBeenCalled()
    await vi.advanceTimersByTimeAsync(PREVIEW_DEBOUNCE_MS - 1)
    expect(fetcher).not.toHaveBeenCalled()

    // Another edit resets the 500 ms timer.
    spec.value = barB
    await flushMicrotasks()
    await vi.advanceTimersByTimeAsync(PREVIEW_DEBOUNCE_MS - 1)
    expect(fetcher).not.toHaveBeenCalled()

    await vi.advanceTimersByTimeAsync(1)
    expect(fetcher).toHaveBeenCalledTimes(1)
    expect(fetcher).toHaveBeenCalledWith(barB, expect.any(AbortSignal))
    expect(state.result.value).toEqual(barRegionAmount)
    expect(state.fetchedSpec.value).toEqual(barB)
    expect(state.loading.value).toBe(false)
    expect(state.error.value).toBeNull()

    scope.stop()
  })

  it('cancels the in-flight request when a newer spec arrives and only shows the latest result', async () => {
    const req1 = deferred<QueryResult>()
    const req2 = deferred<QueryResult>()
    const signals: AbortSignal[] = []
    const fetcher = vi
      .fn<(s: ChartSpec, signal: AbortSignal) => Promise<QueryResult>>()
      .mockImplementationOnce((_s, signal) => {
        signals.push(signal)
        return req1.promise
      })
      .mockImplementationOnce((_s, signal) => {
        signals.push(signal)
        return req2.promise
      })

    const spec = shallowRef<ChartSpec | null>(barA)
    const scope = effectScope()
    const state = scope.run(() => useChartData(() => spec.value, () => true, { fetcher }))!

    await vi.advanceTimersByTimeAsync(PREVIEW_DEBOUNCE_MS)
    expect(fetcher).toHaveBeenCalledTimes(1)
    expect(state.loading.value).toBe(true)
    expect(signals[0].aborted).toBe(false)

    // Edit spec while request 1 is still in flight.
    spec.value = barB
    await flushMicrotasks()
    expect(signals[0].aborted).toBe(true)

    await vi.advanceTimersByTimeAsync(PREVIEW_DEBOUNCE_MS)
    expect(fetcher).toHaveBeenCalledTimes(2)
    expect(signals[1].aborted).toBe(false)

    // Even if request 1 resolves late (ignoring abort), it is discarded.
    req1.resolve(barRegionAmount)
    await flushMicrotasks()
    expect(state.result.value).toBeNull()
    expect(state.loading.value).toBe(true)

    // Request 2 resolves: shown as the latest result.
    req2.resolve(tableAggregate)
    await flushMicrotasks()
    expect(state.result.value).toEqual(tableAggregate)
    expect(state.fetchedSpec.value).toEqual(barB)
    expect(state.loading.value).toBe(false)

    scope.stop()
  })

  it('does not fetch when disabled, and cancels pending or in-flight fetches when disabled', async () => {
    const req = deferred<QueryResult>()
    const signals: AbortSignal[] = []
    const fetcher = vi.fn((_s: ChartSpec, signal: AbortSignal) => {
      signals.push(signal)
      return req.promise
    })

    const spec = shallowRef<ChartSpec | null>(barA)
    const enabled = ref(false)
    const scope = effectScope()
    const state = scope.run(() => useChartData(() => spec.value, () => enabled.value, { fetcher }))!

    await vi.advanceTimersByTimeAsync(1000)
    expect(fetcher).not.toHaveBeenCalled()

    // Enable -> starts fetch after 500 ms.
    enabled.value = true
    await flushMicrotasks()
    await vi.advanceTimersByTimeAsync(PREVIEW_DEBOUNCE_MS)
    expect(fetcher).toHaveBeenCalledTimes(1)
    expect(signals[0].aborted).toBe(false)

    // Disable while in flight -> aborts and clears state.
    enabled.value = false
    await flushMicrotasks()
    expect(signals[0].aborted).toBe(true)
    expect(state.loading.value).toBe(false)
    expect(state.result.value).toBeNull()

    scope.stop()
  })

  it('updates fetchedSpec immediately without re-fetching when only style options change', async () => {
    const fetcher = vi.fn().mockResolvedValue(barRegionAmount)
    const spec = shallowRef<ChartSpec | null>(barA)
    const scope = effectScope()
    const state = scope.run(() => useChartData(() => spec.value, () => true, { fetcher }))!

    await vi.advanceTimersByTimeAsync(PREVIEW_DEBOUNCE_MS)
    expect(fetcher).toHaveBeenCalledTimes(1)

    const horizontal: BarChartSpec = { ...barA, options: { orientation: 'HORIZONTAL', showLegend: false } }
    spec.value = horizontal
    await flushMicrotasks()
    await vi.advanceTimersByTimeAsync(1000)

    expect(fetcher).toHaveBeenCalledTimes(1)
    expect(state.fetchedSpec.value).toEqual(horizontal)
    expect(state.result.value).toEqual(barRegionAmount)

    scope.stop()
  })

  it('re-fetches when an option that changes the query does: a pivot subtotal switch, not the page size (US-53)', async () => {
    const pivot: PivotChartSpec = { ...barA, chartType: 'PIVOT', options: { showSubtotals: true, pageSize: 20 } }
    const fetcher = vi.fn().mockResolvedValue(barRegionAmount)
    const spec = shallowRef<ChartSpec | null>(pivot)
    const scope = effectScope()
    const state = scope.run(() => useChartData(() => spec.value, () => true, { fetcher }))!
    await vi.advanceTimersByTimeAsync(PREVIEW_DEBOUNCE_MS)
    expect(fetcher).toHaveBeenCalledTimes(1)

    const paged: PivotChartSpec = { ...pivot, options: { showSubtotals: true, pageSize: 50 } }
    spec.value = paged
    await vi.advanceTimersByTimeAsync(1000)
    expect(fetcher).toHaveBeenCalledTimes(1)
    expect(state.fetchedSpec.value).toEqual(paged)

    const noSubtotals: PivotChartSpec = { ...pivot, options: { showSubtotals: false, pageSize: 50 } }
    spec.value = noSubtotals
    await vi.advanceTimersByTimeAsync(PREVIEW_DEBOUNCE_MS)
    expect(fetcher).toHaveBeenCalledTimes(2)
    expect(fetcher.mock.calls[1][0]).toEqual(noSubtotals)

    scope.stop()
  })

  it.each(['showRowTotals', 'showColumnTotals', 'showGrandTotal', 'showSubtotals'] as const)(
    '%s of a pivot table is part of the query key',
    (option) => {
      const withOption = (value: boolean): PivotChartSpec => ({ ...barA, chartType: 'PIVOT', options: { [option]: value } })
      expect(queryKeyOf(withOption(false))).not.toBe(queryKeyOf(withOption(true)))
    },
  )

  it('keeps style edits made while a fetch is in flight', async () => {
    const req = deferred<QueryResult>()
    const fetcher = vi.fn().mockReturnValue(req.promise)
    const spec = shallowRef<ChartSpec | null>(barA)
    const scope = effectScope()
    const state = scope.run(() => useChartData(() => spec.value, () => true, { fetcher }))!

    await vi.advanceTimersByTimeAsync(PREVIEW_DEBOUNCE_MS)
    expect(fetcher).toHaveBeenCalledTimes(1)

    const styled: BarChartSpec = { ...barA, options: { orientation: 'HORIZONTAL' } }
    spec.value = styled
    await flushMicrotasks()

    req.resolve(barRegionAmount)
    await flushMicrotasks()
    expect(fetcher).toHaveBeenCalledTimes(1)
    expect(state.fetchedSpec.value).toEqual(styled)

    scope.stop()
  })

  it('exposes ApiError message and requestId, ignores AbortError and UNAUTHENTICATED without getting stuck loading', async () => {
    const err = new ApiError(504, {
      code: 'QUERY_TIMEOUT',
      message: '查询超时（30 秒），请缩小范围',
      requestId: 'req-504',
    })
    const abortErr = new DOMException('aborted', 'AbortError')
    const unauthErr = new ApiError(401, {
      code: 'UNAUTHENTICATED',
      message: '未登录',
      requestId: 'req-401',
    })
    const fetcher = vi
      .fn()
      .mockRejectedValueOnce(err)
      .mockRejectedValueOnce(abortErr)
      .mockRejectedValueOnce(unauthErr)
      .mockResolvedValueOnce(barRegionAmount)

    const spec = shallowRef<ChartSpec | null>(barA)
    const scope = effectScope()
    const state = scope.run(() => useChartData(() => spec.value, () => true, { fetcher }))!

    await vi.advanceTimersByTimeAsync(PREVIEW_DEBOUNCE_MS)
    expect(state.error.value).toEqual({ message: '查询超时（30 秒），请缩小范围', requestId: 'req-504' })
    expect(state.loading.value).toBe(false)

    // Current request rejects with AbortError -> ignored (no error), loading cleared so it does not get stuck.
    spec.value = barB
    await flushMicrotasks()
    await vi.advanceTimersByTimeAsync(PREVIEW_DEBOUNCE_MS)
    expect(state.error.value).toBeNull()
    expect(state.loading.value).toBe(false)

    // Current request rejects with UNAUTHENTICATED -> ignored (no error), loading cleared.
    spec.value = { ...barB, limit: 50 }
    await flushMicrotasks()
    await vi.advanceTimersByTimeAsync(PREVIEW_DEBOUNCE_MS)
    expect(state.error.value).toBeNull()
    expect(state.loading.value).toBe(false)

    // Subsequent valid edit fetches again and succeeds.
    spec.value = { ...barB, limit: 100 }
    await flushMicrotasks()
    await vi.advanceTimersByTimeAsync(PREVIEW_DEBOUNCE_MS)
    expect(state.error.value).toBeNull()
    expect(state.result.value).toEqual(barRegionAmount)
    expect(state.loading.value).toBe(false)

    scope.stop()
  })

  it('aborts an in-flight request when the scope is disposed', async () => {
    const signals: AbortSignal[] = []
    const fetcher = vi.fn((_s: ChartSpec, signal: AbortSignal) => {
      signals.push(signal)
      return new Promise<QueryResult>(() => undefined)
    })

    const spec = shallowRef<ChartSpec | null>(barA)
    const scope = effectScope()
    scope.run(() => useChartData(() => spec.value, () => true, { fetcher }))

    await vi.advanceTimersByTimeAsync(PREVIEW_DEBOUNCE_MS)
    expect(signals).toHaveLength(1)
    expect(signals[0].aborted).toBe(false)

    scope.stop()
    expect(signals[0].aborted).toBe(true)
  })
})
