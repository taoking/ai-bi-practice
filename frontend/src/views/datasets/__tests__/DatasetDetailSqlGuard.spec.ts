// Route-leave unsaved guard for SQL edits on DatasetDetailView (PRD US-34) with a real Vue Router.
import { afterEach, beforeAll, beforeEach, describe, expect, it, vi } from 'vitest'
import { flushPromises, mount, type VueWrapper } from '@vue/test-utils'
import { createPinia, setActivePinia } from 'pinia'
import { createMemoryHistory, createRouter, RouterView, type Router } from 'vue-router'
import { useAuthStore } from '../../../stores/auth'
import { sqlOrdersDataset } from '../../../test/fixtures/datasets'
import { sampleTables } from '../../../test/fixtures/metadata'
import { currentUsers } from '../../../test/fixtures/users'
import DatasetDetailView from '../DatasetDetailView.vue'

// CodeMirror 6 measures text ranges during layout; jsdom omits Range client rect APIs.
beforeAll(() => {
  const emptyRect = () =>
    ({ top: 0, left: 0, right: 0, bottom: 0, width: 0, height: 0, x: 0, y: 0, toJSON: () => ({}) }) as DOMRect
  if (typeof Range !== 'undefined') {
    if (!Range.prototype.getBoundingClientRect) Range.prototype.getBoundingClientRect = emptyRect
    if (!Range.prototype.getClientRects) {
      Range.prototype.getClientRects = () =>
        ({ length: 0, item: () => null, [Symbol.iterator]: [][Symbol.iterator] }) as unknown as DOMRectList
    }
  }
})

const api = vi.hoisted(() => ({
  getDataset: vi.fn(),
  updateDataset: vi.fn(),
  deleteDataset: vi.fn(),
  previewDataset: vi.fn(),
  dryRunSqlDataset: vi.fn(),
  updateSqlDatasetSql: vi.fn(),
  listSourceTables: vi.fn(),
  listSourceColumns: vi.fn(),
}))
vi.mock('../../../api/endpoints/datasets', () => ({
  getDataset: api.getDataset,
  updateDataset: api.updateDataset,
  deleteDataset: api.deleteDataset,
  previewDataset: api.previewDataset,
  dryRunSqlDataset: api.dryRunSqlDataset,
  updateSqlDatasetSql: api.updateSqlDatasetSql,
}))
vi.mock('../../../api/endpoints/datasources', () => ({
  listSourceTables: api.listSourceTables,
  listSourceColumns: api.listSourceColumns,
}))

const ui = vi.hoisted(() => ({
  confirm: vi.fn(),
  success: vi.fn(),
}))
vi.mock('element-plus', async (importOriginal) => ({
  ...(await importOriginal<typeof import('element-plus')>()),
  ElMessageBox: { confirm: ui.confirm },
  ElMessage: { success: ui.success },
}))

const EmptyView = { render: () => null }

let activeWrapper: VueWrapper | null = null

async function mountWithRouter(): Promise<{ wrapper: VueWrapper; router: Router }> {
  const pinia = createPinia()
  setActivePinia(pinia)
  const auth = useAuthStore()
  auth.user = { ...currentUsers.ADMIN }
  auth.loaded = true

  const router = createRouter({
    history: createMemoryHistory(),
    routes: [
      { path: '/datasets', component: EmptyView },
      {
        path: '/datasets/:id',
        component: DatasetDetailView,
        props: (r) => ({ datasetId: Number(r.params.id) }),
      },
    ],
  })
  await router.push(`/datasets/${sqlOrdersDataset.id}`)
  await router.isReady()

  const wrapper = mount(RouterView, {
    global: { plugins: [pinia, router] },
    attachTo: document.body,
  })
  activeWrapper = wrapper
  await flushPromises()
  return { wrapper, router }
}

beforeEach(() => {
  for (const fn of [...Object.values(api), ...Object.values(ui)]) fn.mockReset()
  api.getDataset.mockResolvedValue(sqlOrdersDataset)
  api.listSourceTables.mockResolvedValue(sampleTables)
  document.body.innerHTML = ''
})

afterEach(() => {
  activeWrapper?.unmount()
  activeWrapper = null
})

describe('DatasetDetailView: SQL unsaved route-leave guard (US-34)', () => {
  it('blocks leaving when SQL has unsaved edits; cancel stays, confirm leaves', async () => {
    const { wrapper, router } = await mountWithRouter()
    await wrapper.get('#tab-sql').trigger('click')
    await flushPromises()

    wrapper.getComponent({ name: 'SqlWorkbench' }).vm.$emit('update:modelValue', 'SELECT region FROM sample.orders')
    await flushPromises()

    ui.confirm.mockRejectedValueOnce('cancel')
    await router.push('/datasets')
    await flushPromises()
    expect(ui.confirm).toHaveBeenCalledWith(
      expect.stringContaining('有未保存的修改'),
      expect.any(String),
      expect.any(Object),
    )
    expect(router.currentRoute.value.fullPath).toBe(`/datasets/${sqlOrdersDataset.id}`)

    ui.confirm.mockResolvedValueOnce('confirm')
    await router.push('/datasets')
    await flushPromises()
    expect(router.currentRoute.value.fullPath).toBe('/datasets')
  })

  it('deleting a dataset with unsaved SQL edits redirects to list without triggering leave guard', async () => {
    api.deleteDataset.mockResolvedValue(undefined)
    const { wrapper, router } = await mountWithRouter()
    await wrapper.get('#tab-sql').trigger('click')
    await flushPromises()

    wrapper.getComponent({ name: 'SqlWorkbench' }).vm.$emit('update:modelValue', 'SELECT region FROM sample.orders')
    await flushPromises()

    // Only the delete confirmation prompt should appear, not the unsaved-leave prompt.
    ui.confirm.mockResolvedValueOnce('confirm')
    await wrapper.get('[data-test="delete"]').trigger('click')
    await flushPromises()

    expect(ui.confirm).toHaveBeenCalledTimes(1)
    expect(ui.confirm.mock.calls[0][0]).toContain('确定删除数据集')
    expect(router.currentRoute.value.fullPath).toBe('/datasets')
  })
})
