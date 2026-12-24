// Reads every page of a list, for lists the contract only offers paged (e.g. all editors, all owners of the datasets
// of a datasource, US-95).
import type { Id, Page } from './types'

/** The largest `size` the contract allows. */
export const MAX_PAGE_SIZE = 100

export interface AllPages<T> {
  items: T[]
  /**
   * False when rows were added or deleted while reading: a row may have moved to a page already read and be missing
   * here. Callers must not present such a list as complete.
   */
  complete: boolean
}

/**
 * `fetch` must use a fixed sort. Rejects when any page fails, so a partial list is never mistaken for the whole one.
 */
export async function fetchAllPages<T extends { id: Id }>(
  fetch: (params: { page: number; size: number }) => Promise<Page<T>>,
): Promise<AllPages<T>> {
  const byId = new Map<Id, T>()
  let firstTotal: number | null = null
  let steady = true
  for (let page = 1; ; page++) {
    const result = await fetch({ page, size: MAX_PAGE_SIZE })
    firstTotal ??= result.total
    if (result.total !== firstTotal) steady = false
    for (const item of result.items) byId.set(item.id, item)
    if (result.items.length === 0 || page * MAX_PAGE_SIZE >= result.total) {
      return { items: [...byId.values()], complete: steady && byId.size === result.total }
    }
  }
}
