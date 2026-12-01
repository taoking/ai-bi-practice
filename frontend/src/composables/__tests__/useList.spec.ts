import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { effectScope, nextTick, type EffectScope } from 'vue'
import { ApiError } from '../../api/errors'
import type { ListParams, Page } from '../../api/types'
import { SEARCH_DEBOUNCE_MS, SEARCH_MAX_LENGTH, normalizeSearch, useList, type UseList, type UseListOptions } from '../useList'

const { handleApiError } = vi.hoisted(() => ({ handleApiError: vi.fn() }))
vi.mock('../../utils/handleError', () => ({ handleApiError }))

interface Row {
  id: number
}

const fetch = vi.fn<(params: ListParams, signal: AbortSignal) => Promise<Page<Row>>>()

function page(params: ListParams, total = 45): Page<Row> {
  const start = (params.page - 1) * params.size
  const items = Array.from({ length: Math.max(0, Math.min(params.size, total - start)) }, (_, i) => ({ id: start + i + 1 }))
  return { items, page: params.page, size: params.size, total }
}

let scope: EffectScope

function setup(options: Partial<UseListOptions<Row>> = {}): UseList<Row> {
  scope = effectScope()
  const list = scope.run(() => useList<Row>({ fetch, ...options }))
  if (!list) throw new Error('no list')
  return list
}

/** Let the search watcher run, then the debounce. */
async function type(list: UseList<Row>, text: string): Promise<void> {
  list.search.value = text
  await nextTick()
}

async function settle(): Promise<void> {
  await vi.runAllTimersAsync()
}

function lastParams(): ListParams {
  return fetch.mock.calls.at(-1)?.[0] as ListParams
}

beforeEach(() => {
  vi.useFakeTimers()
  fetch.mockReset()
  fetch.mockImplementation(async (params) => page(params))
  handleApiError.mockReset()
})

afterEach(() => {
  scope.stop()
  vi.useRealTimers()
})

