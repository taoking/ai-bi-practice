import { describe, expect, it, vi } from 'vitest'
import { fetchAllPages } from '../fetchAllPages'

const row = (id: number) => ({ id })
const range = (from: number, to: number) => Array.from({ length: to - from + 1 }, (_, i) => row(from + i))
const page = (items: { id: number }[], total: number) => ({ items, page: 1, size: 100, total })

describe('fetchAllPages', () => {
  it('reads every page with the largest size', async () => {
    const fetch = vi
      .fn()
      .mockResolvedValueOnce(page(range(1, 100), 230))
      .mockResolvedValueOnce(page(range(101, 200), 230))
      .mockResolvedValueOnce(page(range(201, 230), 230))
    const result = await fetchAllPages(fetch)
    expect(fetch.mock.calls.map(([p]) => p)).toEqual([
      { page: 1, size: 100 },
      { page: 2, size: 100 },
      { page: 3, size: 100 },
    ])
    expect(result.items).toHaveLength(230)
    expect(result.complete).toBe(true)
  })

  it('asks once when one page is enough, also when it is exactly full or empty', async () => {
    for (const items of [[], range(1, 100)]) {
      const fetch = vi.fn().mockResolvedValue(page(items, items.length))
      expect(await fetchAllPages(fetch)).toEqual({ items, complete: true })
      expect(fetch).toHaveBeenCalledTimes(1)
    }
  })

  it('is not complete when a row was deleted meanwhile: 101 moved to page 1 and was missed', async () => {
    const fetch = vi
      .fn()
      .mockResolvedValueOnce(page(range(1, 100), 150))
      .mockResolvedValueOnce(page(range(102, 150), 149))
    const result = await fetchAllPages(fetch)
    expect(result.items).toHaveLength(149)
    expect(result.complete).toBe(false)
  })

  it('is not complete, and has no duplicates, when a row shows up twice', async () => {
    const fetch = vi
      .fn()
      .mockResolvedValueOnce(page(range(1, 100), 150))
      .mockResolvedValueOnce(page(range(100, 149), 150))
    const result = await fetchAllPages(fetch)
    expect(result.items).toHaveLength(149)
    expect(result.complete).toBe(false)
  })

  it('rejects when a later page fails', async () => {
    const fetch = vi.fn().mockResolvedValueOnce(page(range(1, 100), 150)).mockRejectedValueOnce(new Error('x'))
    await expect(fetchAllPages(fetch)).rejects.toThrow('x')
  })
})
