// PRD US-72 / 架构 §3.3: global ReferencesDialog wired to ui.openReferences() and handleApiError.
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { flushPromises, mount, type VueWrapper } from '@vue/test-utils'
import { createPinia, setActivePinia } from 'pinia'
import { createMemoryHistory, createRouter, type Router } from 'vue-router'
import { ApiError } from '../../../api/errors'
import type { ResourceRef } from '../../../api/types'
import { useUiStore } from '../../../stores/ui'
import { handleApiError } from '../../../utils/handleError'
import ReferencesDialog from '../ReferencesDialog.vue'

// Avoid real toast timers after jsdom teardown (#260). Keep the dialog and error handler real.
const toast = vi.hoisted(() => ({ error: vi.fn() }))
vi.mock('element-plus', async (importOriginal) => ({
  ...(await importOriginal<typeof import('element-plus')>()),
  ElMessage: toast,
}))

let wrapper: VueWrapper | undefined
let router: Router

async function mountDialog(): Promise<void> {
  const pinia = createPinia()
  setActivePinia(pinia)
  router = createRouter({
    history: createMemoryHistory(),
    routes: [
      { path: '/', component: { template: '<div />' } },
      { path: '/datasources/:id', component: { template: '<div />' } },
      { path: '/datasets/:id', component: { template: '<div />' } },
      { path: '/charts/:id', component: { template: '<div />' } },
      { path: '/dashboards/:id', component: { template: '<div />' } },
    ],
  })
  await router.push('/')
  wrapper = mount(ReferencesDialog, {
    global: { plugins: [pinia, router] },
    attachTo: document.body,
  })
}

const dialogVisible = () => useUiStore().references !== null

beforeEach(() => {
  toast.error.mockClear()
  document.body.innerHTML = ''
})

afterEach(() => {
  wrapper?.unmount()
  wrapper = undefined
})

