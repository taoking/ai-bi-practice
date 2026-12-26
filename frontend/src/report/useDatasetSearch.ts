// Remote dataset picker of the designer panels (source panel, option source of a parameter):
// on-demand list, search, and what to say when nothing is listed (`usePickerState`).
import { onBeforeUnmount, ref, shallowRef } from 'vue'
import { listDatasets } from '../api/endpoints/datasets'
import { isAbortError } from '../api/errors'
import type { DatasetSummary } from '../api/types'
import { normalizeSearch } from '../composables/useList'
import { usePickerState } from '../composables/usePickerState'
import { handleApiError } from '../utils/handleError'

const DATASET_PAGE_SIZE = 100

export function useDatasetSearch() {
  const datasets = shallowRef<DatasetSummary[]>([])
  const datasetsLoading = ref(false)
  const datasetsLoaded = ref(false)
  const picker = usePickerState('数据集')
  let lastQuery = ''
  let searchController: AbortController | null = null

  onBeforeUnmount(() => {
    searchController?.abort()
    searchController = null
  })

  async function searchDatasets(q = ''): Promise<void> {
    searchController?.abort()
    const c = new AbortController()
    searchController = c
    datasetsLoading.value = true
    try {
      const query = normalizeSearch(q)
      const page = await listDatasets(
        { page: 1, size: DATASET_PAGE_SIZE, sort: 'name,asc', ...(query ? { q: query } : {}) },
        c.signal,
      )
      if (searchController !== c) return
      datasets.value = page.items
      datasetsLoaded.value = true
      lastQuery = query
      picker.succeeded(query, page.total)
    } catch (e) {
      if (searchController !== c || isAbortError(e)) return
      picker.failed()
      handleApiError(e)
    } finally {
      if (searchController === c) datasetsLoading.value = false
    }
  }

  /** Loads the whole list unless it is there already or under way. */
  function ensureDatasets(): void {
    if ((!datasetsLoaded.value || lastQuery !== '') && !datasetsLoading.value) void searchDatasets('')
  }

  /** The listed datasets, plus the current one when the list does not have it. */
  function datasetOptions(
    currentId: number | undefined,
    currentName: string | undefined,
  ): Array<{ id: number; name: string }> {
    const out = datasets.value.map((d) => ({ id: d.id, name: d.name }))
    if (currentId !== undefined && !out.some((d) => d.id === currentId)) {
      out.unshift({ id: currentId, name: currentName ?? `数据集 #${currentId}` })
    }
    return out
  }

  return {
    datasets,
    datasetsLoading,
    showGrantedOnly: picker.showGrantedOnly,
    noDataText: picker.noDataText,
    searchDatasets,
    ensureDatasets,
    datasetOptions,
  }
}