describe('useList (US-70, PRD §2.6)', () => {
  it('loads page 1 with the default size and no sort or search', async () => {
    const list = setup()
    await settle()

    expect(fetch).toHaveBeenCalledOnce()
    expect(lastParams()).toEqual({ page: 1, size: 20 })
    expect(list.items.value).toHaveLength(20)
    expect(list.total.value).toBe(45)
    expect(list.loaded.value).toBe(true)
    expect(list.loading.value).toBe(false)
  })

  it('does not load on creation when immediate is false', async () => {
    setup({ immediate: false })
    await settle()
    expect(fetch).not.toHaveBeenCalled()
  })

  it('debounces search by 300 ms and sends only the last term, trimmed, from page 1', async () => {
    const list = setup()
    await settle()
    list.setPage(2)
    await settle()
    fetch.mockClear()

    await type(list, 'a')
    await vi.advanceTimersByTimeAsync(SEARCH_DEBOUNCE_MS - 1)
    await type(list, ' ad ')
    await vi.advanceTimersByTimeAsync(SEARCH_DEBOUNCE_MS - 1)
    expect(fetch).not.toHaveBeenCalled()

    await vi.advanceTimersByTimeAsync(1)
    expect(fetch).toHaveBeenCalledOnce()
    expect(lastParams()).toEqual({ page: 1, size: 20, q: 'ad' })
    expect(list.appliedSearch.value).toBe('ad')
  })

  it('does not reload when the term only changed by surrounding spaces', async () => {
    const list = setup()
    await type(list, 'ad')
    await settle()
    fetch.mockClear()

    await type(list, 'ad  ')
    await settle()
    expect(fetch).not.toHaveBeenCalled()
  })

  it('keeps the search term when changing page, size and sort', async () => {
    const list = setup()
    await type(list, 'ad')
    await settle()

    list.setPage(2)
    await settle()
    expect(lastParams()).toEqual({ page: 2, size: 20, q: 'ad' })

    list.setSort({ field: 'username', order: 'asc' })
    await settle()
    expect(lastParams()).toEqual({ page: 1, size: 20, sort: 'username,asc', q: 'ad' })

    list.setPage(3)
    list.setSize(50)
    await settle()
    expect(lastParams()).toEqual({ page: 1, size: 50, sort: 'username,asc', q: 'ad' })

    list.setSort(undefined)
    await settle()
    expect(lastParams()).toEqual({ page: 1, size: 50, q: 'ad' })
  })

  it('a term still waiting for its debounce is applied by a page change, without a second request', async () => {
    const list = setup()
    await settle()
    fetch.mockClear()

    await type(list, 'ed')
    list.setPage(2)
    await settle()

    expect(fetch).toHaveBeenCalledOnce()
    // A new term means new results: back to page 1.
    expect(lastParams()).toEqual({ page: 1, size: 20, q: 'ed' })
  })

  it('clearSearch lists everything at once', async () => {
    const list = setup()
    await type(list, 'zz')
    await settle()
    fetch.mockClear()

    list.clearSearch()
    expect(fetch).toHaveBeenCalledOnce()
    expect(lastParams()).toEqual({ page: 1, size: 20 })
    expect(list.search.value).toBe('')
    await settle()
    expect(fetch).toHaveBeenCalledOnce()
  })

  it('cuts the term to 64 characters (contract limit)', async () => {
    const list = setup()
    await type(list, 'x'.repeat(70))
    await settle()
    expect(lastParams().q).toHaveLength(64)
  })

  it('aborts the previous request and ignores its late answer', async () => {
    let resolveFirst: (p: Page<Row>) => void = () => undefined
    fetch.mockImplementationOnce(() => new Promise((r) => (resolveFirst = r)))
    const list = setup()
    const firstSignal = fetch.mock.calls[0][1]

    list.setPage(2)
    await settle()
    expect(firstSignal.aborted).toBe(true)
    expect(list.page.value).toBe(2)
    expect(list.items.value[0]).toEqual({ id: 21 })

    resolveFirst({ items: [{ id: 999 }], page: 1, size: 20, total: 1 })
    await settle()
    expect(list.items.value[0]).toEqual({ id: 21 })
    expect(list.total.value).toBe(45)
  })

  it('reload keeps page, sort and search', async () => {
    const list = setup({ sort: { field: 'createdAt', order: 'desc' } })
    await type(list, 'ad')
    await settle()
    list.setPage(2)
    await settle()
    fetch.mockClear()

    await list.reload()
    expect(lastParams()).toEqual({ page: 2, size: 20, sort: 'createdAt,desc', q: 'ad' })
  })

  it('steps back to the last page when the current one became empty (e.g. after a delete)', async () => {
    const list = setup()
    await settle()
    list.setPage(3)
    await settle()
    expect(list.items.value).toHaveLength(5)

    fetch.mockImplementation(async (params) => page(params, 40))
    await list.reload()

    expect(list.page.value).toBe(2)
    expect(list.items.value).toHaveLength(20)
    expect(list.total.value).toBe(40)
  })

  it('shows errors the US-71 way and keeps the old items', async () => {
    const list = setup()
    await settle()
    const err = new ApiError(500, { code: 'INTERNAL_ERROR', message: 'boom' })
    fetch.mockRejectedValueOnce(err)

    list.setPage(2)
    await settle()

    expect(handleApiError).toHaveBeenCalledWith(err)
    expect(list.items.value[0]).toEqual({ id: 1 })
    expect(list.loading.value).toBe(false)
    // PR #61 review: the pager must not say "page 2" over page 1's items.
    expect(list.page.value).toBe(1)
  })

  it('puts size, sort and search back to the shown items when a request fails', async () => {
    const list = setup()
    await settle()
    list.setPage(3)
    await settle()
    const err = new ApiError(500, { code: 'INTERNAL_ERROR', message: 'boom' })

    fetch.mockRejectedValueOnce(err)
    list.setSize(50)
    await settle()
    expect(list.size.value).toBe(20)
    expect(list.page.value).toBe(3)

    fetch.mockRejectedValueOnce(err)
    list.setSort({ field: 'name', order: 'asc' })
    await settle()
    expect(list.sort.value).toBeUndefined()
    expect(list.page.value).toBe(3)

    fetch.mockRejectedValueOnce(err)
    await type(list, 'abc')
    await settle()
    expect(list.appliedSearch.value).toBe('')
    expect(list.page.value).toBe(3)

    // The box still says "abc", so the next page change applies it from page 1.
    list.setPage(2)
    await settle()
    expect(lastParams()).toEqual({ page: 1, size: 20, q: 'abc' })
    expect(list.appliedSearch.value).toBe('abc')
  })

  it('keeps the new state once a request succeeds', async () => {
    const list = setup()
    await settle()
    list.setSort({ field: 'name', order: 'desc' })
    await settle()
    fetch.mockRejectedValueOnce(new ApiError(500, { code: 'INTERNAL_ERROR', message: 'boom' }))
    list.setPage(2)
    await settle()
    expect(list.sort.value).toEqual({ field: 'name', order: 'desc' })
    expect(list.page.value).toBe(1)
  })

  it('aborts the request and stops the timer when the component goes away', async () => {
    fetch.mockImplementationOnce(() => new Promise(() => undefined))
    const list = setup()
    const signal = fetch.mock.calls[0][1]
    await type(list, 'ad')
    scope.stop()
    await settle()

    expect(signal.aborted).toBe(true)
    expect(fetch).toHaveBeenCalledOnce()
    expect(handleApiError).not.toHaveBeenCalled()
  })
})

describe('normalizeSearch', () => {
  it('trims and keeps short terms as they are', () => {
    expect(normalizeSearch('  订单 ')).toBe('订单')
  })

  // PR #61 review: cutting by UTF-16 units could leave half an emoji, and encodeURIComponent throws.
  it('cuts by code points, never inside an emoji', () => {
    const term = 'a'.repeat(SEARCH_MAX_LENGTH - 1) + '😀😀'
    const cut = normalizeSearch(term)
    expect(Array.from(cut)).toHaveLength(SEARCH_MAX_LENGTH)
    expect(cut.endsWith('😀')).toBe(true)
    expect(() => encodeURIComponent(cut)).not.toThrow()
  })

  it('counts an emoji as one character, like the backend', () => {
    const term = '😀'.repeat(SEARCH_MAX_LENGTH)
    expect(normalizeSearch(term)).toBe(term)
  })
})