describe('ReferencesDialog (US-72)', () => {
  it('shows type tags, names, owner names, and total count; clicking navigates and closes', async () => {
    await mountDialog()
    const refs: ResourceRef[] = [
      { type: 'DATASOURCE', id: 1, name: '主库', ownerId: 1, ownerName: '管理员', accessible: true },
      { type: 'DATASET', id: 2, name: '订单明细', ownerId: 2, ownerName: '编辑者', accessible: true },
      { type: 'CHART', id: 3, name: '各区域销售额', ownerId: 2, ownerName: '编辑者', accessible: true },
      { type: 'DASHBOARD', id: 4, name: '经营总览', ownerId: 1, ownerName: '管理员', accessible: true },
    ]
    useUiStore().openReferences({
      title: '无法删除',
      summary: '「编辑者」名下还有 60 个资源，不能删除。',
      hint: '如果不想让他再登录，可以改为禁用该用户。',
      references: refs,
      total: 60,
    })
    await flushPromises()

    expect(dialogVisible()).toBe(true)
    expect(document.querySelector('[data-test="references-summary"]')?.textContent?.trim()).toBe(
      '「编辑者」名下还有 60 个资源，不能删除。',
    )
    expect(document.querySelector('[data-test="references-total"]')?.textContent?.trim()).toBe(
      '共 60 项引用，以下显示前 4 项：',
    )

    const types = [...document.querySelectorAll('[data-test="reference-type"]')].map((el) => el.textContent?.trim())
    expect(types).toEqual(['数据源', '数据集', '图表', '仪表盘'])

    const links = [...document.querySelectorAll<HTMLButtonElement>('[data-test="reference-link"]')]
    expect(links.map((el) => el.textContent?.trim())).toEqual(['主库', '订单明细', '各区域销售额', '经营总览'])

    links[2].click()
    await flushPromises()
    expect(dialogVisible()).toBe(false)
    expect(router.currentRoute.value.fullPath).toBe('/charts/3')
  })

  it('shows fallback notice when details.references is absent (FK fallback)', async () => {
    await mountDialog()
    useUiStore().openReferences({
      title: '无法删除',
      summary: '「订单」仍被图表或仪表盘筛选器引用，不能删除。',
      hint: '先删除引用它的图表或筛选器，再删除它。',
      references: [],
      total: 0,
    })
    await flushPromises()

    expect(document.querySelector('[data-test="references-list"]')).toBeNull()
    expect(document.querySelector('[data-test="references-fallback"]')?.textContent).toContain('暂未返回具体引用列表')
  })

  it('renders custom action button (e.g. "改为禁用") and runs it after closing', async () => {
    await mountDialog()
    const run = vi.fn()
    useUiStore().openReferences({
      title: '无法删除',
      summary: '「编辑者」名下还有 1 个资源，不能删除。',
      references: [{ type: 'CHART', id: 7, name: '销售额', ownerId: 2, ownerName: '编辑者', accessible: true }],
      total: 1,
      action: { label: '改为禁用', type: 'warning', run },
    })
    await flushPromises()

    const actionBtn = document.querySelector<HTMLButtonElement>('[data-test="references-action"]')
    expect(actionBtn?.textContent?.trim()).toBe('改为禁用')
    actionBtn?.click()
    await flushPromises()

    expect(dialogVisible()).toBe(false)
    expect(run).toHaveBeenCalledOnce()
  })

  it('opens automatically via handleApiError for DATASET_FIELD_IN_USE and lists affected fields', async () => {
    await mountDialog()
    handleApiError(
      new ApiError(422, {
        code: 'DATASET_FIELD_IN_USE',
        message: '字段仍被引用',
        details: {
          fields: [
            { fieldId: 101, columnName: 'region' },
            { fieldId: 104, columnName: 'amount' },
          ],
          references: [{ type: 'CHART', id: 7, name: '各区域销售额', ownerId: 2, ownerName: '编辑者', accessible: true }],
          total: 1,
        },
      }),
    )
    await flushPromises()

    expect(dialogVisible()).toBe(true)
    const fields = [...document.querySelectorAll('[data-test="affected-field"]')].map((el) => el.textContent?.trim())
    expect(fields).toEqual(['region', 'amount'])
    expect(document.querySelector('[data-test="references-total"]')?.textContent?.trim()).toBe('共 1 项引用：')

    document.querySelector<HTMLButtonElement>('[data-test="reference-link"]')?.click()
    await flushPromises()
    expect(router.currentRoute.value.fullPath).toBe('/charts/7')
  })

  it.each([
    ['CHART', '图表'], ['DASHBOARD', '仪表盘'], ['REPORT', '报表'],
  ] as const)('renders an inaccessible %s as plain text without navigation', async (type, label) => {
    await mountDialog()
    useUiStore().openReferences({
      title: '无法删除',
      summary: `「订单」被 1 个${label}引用，不能删除。`,
      references: [
        { type, id: 21, name: `（无权查看的${label}）`, ownerId: 9, ownerName: '其他编辑者', accessible: false },
      ],
      total: 1,
    })
    await flushPromises()

    expect(document.querySelector('[data-test="reference-link"]')).toBeNull()
    expect(document.querySelector('[data-test="reference-masked"]')?.textContent?.trim()).toBe(`（无权查看的${label}）`)
    expect(document.querySelector('[data-test="reference-type"]')?.textContent?.trim()).toBe(label)
    expect(document.querySelector('[data-test="reference-owner"]')?.textContent?.trim()).toBe('其他编辑者')
  })

  it.each([
    ['RESOURCE_IN_USE', 409, {}],
    ['DATASET_FIELD_IN_USE', 422, { fields: [{ fieldId: 5, columnName: 'amount' }] }],
  ] as const)('%s: an entry the user may not see has no link and does not show its ID, the others keep theirs', async (code, status, extra) => {
    await mountDialog()
    handleApiError(
      new ApiError(status, {
        code,
        message: 'x',
        details: {
          ...extra,
          references: [
            { type: 'CHART', id: 7, name: '销售额', ownerId: 2, ownerName: '编辑者', accessible: true },
            { type: 'REPORT', id: 987654, name: '（无权查看的报表）', ownerId: 876543, ownerName: '其他编辑者', accessible: false },
          ],
          total: 2,
        },
      } as ConstructorParameters<typeof ApiError>[1]),
    )
    await flushPromises()

    const items = [...document.querySelectorAll('[data-test="reference-item"]')]
    expect(items.map((li) => li.querySelectorAll('a, button, [role="link"], [tabindex]').length)).toEqual([1, 0])
    expect(items[1].textContent).toContain('（无权查看的报表）')
    expect(document.body.innerHTML).not.toMatch(/987654|876543/)
  })

  it('unregisters the handleApiError hook on unmount so errors fall back to toast', async () => {
    await mountDialog()
    wrapper?.unmount()
    wrapper = undefined

    handleApiError(new ApiError(409, { code: 'RESOURCE_IN_USE', message: '资源正在使用中', details: { total: 0 } }))
    await flushPromises()

    expect(useUiStore().references).toBeNull()
    expect(toast.error.mock.lastCall?.[0]).toMatchObject({ message: { props: { message: '资源正在使用中' } } })
  })
})
