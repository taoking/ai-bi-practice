// PRD §2.7 / US-73: the conflict dialog, wired to handleApiError's VERSION_CONFLICT hook.
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { flushPromises, mount, type VueWrapper } from '@vue/test-utils'
import { createPinia, setActivePinia } from 'pinia'
import { defineComponent, h } from 'vue'
import { ApiError } from '../../../api/errors'
import { useConflictReload } from '../../../composables/useConflictReload'
import { useUiStore } from '../../../stores/ui'
import { handleApiError } from '../../../utils/handleError'
import ConflictDialog from '../ConflictDialog.vue'

// Avoid real toast timers after jsdom teardown (#260). Keep the dialog and error handler real.
const toast = vi.hoisted(() => ({ error: vi.fn() }))
vi.mock('element-plus', async (importOriginal) => ({
  ...(await importOriginal<typeof import('element-plus')>()),
  ElMessage: toast,
}))

const conflict = () =>
  new ApiError(409, { code: 'VERSION_CONFLICT', message: '版本冲突', details: { currentVersion: 5 } })

function button(testId: string): HTMLButtonElement {
  const el = document.querySelector<HTMLButtonElement>(`[data-test="${testId}"]`)
  if (!el) throw new Error(`no ${testId}`)
  return el
}

const dialogVisible = () => useUiStore().conflict !== null

let wrapper: VueWrapper | undefined

function mountDialog(): void {
  const pinia = createPinia()
  setActivePinia(pinia)
  wrapper = mount(ConflictDialog, { global: { plugins: [pinia] }, attachTo: document.body })
}

beforeEach(() => {
  toast.error.mockClear()
  document.body.innerHTML = ''
})

afterEach(() => {
  wrapper?.unmount()
  wrapper = undefined
})

describe('ConflictDialog', () => {
  it('opens on VERSION_CONFLICT with the PRD wording and both buttons', async () => {
    mountDialog()
    handleApiError(conflict())
    await flushPromises()

    expect(dialogVisible()).toBe(true)
    expect(document.body.textContent).toContain('该内容已被其他人修改')
    expect(button('conflict-reload').textContent?.trim()).toBe('重新加载（放弃我的修改）')
    expect(button('conflict-cancel').textContent?.trim()).toBe('取消（留在当前页）')
  })

  it('"取消" only closes: nothing is reloaded or overwritten', async () => {
    mountDialog()
    const reload = vi.fn()
    useUiStore().registerConflictReload(reload)
    handleApiError(conflict())
    await flushPromises()

    button('conflict-cancel').click()
    await flushPromises()

    expect(dialogVisible()).toBe(false)
    expect(reload).not.toHaveBeenCalled()
  })

  it('"重新加载" runs the innermost registered reload', async () => {
    mountDialog()
    const ui = useUiStore()
    const pageReload = vi.fn()
    const dialogReload = vi.fn()
    ui.registerConflictReload(pageReload)
    const unregisterDialog = ui.registerConflictReload(dialogReload)

    handleApiError(conflict())
    await flushPromises()
    button('conflict-reload').click()
    await flushPromises()

    expect(dialogReload).toHaveBeenCalledOnce()
    expect(pageReload).not.toHaveBeenCalled()
    expect(dialogVisible()).toBe(false)

    // Once the inner dialog is gone, the page's reload is used again.
    unregisterDialog()
    handleApiError(conflict())
    await flushPromises()
    button('conflict-reload').click()
    await flushPromises()
    expect(pageReload).toHaveBeenCalledOnce()
  })

  it('reloads the whole browser page when nothing registered', async () => {
    mountDialog()
    const reloadSpy = vi.fn()
    vi.stubGlobal('location', { ...window.location, reload: reloadSpy })
    try {
      handleApiError(conflict())
      await flushPromises()
      button('conflict-reload').click()
      await flushPromises()
      expect(reloadSpy).toHaveBeenCalledOnce()
    } finally {
      vi.unstubAllGlobals()
    }
  })

  it('a failing reload is shown the US-71 way, and the dialog stays closed', async () => {
    mountDialog()
    const err = new ApiError(500, { code: 'INTERNAL_ERROR', message: '服务器错误' })
    useUiStore().registerConflictReload(() => Promise.reject(err))
    handleApiError(conflict())
    await flushPromises()

    button('conflict-reload').click()
    await flushPromises()

    expect(dialogVisible()).toBe(false)
    expect(toast.error.mock.lastCall?.[0]).toMatchObject({ message: { props: { message: '服务器错误' } } })
  })

  it('useConflictReload registers for the lifetime of the component', async () => {
    mountDialog()
    const reload = vi.fn()
    const Page = defineComponent({
      setup() {
        useConflictReload(reload)
        return () => h('p', 'page')
      },
    })
    const page = mount(Page, { global: { plugins: [] } })

    handleApiError(conflict())
    await flushPromises()
    button('conflict-reload').click()
    await flushPromises()
    expect(reload).toHaveBeenCalledOnce()

    page.unmount()
    const reloadSpy = vi.fn()
    vi.stubGlobal('location', { ...window.location, reload: reloadSpy })
    try {
      handleApiError(conflict())
      await flushPromises()
      button('conflict-reload').click()
      await flushPromises()
      expect(reload).toHaveBeenCalledOnce()
      expect(reloadSpy).toHaveBeenCalledOnce()
    } finally {
      vi.unstubAllGlobals()
    }
  })

  it('unregisters the hook when unmounted: VERSION_CONFLICT falls back to the toast', async () => {
    mountDialog()
    wrapper?.unmount()
    wrapper = undefined

    handleApiError(conflict())
    await flushPromises()

    expect(useUiStore().conflict).toBeNull()
    expect(toast.error.mock.lastCall?.[0]).toMatchObject({ message: { props: { message: '版本冲突' } } })
  })
})
